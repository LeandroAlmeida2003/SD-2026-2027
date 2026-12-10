package tpf;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.PublicKey;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import org.java_websocket.WebSocket;
import org.java_websocket.exceptions.WebsocketNotConnectedException;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.framing.PingFrame;
import org.java_websocket.framing.Framedata;
import java.nio.ByteBuffer;
import org.java_websocket.server.WebSocketServer;

final class PubSubHub extends WebSocketServer {
    private enum Estado { NOVA, DESAFIADA, AUTENTICADA }

    private static final class Sessao {
        Estado estado = Estado.NOVA;
        String id;
        PublicKey chave;
        String token;
        String nonce;
    }

    private final Object autenticacao = new Object();
    private final Map<WebSocket, Sessao> sessoes = new HashMap<>();
    private final Map<String, PublicKey> chaves = new TreeMap<>();
    private final Map<String, Long> tokens = new HashMap<>();
    private final Map<WebSocket, Set<String>> subscricoes = new ConcurrentHashMap<>();
    private final Map<String, WebSocket> ativas = new ConcurrentHashMap<>();
    private record Medicao(String id, long instante) { }
    private final Map<WebSocket, Medicao> medicoes = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private final Path ficheiro;
    private final long validade;
    private final LongSupplier agora;
    private final ReplicaRegistry registry;
    private final BiConsumer<String, String> mensagens;
    private final Consumer<String> eventos;
    private final CompletableFuture<Void> pronto = new CompletableFuture<>();

    PubSubHub(InetSocketAddress endereco, Path ficheiro, long validade, LongSupplier agora,
              ReplicaRegistry registry, BiConsumer<String, String> mensagens, Consumer<String> eventos)
            throws IOException {
        super(endereco, 2);
        this.ficheiro = ficheiro;
        this.validade = validade;
        this.agora = agora;
        this.registry = registry;
        this.mensagens = mensagens;
        this.eventos = eventos;
        carregarChaves();
    }

    CompletableFuture<Void> pronto() { return pronto; }

    String gerarToken() {
        synchronized (autenticacao) {
            long instante = agora.getAsLong();
            tokens.values().removeIf(criado -> instante - criado >= validade);
            String token = Base64.getUrlEncoder().withoutPadding().encodeToString(aleatorio());
            tokens.put(token, instante);
            return token;
        }
    }

    boolean remover(String id) throws IOException {
        var desligar = new ArrayList<WebSocket>();
        synchronized (autenticacao) {
            if (!chaves.containsKey(id)) {
                return false;
            }
            Map<String, PublicKey> novas = new TreeMap<>(chaves);
            novas.remove(id);
            gravarChaves(novas);
            chaves.remove(id);
            registry.remover(id);
            for (WebSocket conn : new ArrayList<>(sessoes.keySet())) {
                if (id.equals(sessoes.get(conn).id)) {
                    limpar(conn);
                    desligar.add(conn);
                }
            }
            eventos.accept("REVOGADA " + id);
        }
        desligar.forEach(conn -> conn.close(1008, "Réplica revogada"));
        return true;
    }

    boolean publish(String topico, String mensagem) {
        boolean enviado = false;
        for (var entry : subscricoes.entrySet()) {
            WebSocket conn = entry.getKey();
            if (entry.getValue().contains(topico) && conn.isOpen()) {
                try {
                    conn.send(mensagem);
                    enviado = true;
                } catch (WebsocketNotConnectedException exception) {
                    // A ligação pode fechar entre isOpen() e send().
                }
            }
        }
        return enviado;
    }

    void medirHeartbeat(String id) {
        WebSocket conn = ativas.get(id);
        if (conn == null || !conn.isOpen()) return;
        long instante = agora.getAsLong();
        var medicao = new Medicao(id, instante);
        medicoes.put(conn, medicao);
        var ping = new PingFrame();
        ping.setPayload(ByteBuffer.allocate(Long.BYTES).putLong(instante).flip());
        try {
            conn.sendFrame(ping);
        } catch (WebsocketNotConnectedException exception) {
            medicoes.remove(conn, medicao);
        }
    }

    @Override
    public void onWebsocketPong(WebSocket conn, Framedata frame) {
        super.onWebsocketPong(conn, frame);
        var medicao = medicoes.get(conn);
        var payload = frame.getPayloadData().asReadOnlyBuffer();
        if (medicao != null && payload.remaining() == Long.BYTES && payload.getLong() == medicao.instante()
                && ativas.get(medicao.id()) == conn && medicoes.remove(conn, medicao)) {
            registry.onRtt(medicao.id(), agora.getAsLong() - medicao.instante());
        }
    }

    @Override public void onStart() { pronto.complete(null); }

    @Override
    public void onOpen(WebSocket conn, ClientHandshake handshake) {
        synchronized (autenticacao) {
            sessoes.put(conn, new Sessao());
        }
    }

    @Override
    public void onClose(WebSocket conn, int code, String reason, boolean remote) {
        synchronized (autenticacao) {
            limpar(conn);
        }
    }

    @Override
    public void onMessage(WebSocket conn, String mensagem) {
        WebSocket desligar = null;
        String motivo = "Ligação substituída";
        synchronized (autenticacao) {
            Sessao sessao = sessoes.get(conn);
            if (sessao == null) {
                return;
            }
            try {
                switch (sessao.estado) {
                    case NOVA -> ola(conn, sessao, mensagem);
                    case DESAFIADA -> desligar = verificarProva(conn, sessao, mensagem);
                    case AUTENTICADA -> encaminhar(conn, sessao.id, mensagem);
                }
            } catch (GeneralSecurityException | IOException | IllegalArgumentException exception) {
                eventos.accept("ERRO " + (sessao.id == null ? "ligacao" : sessao.id)
                        + " mensagem inválida em " + sessao.estado);
                limpar(conn);
                desligar = conn;
                motivo = "Mensagem recusada";
            } catch (WebsocketNotConnectedException exception) {
                limpar(conn);
            }
        }
        // A biblioteca pode chamar onClose enquanto tem o monitor da própria ligação.
        if (desligar != null) {
            desligar.close(1008, motivo);
        }
    }

