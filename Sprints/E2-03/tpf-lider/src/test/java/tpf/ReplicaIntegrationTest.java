package tpf;

import static org.junit.Assert.*;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongSupplier;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ReplicaIntegrationTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    private static final long QUOTA = 8_000_000;
    private static final HttpClient HTTP = HttpClient.newHttpClient();

    @Test
    public void provaValidaConsomeTokenEAChaveSobreviveAoReinicio() throws Exception {
        Path pasta = temp.getRoot().toPath();
        AtomicLong clock = new AtomicLong();
        KeyPair chaves = par();
        String antiga;
        try (LeaderReplication lider = lider(pasta, 0, clock::get)) {
            URI url = url(lider);
            String token = lider.hub.gerarToken();
            String ola = ola("a", chaves, token);
            try (Peer pirata = new Peer(url)) {
                String nonce = pirata.desafiar(ola);
                pirata.enviar(prova("a", par(), nonce));
                pirata.desligado();
                assertFalse(Files.exists(pasta.resolve("replicas.txt")));
            }
            try (Peer a = new Peer(url)) {
                antiga = prova("a", chaves, a.desafiar(ola));
                a.enviar(antiga);
                a.heartbeat("a");
                esperar(() -> lider.estado().contains("a · VIVA"));
            }
            try (Peer b = new Peer(url)) {
                b.enviar(ola("b", par(), token));
                b.desligado();
            }
            String expirado = lider.hub.gerarToken();
            clock.set(600_000);
            try (Peer b = new Peer(url)) {
                b.enviar(ola("b", par(), expirado));
                b.desligado();
            }
            String duranteDesafio = lider.hub.gerarToken();
            try (Peer b = new Peer(url)) {
                String nonce = b.desafiar(ola("b", chaves, duranteDesafio));
                clock.addAndGet(600_000);
                b.enviar(prova("b", chaves, nonce));
                b.desligado();
            }
            try (Peer b = new Peer(url)) {
                b.enviar("SUB;tpf-r-b");
                b.desligado();
            }
            assertEquals(1, Files.readAllLines(pasta.resolve("replicas.txt")).size());
        }

        try (LeaderReplication reaberto = lider(pasta, 0, clock::get)) {
            URI url = url(reaberto);
            try (Peer peer = new Peer(url)) {
                String novo = peer.desafiar("OLA;a");
                assertNotEquals(antiga, prova("a", chaves, novo));
                peer.enviar(antiga);
                peer.desligado();
            }
            try (Peer peer = new Peer(url)) {
                String nonce = peer.desafiar("OLA;a");
                peer.enviar("PROVA;a;" + Protocol.b64(Protocol.assinar(chaves.getPrivate(), "b", nonce)));
                peer.desligado();
            }
            try (Peer peer = new Peer(url)) {
                peer.enviar(ola("a", par(), reaberto.hub.gerarToken()));
                peer.desligado();
            }
            try (Peer peer = new Peer(url)) {
                peer.enviar(prova("a", chaves, peer.desafiar("OLA;a")));
                peer.enviar("SUB;tpf-r-b");
                peer.desligado();
            }
            try (Peer peer = new Peer(url)) {
                peer.enviar(prova("a", chaves, peer.desafiar("OLA;a")));
                peer.enviar("PUB;tpf-r-b;STORE");
                peer.desligado();
            }
            try (Peer peer = new Peer(url)) {
                peer.enviar(prova("a", chaves, peer.desafiar("OLA;a")));
                peer.heartbeat("a");
                esperar(() -> reaberto.estado().contains("a · VIVA"));
                assertTrue(reaberto.hub.remover("a"));
                peer.desligado();
                assertEquals("", Files.readString(pasta.resolve("replicas.txt")));
                assertTrue(reaberto.registry.snapshot().isEmpty());
            }
            try (Peer peer = new Peer(url)) {
                peer.enviar("OLA;a");
                peer.desligado();
            }
            assertTrue(Files.readString(pasta.resolve("eventos-lider.txt")).contains(";ERRO"));
        }
    }

    @Test
    public void escreveCinquentaRegistosETresReplicasGuardamOsMesmosBytes() throws Exception {
        Path raiz = temp.getRoot().toPath();
        Path pasta = Files.createDirectory(raiz.resolve("lider"));
        try (LeaderReplication lider = lider(pasta, 0, LeaderReplication::agoraMs);
             Worker a = replica(raiz, lider, "a", QUOTA);
             Worker b = replica(raiz, lider, "b", QUOTA);
             Worker c = replica(raiz, lider, "c", QUOTA);
             Arquivo arquivo = arquivo(pasta, lider)) {
            esperar(() -> lider.registry.snapshot().stream()
                    .filter(r -> r.estado() == HeartbeatMonitor.Estado.VIVA).count() == 3);
            for (int i = 0; i < 50; i++) {
                arquivo.registar("autor", "arquivo", "Texto de teste " + i + "x".repeat(1400));
            }
            arquivo.prepararEncerramento();
            lider.aguardarEscritas();
            assertTrue(lider.catalog.resumo().duraveis() >= 2);
            assertEquals(0, lider.catalog.resumo().subreplicados());
            try (var bins = Files.newDirectoryStream(pasta.resolve("selados"), "*.bin")) {
                int registos = 0;
                for (Path bin : bins) {
                    String nome = bin.getFileName().toString();
                    String id = nome.substring(0, nome.length() - 4);
                    registos += Arquivo.abrir(bin, new byte[32]).size();
                    for (String replica : List.of("a", "b", "c")) {
                        Path dados = raiz.resolve("dados-" + replica);
                        assertArrayEquals(Files.readAllBytes(bin), Files.readAllBytes(dados.resolve(nome)));
                        assertEquals(id, Protocol.sha256(Files.readAllBytes(dados.resolve(nome))));
                        assertEquals(Files.readString(pasta.resolve("selados").resolve(id + ".hdr")),
                                Files.readString(dados.resolve(id + ".hdr")));
                        for (String privado : List.of("master.key", "catalogo.txt", "registos.log")) {
                            assertFalse(Files.exists(dados.resolve(privado)));
                        }
                    }
                }
                assertEquals(50, registos);
            }
            String id = idSelado(pasta);
            Path bin = raiz.resolve("dados-a").resolve(id + ".bin");
            Files.setLastModifiedTime(bin, java.nio.file.attribute.FileTime.fromMillis(1_000_000));
            var instante = Files.getLastModifiedTime(bin);
            assertTrue(lider.hub.publish(Protocol.topico("a"), store(pasta, id)));
            Path log = raiz.resolve("dados-a/eventos-a.txt");
            esperar(() -> Files.readString(log).contains("STORE " + id + " EXISTENTE"));
            assertEquals(instante, Files.getLastModifiedTime(bin));
        }
        try (LeaderReplication reaberto = lider(pasta, 0, LeaderReplication::agoraMs);
             Arquivo arquivo = arquivo(pasta, reaberto)) {
            assertTrue(reaberto.catalog.resumo().duraveis() >= 2);
            assertEquals(0, reaberto.catalog.resumo().subreplicados());
            assertEquals(51, arquivo.registar("autor", "arquivo", "Novo"));
        }
    }

    @Test
    public void rejeitaHashEIdentidadeErradosERecolocaTerceiraCopia() throws Exception {
        Path pasta = temp.getRoot().toPath();
        try (LeaderReplication lider = lider(pasta, 0, LeaderReplication::agoraMs);
             Peer a = inscrita(lider, "a"); Peer b = inscrita(lider, "b");
             Peer c = inscrita(lider, "c"); Peer d = inscrita(lider, "d");
             Arquivo arquivo = arquivo(pasta, lider)) {
            esperar(() -> lider.registry.snapshot().stream()
                    .filter(r -> r.estado() == HeartbeatMonitor.Estado.VIVA).count() == 4);
            arquivo.registar("autor", "arquivo", "chunk para rondas");
            arquivo.close();
            String id = idSelado(pasta);
            var peers = new HashMap<>(java.util.Map.of("a", a, "b", b, "c", c, "d", d));
            var placement = new Placement(0, 1);
            var candidatas = peers.keySet().stream().map(nome -> new Placement.Candidato(nome, QUOTA)).toList();
            List<String> ordem = placement.choose(id, 4112, 4, candidatas, Set.of());
            for (int i = 0; i < 3; i++) {
                assertTrue(peers.get(ordem.get(i)).receber().startsWith("STORE;" + id + ";"));
            }

            String falha = ordem.get(0);
            String suplente = ordem.get(3);
            peers.get(falha).ack(falha, id, "0".repeat(64));
            peers.get(falha).ack(ordem.get(1), id, id);
            peers.get(suplente).ack(suplente, id, id);
            peers.get(ordem.get(1)).ack(ordem.get(1), id, id);
            peers.get(ordem.get(2)).ack(ordem.get(2), id, id);
            esperar(() -> lider.catalog.copias(id).size() == 2);
            assertEquals(EntradaCatalogo.Estado.DURAVEL, lider.catalog.entrada(id).estado());
            assertEquals(1, lider.catalog.resumo().subreplicados());

            assertTrue(peers.get(suplente).receber().startsWith("STORE;" + id + ";"));
            peers.get(suplente).ack(suplente, id, id);
            esperar(() -> lider.catalog.copias(id).size() == 3);
            assertFalse(lider.catalog.copias(id).contains(falha));
            String eventos = Files.readString(pasta.resolve("eventos-lider.txt"));
            assertTrue(eventos.contains("ACK-REJEITADO " + id + " " + falha + " id ou hash inválido"));
            assertTrue(eventos.contains("ACK-REJEITADO " + id + " " + suplente + " sem STORE pendente"));
            assertTrue(eventos.contains("RONDA " + id + " 2"));
        }
    }

    @Test
    public void distingueUmaDuasCopiasERecusaStoreAcimaDaQuota() throws Exception {
        Path raiz = temp.getRoot().toPath();
        Path pasta = Files.createDirectory(raiz.resolve("lider"));
        AtomicLong clock = new AtomicLong(1000);
        try (LeaderReplication lider = lider(pasta, 0, clock::get);
             Worker a = replica(raiz, lider, "a", QUOTA);
             Worker pequena = replica(raiz, lider, "pequena", 1);
             Arquivo arquivo = arquivo(pasta, lider)) {
            esperar(() -> lider.estado().contains("a · VIVA") && lider.estado().contains("pequena · VIVA"));
            arquivo.registar("autor", "arquivo", "só uma cópia possível");
            arquivo.close();
            String id = idSelado(pasta);
            esperar(() -> lider.catalog.copias(id).size() == 1);
            assertEquals(EntradaCatalogo.Estado.SELADO, lider.catalog.entrada(id).estado());
            assertEquals(1, lider.catalog.resumo().subreplicados());
            assertTrue(lider.hub.publish(Protocol.topico("pequena"), store(pasta, id)));
            Path log = raiz.resolve("dados-pequena/eventos-pequena.txt");
            esperar(() -> Files.readString(log).contains("QUOTA " + id));
            assertFalse(Files.exists(raiz.resolve("dados-pequena").resolve(id + ".bin")));
            esperar(() -> Files.readString(pasta.resolve("eventos-lider.txt")).contains("RONDA " + id + " 3"));

            try (Worker b = replica(raiz, lider, "b", QUOTA);
                 Arquivo segundo = arquivo(pasta, lider)) {
                esperar(() -> lider.estado().contains("b · VIVA"));
                segundo.registar("autor", "arquivo", "agora há duas cópias possíveis");
                segundo.close();
                esperar(() -> lider.catalog.resumo().duraveis() == 1);
                assertEquals(2, lider.catalog.resumo().subreplicados());
            }
            clock.addAndGet(6000);
            esperar(() -> lider.estado().contains("b · SUSPEITA"));
            clock.addAndGet(4000);
            esperar(() -> lider.estado().contains("b · MORTA"));
            try (Worker b = new Worker(raiz, url(lider), "b", QUOTA, null)) {
                esperar(() -> lider.estado().contains("b · VIVA"));
                String eventos = Files.readString(pasta.resolve("eventos-lider.txt"));
                assertTrue(eventos.contains("INVENTARIO b 1 chunks"));
            }
        }
    }

    @Test
    public void clienteReligaComBackoffEReusaIdentidade() throws Exception {
        Path raiz = temp.getRoot().toPath();
        Path pasta = Files.createDirectory(raiz.resolve("lider"));
        try (LeaderReplication inicial = lider(pasta, 0, LeaderReplication::agoraMs);
             Worker a = replica(raiz, inicial, "a", QUOTA)) {
            int porto = inicial.hub.getPort();
            esperar(() -> inicial.estado().contains("a · VIVA"));
            inicial.close();
            Path log = raiz.resolve("dados-a/eventos-a.txt");
            esperar(() -> Files.readString(log).contains("RELIGAR 120"));
            try (LeaderReplication reaberto = lider(pasta, porto, LeaderReplication::agoraMs)) {
                esperar(() -> reaberto.estado().contains("a · VIVA"));
                reaberto.close();
                esperar(() -> Files.readAllLines(log).stream().filter(l -> l.endsWith("RELIGAR 30")).count() >= 2);
            }
            assertTrue(Files.readString(log).contains("RELIGAR 60"));
        }
    }

    private static LeaderReplication lider(Path pasta, int porto, LongSupplier clock) throws Exception {
        var lider = new LeaderReplication(pasta, new InetSocketAddress("127.0.0.1", porto),
                new LeaderReplication.Opcoes(3, 2, 3, 0, 1, 1500, 6000, 10000, 600000, 20), clock);
        lider.start();
        return lider;
    }

    private static Arquivo arquivo(Path pasta, LeaderReplication lider) throws IOException {
        return new Arquivo(pasta, new byte[32], lider.eventos, lider::chunkPublicado);
    }

    private static String idSelado(Path pasta) throws IOException {
        try (var bins = Files.newDirectoryStream(pasta.resolve("selados"), "*.bin")) {
            return bins.iterator().next().getFileName().toString().substring(0, 64);
        }
    }

    private static String store(Path pasta, String id) throws IOException {
        Path dados = pasta.resolve("selados");
        return "STORE;" + id + ";" + Protocol.b64(Files.readAllBytes(dados.resolve(id + ".hdr")))
                + ";" + Protocol.b64(Files.readAllBytes(dados.resolve(id + ".bin")));
    }

    private static URI url(LeaderReplication lider) {
        return URI.create("ws://127.0.0.1:" + lider.hub.getPort());
    }

    private static String ola(String id, KeyPair chave, String token) {
        return "OLA;" + id + ";" + Protocol.b64(chave.getPublic().getEncoded()) + ";" + token;
    }

    private static String prova(String id, KeyPair chave, String nonce) throws Exception {
        return "PROVA;" + id + ";" + Protocol.b64(Protocol.assinar(chave.getPrivate(), id, nonce));
    }

    private static KeyPair par() throws Exception {
        return KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
    }

    private static Peer inscrita(LeaderReplication lider, String id) throws Exception {
        Peer peer = new Peer(url(lider));
        KeyPair par = par();
        peer.enviar(prova(id, par, peer.desafiar(ola(id, par, lider.hub.gerarToken()))));
        peer.enviar("SUB;" + Protocol.topico(id));
        peer.heartbeat(id);
        return peer;
    }

    private static Worker replica(Path raiz, LeaderReplication lider, String id, long quota) throws Exception {
        return new Worker(raiz, url(lider), id, quota, lider.hub.gerarToken());
    }

    @FunctionalInterface
    private interface Condicao { boolean verifica() throws Exception; }

    private static void esperar(Condicao condicao) throws Exception {
        long fim = System.nanoTime() + TimeUnit.SECONDS.toNanos(12);
        while (!condicao.verifica()) {
            if (System.nanoTime() >= fim) fail("A condição não se verificou. Linha " + Thread.currentThread().getStackTrace()[2].getLineNumber());
            Thread.sleep(10);
        }
    }

    private static final class Worker implements AutoCloseable {
        private final ReplicaService service;
        private final Thread thread;

        Worker(Path raiz, URI url, String id, long quota, String token) throws Exception {
            service = new ReplicaService(raiz, id, url, quota, token, new ReplicaService.Tempos(70, 30, 120));
            thread = new Thread(service, "teste-replica-" + id);
            thread.start();
        }

        @Override public void close() throws Exception {
            service.close();
            thread.join(3000);
            assertFalse("A réplica não parou", thread.isAlive());
        }
    }

    private static final class Peer implements WebSocket.Listener, AutoCloseable {
        private final LinkedBlockingQueue<String> mensagens = new LinkedBlockingQueue<>();
        private final StringBuilder texto = new StringBuilder();
        private final WebSocket ws;

        Peer(URI url) throws Exception {
            ws = HTTP.newWebSocketBuilder().connectTimeout(Duration.ofSeconds(3)).buildAsync(url, this)
                    .get(5, TimeUnit.SECONDS);
        }

        @Override public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            texto.append(data);
            if (last) {
                mensagens.add(texto.toString());
                texto.setLength(0);
            }
            ws.request(1);
            return null;
        }

        @Override public CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
            mensagens.add("FECHADA");
            return null;
        }

        String receber() throws Exception {
            String mensagem = mensagens.poll(5, TimeUnit.SECONDS);
            assertNotNull("Sem resposta WebSocket", mensagem);
            return mensagem;
        }

        void enviar(String msg) throws Exception { ws.sendText(msg, true).get(5, TimeUnit.SECONDS); }

        String desafiar(String ola) throws Exception {
            enviar(ola);
            String desafio = receber();
            assertTrue(desafio, desafio.startsWith("DESAFIO;"));
            return desafio.substring(8);
        }

        void heartbeat(String id) throws Exception { enviar(Protocol.pub("HB;" + id + ";0;" + QUOTA)); }
        void ack(String id, String chunk, String hash) throws Exception {
            enviar(Protocol.pub("ACK;" + id + ";" + chunk + ";" + hash));
        }

        void desligado() throws Exception { assertEquals("FECHADA", receber()); }

        @Override public void close() { ws.abort(); }
    }
}
