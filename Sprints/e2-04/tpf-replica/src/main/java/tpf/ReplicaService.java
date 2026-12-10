package tpf;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.time.Duration;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public final class ReplicaService implements Runnable, AutoCloseable {
    record Tempos(long heartbeat, long backoffMin, long backoffMax) {
        long backoffSeguinte(long atual) {
            return atual + Math.min(atual, backoffMax - atual);
        }
    }

    private static final Duration TIMEOUT_LIGACAO = Duration.ofSeconds(10);

    private final String id;
    private final URI url;
    private final long quota;
    private final Tempos tempos;
    private final Path eventos;
    private final ReplicaStorage storage;
    private final HttpClient client = HttpClient.newHttpClient();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private volatile String token;
    private volatile Sessao sessao;
    private volatile Thread worker;
    private volatile boolean fechado;

    ReplicaService(Path trabalho, String id, URI url, long quota, String token, Tempos tempos)
            throws IOException, GeneralSecurityException {
        if (!Protocol.replicaId(id) || quota < 0 || !("ws".equals(url.getScheme()) || "wss".equals(url.getScheme()))
                || url.getHost() == null) {
            throw new IllegalArgumentException("ID, URL WebSocket ou quota inválidos.");
        }
        this.id = id;
        this.url = url;
        this.quota = quota;
        this.token = token;
        this.tempos = tempos;
        Path dados = trabalho.resolve("dados-" + id);
        storage = new ReplicaStorage(dados, quota);
        eventos = dados.resolve("eventos-" + id + ".txt");
    }

    public static void main(String[] args) {
        if (args.length < 3 || args.length > 4) {
            System.err.println("Uso: ReplicaService <id> <url> <quotaBytes> [token]");
            System.exit(1);
        }
        try {
            Wire.validate();
            var tempos = new Tempos(Wire.PERIODO_HB_MS, Wire.BACKOFF_MIN_MS, Wire.BACKOFF_MAX_MS);
            try (var replica = new ReplicaService(Path.of("."), args[0], URI.create(args[1]),
                    Long.parseLong(args[2]), args.length == 4 ? args[3] : null, tempos)) {
                Runtime.getRuntime().addShutdownHook(new Thread(replica::parar, "replica-encerramento"));
                replica.run();
            }
        } catch (IOException | GeneralSecurityException | IllegalArgumentException | IllegalStateException exception) {
            System.err.println("Não foi possível arrancar a réplica: " + exception.getMessage());
            System.exit(1);
        }
    }

    @Override
    public void run() {
        worker = Thread.currentThread();
        long backoff = tempos.backoffMin();
        boolean tentarSemToken = false;
        while (!fechado && !Thread.currentThread().isInterrupted()) {
            String tokenDaTentativa = tentarSemToken ? null : token;
            Sessao atual = new Sessao(tokenDaTentativa);
            sessao = atual;
            try {
                client.newWebSocketBuilder().connectTimeout(TIMEOUT_LIGACAO).buildAsync(url, atual)
                        .get(TIMEOUT_LIGACAO.toMillis(), TimeUnit.MILLISECONDS);
                if (atual.autenticada.get(TIMEOUT_LIGACAO.toMillis(), TimeUnit.MILLISECONDS)) {
                    backoff = tempos.backoffMin();
                    atual.desligada.get();
                }
            } catch (ExecutionException | TimeoutException exception) {
                if (!fechado) evento("ERRO ligação");
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            } finally {
                atual.terminar();
                sessao = null;
                evento("DESLIGADO");
            }
            if (!fechado && !Thread.currentThread().isInterrupted()) {
                // O hub pode ter gravado a chave mesmo que o primeiro Pong se tenha perdido.
                tentarSemToken = tokenDaTentativa != null;
                evento("RELIGAR " + backoff);
                try {
                    Thread.sleep(backoff);
                    backoff = tempos.backoffSeguinte(backoff);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private final class Sessao implements WebSocket.Listener {
        final CompletableFuture<Boolean> autenticada = new CompletableFuture<>();
        final CompletableFuture<Void> desligada = new CompletableFuture<>();
        final StringBuilder mensagem = new StringBuilder();
        final String primeiroToken;
        volatile WebSocket socket;
        ScheduledFuture<?> heartbeat;
        boolean provou;
        boolean ligada;

        Sessao(String primeiroToken) {
            this.primeiroToken = primeiroToken;
        }

        @Override
        public void onOpen(WebSocket ws) {
            socket = ws;
            if (fechado || desligada.isDone()) {
                ws.abort();
                return;
            }
            String ola = "OLA;" + id;
            if (primeiroToken != null) {
                ola += ";" + Protocol.b64(storage.chaves().getPublic().getEncoded()) + ";" + primeiroToken;
            }
            try {
                enviar(ola);
                ws.request(1);
            } catch (RuntimeException exception) {
                onError(ws, exception);
            }
        }

        @Override
        public synchronized CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            if (desligada.isDone()) return null;
            mensagem.append(data);
            if (last) {
                try {
                    processar(mensagem.toString());
                } catch (GeneralSecurityException | IOException | RuntimeException exception) {
                    onError(ws, exception);
                } finally {
                    mensagem.setLength(0);
                }
            }
            ws.request(1);
            return null;
        }

        private void processar(String texto) throws GeneralSecurityException, IOException {
            String[] campos = texto.split(";", -1);
            if (campos.length == 2 && campos[0].equals("DESAFIO") && !provou
                    && Protocol.unb64(campos[1]).length == 32) {
                provou = true;
                String assinatura = Protocol.b64(Protocol.assinar(storage.chaves().getPrivate(), id, campos[1]));
                enviar("PROVA;" + id + ";" + assinatura);
                enviar("SUB;" + Protocol.topico(id));
                enviar("SUB;" + Protocol.CONTROLO);
                // Confirma que o hub processou PROVA e SUB antes de iniciar os heartbeats.
                socket.sendPing(ByteBuffer.wrap(new byte[] {1}))
                        .orTimeout(TIMEOUT_LIGACAO.toMillis(), TimeUnit.MILLISECONDS).join();
                return;
            }
            if (!provou) throw new IllegalArgumentException("Sessão ainda não autenticada.");
            switch (campos[0]) {
                case "STORE" -> {
                    if (campos.length != 4) throw new IllegalArgumentException("STORE inválido");
                    guardar(campos[1], campos[2], campos[3]);
                }
                case "FETCH" -> {
                    var fetch = Wire.Fetch.decode(texto);
                    var cifra = storage.ler(fetch.chunkId());
                    if (cifra != null) enviar(Protocol.pub(new Wire.Data(id, fetch.pedido(), cifra).encode()));
                }
                case "DELETE" -> {
                    var pedido = Wire.Delete.decode(texto);
                    if (storage.remover(pedido.chunkId())) {
                        evento("REMOVIDO;" + pedido.chunkId());
                        enviarHeartbeat();
                    }
                }
                case "MANIFESTO" -> storage.guardarManifesto(Wire.Manifesto.decode(texto));
                case "MANIFESTO?" -> {
                    Wire.ManifestoPedido.decode(texto);
                    var manifesto = storage.manifesto();
                    if (manifesto != null) enviar(Protocol.pub(manifesto.encode()));
                }
                case "INVENTARIO?" -> enviarInventario(Wire.InventarioPedido.decode(texto).pedido());
                case "POSSE?" -> {
                    var desafio = Wire.PossePedido.decode(texto);
                    String hash = storage.posse(desafio);
                    if (hash != null) enviar(Protocol.pub(new Wire.Posse(id, desafio.pedido(), hash).encode()));
                }
                default -> throw new IllegalArgumentException("Mensagem do hub inválida.");
            }
        }

        @Override
        public synchronized CompletionStage<?> onPong(WebSocket ws, ByteBuffer payload) {
            if (provou && !ligada && !desligada.isDone() && payload.remaining() == 1 && payload.get() == 1) {
                try {
                    ligada = true;
                    token = null;
                    evento("LIGADO");
                    enviarHeartbeat();
                    enviarInventario(Wire.INVENTARIO_LIGACAO);
                    heartbeat = timer.scheduleWithFixedDelay(this::heartbeat,
                            tempos.heartbeat(), tempos.heartbeat(), TimeUnit.MILLISECONDS);
                    autenticada.complete(true);
                } catch (IOException | RuntimeException exception) {
                    onError(ws, exception);
                }
            }
            ws.request(1);
            return null;
        }

        private synchronized void heartbeat() {
            if (!desligada.isDone()) {
                try {
                    enviarHeartbeat();
                } catch (RuntimeException exception) {
                    onError(socket, exception);
                }
            }
        }

        private void enviarHeartbeat() {
            enviar(Protocol.pub("HB;" + id + ";" + storage.usados() + ";" + quota + ";" + storage.versaoManifesto()));
        }

        private void enviarInventario(String pedido) throws IOException {
            enviar(Protocol.pub(new Wire.Inventario(id, pedido, storage.inventario()).encode()));
        }

        private void guardar(String chunkId, String hdr64, String bin64) {
            try {
                // Latência de disco controlada nos ensaios de concorrência, sem alterar os timers Wire.
                long atraso = Boolean.getBoolean("tpf.ensaio") ? Long.getLong("tpf.ensaio.atrasoStoreMs", 0) : 0;
                if (atraso > 0) Thread.sleep(atraso);
                if (Falhas.ativa(3)) {
                    enviar(Protocol.pub("ACK;" + id + ";" + chunkId + ";" + chunkId));
                    evento("FALHA3;ACK_ANTES_DE_GRAVAR;" + chunkId);
                    // Janela determinista para o controlador aplicar kill -9/destroyForcibly.
                    Thread.sleep(30_000);
                }
                var resultado = storage.guardar(chunkId, Protocol.unb64(hdr64), Protocol.unb64(bin64));
                switch (resultado) {
                    case QUOTA -> evento("QUOTA " + chunkId);
                    case HASH_INVALIDO -> evento("ERRO hash de STORE");
                    case GRAVADO, EXISTENTE -> {
                        evento("STORE " + chunkId + " " + resultado);
                        enviar(Protocol.pub("ACK;" + id + ";" + chunkId + ";" + chunkId));
                    }
                }
            } catch (InterruptedException exception) {
                Thread.currentThread().interrupt();
            } catch (IOException | IllegalArgumentException exception) {
                evento("ERRO armazenamento de STORE");
            }
        }

        private void enviar(String texto) {
            socket.sendText(texto, true).orTimeout(TIMEOUT_LIGACAO.toMillis(), TimeUnit.MILLISECONDS).join();
        }

        @Override
        public CompletionStage<?> onClose(WebSocket ws, int statusCode, String reason) {
            if (statusCode != 1000 && statusCode != 1001) {
                evento("ERRO ligação fechada " + statusCode);
            }
            terminar();
            return null;
        }

        @Override
        public void onError(WebSocket ws, Throwable error) {
            if (!fechado) evento("ERRO " + error.getClass().getSimpleName());
            terminar();
        }

        synchronized void terminar() {
            if (heartbeat != null) {
                heartbeat.cancel(false);
            }
            if (socket != null) {
                socket.abort();
            }
            autenticada.complete(false);
            desligada.complete(null);
        }
    }

    private synchronized void evento(String texto) {
        try {
            Files.writeString(eventos, Instant.now() + ";" + texto + "\n",
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.SYNC);
        } catch (IOException exception) {
            System.err.println("Falhou a escrita dos eventos da réplica: " + exception.getMessage());
        }
    }

    private void parar() {
        fechado = true;
        Thread thread = worker;
        if (thread != null && thread != Thread.currentThread()) {
            thread.interrupt();
        }
        Sessao atual = sessao;
        if (atual != null) {
            atual.terminar();
        }
    }

    @Override
    public void close() throws IOException {
        parar();
        timer.shutdownNow();
        storage.close();
    }
}