    @Override
    public void onMessage(WebSocket conn, java.nio.ByteBuffer mensagem) {
        synchronized (autenticacao) {
            eventos.accept("ERRO mensagem binária");
            limpar(conn);
        }
        conn.close(1008, "O protocolo usa texto");
    }

    @Override
    public void onError(WebSocket conn, Exception exception) {
        if (conn == null) {
            pronto.completeExceptionally(exception);
        }
        eventos.accept("ERRO WebSocket " + exception.getClass().getSimpleName());
    }

    private void ola(WebSocket conn, Sessao sessao, String mensagem) throws GeneralSecurityException {
        String[] campos = mensagem.split(";", -1);
        exigir((campos.length == 2 || campos.length == 4) && campos[0].equals("OLA")
                && Protocol.replicaId(campos[1]));
        sessao.id = campos[1];
        PublicKey conhecida = chaves.get(sessao.id);
        if (campos.length == 2) {
            exigir(conhecida != null);
            sessao.chave = conhecida;
        } else {
            exigir(tokenValido(campos[3]));
            sessao.chave = Protocol.publicKey(campos[2]);
            if (conhecida == null) {
                sessao.token = campos[3];
            } else {
                exigir(conhecida.equals(sessao.chave));
            }
        }
        sessao.nonce = Protocol.b64(aleatorio());
        sessao.estado = Estado.DESAFIADA;
        conn.send("DESAFIO;" + sessao.nonce);
    }

    private WebSocket verificarProva(WebSocket conn, Sessao sessao, String mensagem)
            throws GeneralSecurityException, IOException {
        String nonce = sessao.nonce;
        sessao.nonce = null;
        String[] campos = mensagem.split(";", -1);
        exigir(campos.length == 3 && campos[0].equals("PROVA") && sessao.id.equals(campos[1]));
        exigir(Protocol.verificar(sessao.chave, sessao.id, nonce, Protocol.unb64(campos[2])));
        PublicKey conhecida = chaves.get(sessao.id);
        if (conhecida == null) {
            exigir(sessao.token != null && tokenValido(sessao.token));
            Map<String, PublicKey> novas = new TreeMap<>(chaves);
            novas.put(sessao.id, sessao.chave);
            gravarChaves(novas);
            chaves.put(sessao.id, sessao.chave);
            tokens.remove(sessao.token);
            registry.registar(sessao.id);
        } else {
            exigir(conhecida.equals(sessao.chave) && sessao.token == null);
        }
        WebSocket anterior = ativas.put(sessao.id, conn);
        if (anterior != null) {
            limpar(anterior);
        }
        sessao.estado = Estado.AUTENTICADA;
        eventos.accept("AUTENTICADA " + sessao.id);
        return anterior;
    }

    private void encaminhar(WebSocket conn, String id, String mensagem) {
        exigir(ativas.get(id) == conn);
        String[] campos = mensagem.split(";", 3);
        if (campos.length == 2 && campos[0].equals("SUB")) {
            exigir(campos[1].equals(Protocol.topico(id)) || campos[1].equals(Protocol.CONTROLO));
            subscricoes.computeIfAbsent(conn, ignored -> ConcurrentHashMap.newKeySet()).add(campos[1]);
            return;
        }
        exigir(campos.length == 3 && campos[0].equals("PUB") && campos[1].equals(Protocol.LIDER));
        mensagens.accept(id, campos[2]);
    }

    private void limpar(WebSocket conn) {
        medicoes.remove(conn);
        subscricoes.remove(conn);
        Sessao antiga = sessoes.remove(conn);
        if (antiga != null && antiga.id != null) {
            ativas.remove(antiga.id, conn);
        }
    }

    private boolean tokenValido(String token) {
        Long criado = tokens.get(token);
        return criado != null && agora.getAsLong() - criado < validade;
    }

    private byte[] aleatorio() {
        byte[] bytes = new byte[32];
        random.nextBytes(bytes);
        return bytes;
    }

    private void carregarChaves() throws IOException {
        if (!Files.exists(ficheiro)) {
            return;
        }
        for (String linha : Files.readAllLines(ficheiro, StandardCharsets.UTF_8)) {
            try {
                String[] campos = linha.split(";", -1);
                exigir(campos.length == 2 && Protocol.replicaId(campos[0]));
                exigir(chaves.putIfAbsent(campos[0], Protocol.publicKey(campos[1])) == null);
                registry.registar(campos[0]);
            } catch (GeneralSecurityException | IllegalArgumentException exception) {
                throw new IOException("Linha inválida em replicas.txt.", exception);
            }
        }
    }

    private void gravarChaves(Map<String, PublicKey> novas) throws IOException {
        StringBuilder linhas = new StringBuilder();
        novas.forEach((id, chave) -> linhas.append(id).append(';')
                .append(Protocol.b64(chave.getEncoded())).append('\n'));
        AtomicFiles.gravar(ficheiro, linhas.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static void exigir(boolean condicao) {
        if (!condicao) {
            throw new IllegalArgumentException("Mensagem recusada");
        }
    }
}
