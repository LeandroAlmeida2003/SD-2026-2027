package tpf;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;
import java.io.*;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import org.junit.Test;

/** Ensaios opt-in: cada líder e cada réplica são JVMs distintas, com disco próprio. */
public class ProcessExperimentsTest {
    private static final List<String> IDS = List.of("a", "b", "c", "d");
    private static final String CP = Arrays.stream(System.getProperty("surefire.test.class.path",
            System.getProperty("java.class.path")).split(java.io.File.pathSeparator))
            .map(p -> Path.of(p).toAbsolutePath().toString()).collect(java.util.stream.Collectors.joining(java.io.File.pathSeparator));
    private static final Path OUTPUT = Path.of("..", "resultados").toAbsolutePath().normalize();
    private static final Path RAW = Path.of("..", "execucoes", "processos-" + System.currentTimeMillis()).toAbsolutePath().normalize();

    @Test public void experienciasComProcessos() throws Exception {
        assumeTrue(Boolean.getBoolean("tpf.experiencias"));
        Files.createDirectories(OUTPUT); Files.createDirectories(RAW);
        Files.writeString(OUTPUT.resolve("ambiente.txt"), "Instante UTC: " + Instant.now()
                + "\nSO: " + System.getProperty("os.name") + " " + System.getProperty("os.version")
                + "\nJava: " + System.getProperty("java.version") + "\nDados brutos: " + RAW
                + "\nTransporte: WebSocket real em loopback; sem Discord.\n"
                + "Falhas abruptas: SIGKILL em Unix; destroyForcibly/TerminateProcess em Windows.\n");
        String only = System.getProperty("tpf.cenario", "");
        List<String> selected = List.of(only.split(","));
        if (only.isEmpty()) Files.writeString(OUTPUT.resolve("medicoes.csv"), "cenario;aceites_na_falha;min_copias_na_falha;perdidos;detecao;reposicao;detalhe\n");
        if (only.isEmpty() || selected.contains("11a")) figura();
        if (only.isEmpty() || selected.contains("11b")) for (int a = 0; a <= 2; a++) colocacao(a, 0, false);
        if (only.isEmpty() || selected.contains("11c")) for (String id : List.of("a", "b", "c")) falhaReplica(id);
        if (only.isEmpty() || selected.contains("11d")) mudarR();
        if (only.isEmpty() || selected.contains("11e")) { perderLider(false, 0); perderLider(true, 0); }
        if (only.isEmpty() || selected.contains("11f")) adulterar();
        if (only.isEmpty() || selected.contains("falha1")) { colocacao(1, 1, false); colocacao(1, 1, true); }
        if (only.isEmpty() || selected.contains("falha2")) cifraErrada(2);
        if (only.isEmpty() || selected.contains("falha3")) ackAntecipado();
        if (only.isEmpty() || selected.contains("falha4")) suspender();
        if (only.isEmpty() || selected.contains("falha5")) perderLider(true, 5);
        if (only.isEmpty() || selected.contains("falha6")) cifraErrada(6);
    }

    private static void figura() throws Exception {
        try (var e = new Run("11a", 0, 1)) {
            e.start(); e.replicas(List.of("a", "b", "c"), 8_000_000); e.burst(90, 0); e.done(); e.r(3);
            byte[] antigo = e.manifesto("a", 90);
            assertTrue(e.entries().stream().allMatch(c -> c.replicas().contains("a")));
            e.replica("d", 8_000_000, 0); e.live(4);
            e.killReplica("a");
            waitFor(() -> e.events().lines().anyMatch(s -> s.contains("ESTADO a ") && s.endsWith(" -> MORTA")), 18);
            e.r(3); e.burst(5, 0); e.done();
            assertTrue(e.events().contains("REPARACAO;"));
            e.recover(antigo, 0);
            assertEquals(90, e.logs()); e.r(3); e.physical(3);
            assertTrue(e.events().contains("MANIFESTO_IGNORADO;"));
            e.report(3); e.row(5, 5, "heartbeat/manifesto", "sim", "90 recuperados; LSN seguinte=91");
            e.burst(1, 0); e.done(); assertEquals(91, e.logs());
        }
    }

    private static void colocacao(int alfa, int fault, boolean semDefesa) throws Exception {
        String name = fault == 0 ? "11b-alfa-" + alfa : "falha1" + (semDefesa ? "-sem-defesa-local" : "-com-defesa-local");
        try (var e = new Run(name, fault, alfa)) {
            e.semDefesa = semDefesa; e.start();
            long[] quotas = fault == 1 ? new long[]{100_000, 100_000, 100_000, 100_000}
                    : new long[]{100_000, 150_000, 185_000, 225_000};
            for (int i = 0; i < IDS.size(); i++) e.replica(IDS.get(i), quotas[i], 0);
            e.live(4); e.burst(fault == 0 ? 400 : 200, fault == 0 ? 50 : 10); e.done();
            e.leader.call("SEAL");
            e.report(3);
            String report = Files.readString(e.result.resolve("relatorio.txt"));
            if (!semDefesa) assertFalse(report.contains("EXCEDE_QUOTA"));
            else assertTrue("Controlo negativo deve ultrapassar a quota", report.contains("EXCEDE_QUOTA"));
            long escritasNaFalha = fault == 1 ? 200 : e.writesAfter("SUBREPLICADO");
            e.row(escritasNaFalha, 0, fault == 0 ? "SUBREPLICADO" : semDefesa ? "ArquivoCheck: EXCEDE_QUOTA" : "réplica: QUOTA",
                    fault == 0 ? "não: capacidade" : semDefesa ? "não: quota excedida" : "não: quota local",
                    "alfa=" + alfa + "; defesaLocal=" + !semDefesa);
        }
    }

    private static void falhaReplica(String id) throws Exception {
        try (var e = new Run("11c-" + id, 0, 1)) {
            e.start(); e.replicas(IDS, 8_000_000); e.burst(300, 100);
            waitFor(() -> e.logs() >= 80, 40); long antes = e.logs();
            e.killReplica(id); e.done(); e.r(3);
            e.replica(id, 8_000_000, 0); e.live(4); e.physical(3);
            waitFor(() -> e.events().contains("REGRESSO;" + id), 20);
            e.report(3); e.row(e.logs() - antes, 0, "heartbeat MORTA", "sim", "ver tempos e chunks no relatório");
        }
    }

    private static void mudarR() throws Exception {
        try (var e = new Run("11d", 0, 1)) {
            e.start(); e.replicas(IDS, 8_000_000); e.burst(180, 0); e.done(); e.r(3);
            var detail = new StringBuilder();
            for (int r : List.of(2, 4, 3)) {
                long inicio = System.nanoTime(); e.leader.call("R " + r); e.r(r); e.physical(r);
                detail.append("R=").append(r).append(":").append(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - inicio)).append("ms ");
            }
            e.replica("e", 10_000_000, 0); e.live(5); e.burst(200, 0); e.done();
            waitFor(() -> e.entries().stream().anyMatch(c -> c.lsnAte() == 380), 20); e.r(3);
            var novos = e.entries().stream().filter(c -> c.lsnAte() > 180).toList();
            detail.append("E=").append(novos.stream().filter(c -> c.replicas().contains("e")).count()).append('/').append(novos.size());
            e.report(3); e.row(0, 0, "config", "sim", detail.toString());
        }
    }

    private static void perderLider(boolean antigo, int fault) throws Exception {
        try (var e = new Run(fault == 5 ? "falha5" : antigo ? "11e-antigo" : "11e", 0, 1)) {
            e.start(); e.replicas(IDS, 8_000_000); e.burst(300, 100);
            waitFor(() -> e.logs() >= 70, 30); byte[] old = e.manifesto("a", 1);
            waitFor(() -> e.logs() >= 185, 35);
            e.recover(antigo ? old : null, fault);
            long recuperados = e.logs();
            e.r(3); e.physical(3); e.report(3);
            e.row(0, e.referenceCount - recuperados, "manifesto autenticado/FETCH", "arranque", "aceites=" + e.referenceCount + "; recuperados=" + recuperados);
            if (fault == 5) assertTrue(recuperados < 150);
            else assertTrue(Files.readString(e.result.resolve("relatorio.txt")).contains("Registos duráveis perdidos (0)"));
        }
    }

    private static void adulterar() throws Exception {
        try (var e = new Run("11f", 0, 1)) {
            e.start(); e.replicas(IDS, 8_000_000);
            // Oito chunks para que as três alterações não destruam todas as cópias do mesmo chunk.
            e.burst(950, 0); e.done(); e.r(3); e.manifesto("c", 900);
            e.stopLeader(); e.stopReplicas();
            var todas = e.entries(); assertTrue(todas.size() >= 8);
            var chunks = new ArrayList<EntradaCatalogo>();
            for (String id : List.of("b", "c", "d")) {
                int n = id.equals("b") ? 1 : id.equals("c") ? 2 : 3;
                var candidatas = todas.stream().filter(c -> c.replicas().contains(id) && !chunks.contains(c)).limit(n).toList();
                assertEquals(n, candidatas.size()); chunks.addAll(candidatas);
            }
            Path b = e.bin("b", chunks.get(0)); byte[] bytes = Files.readAllBytes(b); bytes[0] ^= 1; Files.write(b, bytes);
            Path c1 = e.bin("c", chunks.get(1)), c2 = e.bin("c", chunks.get(2));
            byte[] x = Files.readAllBytes(c1); Files.write(c1, Files.readAllBytes(c2)); Files.write(c2, x);
            for (int i = 3; i < 6; i++) Files.delete(e.bin("d", chunks.get(i)));
            e.recover(null, 0); e.r(3);
            // Recuperação parcial força a auditoria de todas as cópias adulteradas ainda catalogadas.
            // A posse continua ativa no reconciliador e é igualmente registada.
            for (int i = 0; i < 3; i++) {
                var c = chunks.get(i); String id = i == 0 ? "b" : "c";
                e.leader.call("AUDIT " + id + " " + c.lsnDe() + " " + c.lsnAte());
                waitFor(() -> e.events().contains("INTEGRIDADE;" + c.chunkId() + ";" + id)
                        || e.events().contains("POSSE_FALHOU;" + c.chunkId() + ";" + id), 20);
            }
            e.r(3); e.physical(3);
            e.report(3); assertEquals(950, e.logs());
            e.row(0, 0, "INTEGRIDADE/POSSE/INVENTARIO", "sim", "1 byte B; troca 2 bins C; apaga 3 bins D");
        }
    }

    private static void cifraErrada(int fault) throws Exception {
        try (var e = new Run("falha" + fault, fault, 1)) {
            e.start(); e.replicas(IDS, 8_000_000); e.burst(120, 0); e.done();
            waitFor(() -> !e.entries().isEmpty(), 15); e.leader.call("SEAL");
            var chunks = e.entries();
            if (fault == 2) assertTrue(chunks.stream().allMatch(c -> c.replicas().isEmpty()));
            if (fault == 6) for (var c : chunks) {
                var sealed = Sealed.read(c.chunkId(), Files.readString(e.lider.resolve("selados/" + c.chunkId() + ".hdr")),
                        Files.readAllBytes(e.lider.resolve("selados/" + c.chunkId() + ".bin")));
                assertArrayEquals(new byte[12], sealed.nonce());
                assertFalse(Chunk.ler(ChunkCrypto.open(Files.readAllBytes(e.lider.resolve("master.key")), sealed)).isEmpty());
            }
            e.report(3); e.row(e.logs(), 0, fault == 2 ? "réplica: hash STORE" : "inspeção hdr", "não", fault == 6 ? "nonce zero em todos os chunks; tag continua válida; salts distintos" : "id do claro rejeitado antes do ACK");
        }
    }

    private static void ackAntecipado() throws Exception {
        try (var e = new Run("falha3", 0, 1)) {
            e.start(); e.replica("a", 8_000_000, 3); e.replica("b", 8_000_000, 0); e.replica("c", 8_000_000, 0);
            e.live(3); e.burst(120, 0); e.done();
            waitFor(() -> Files.exists(e.dados("a").resolve("eventos-a.txt"))
                    && Files.readString(e.dados("a").resolve("eventos-a.txt")).contains("ACK_ANTES_DE_GRAVAR"), 15);
            e.killReplica("a"); e.report(3);
            assertTrue(Files.readString(e.result.resolve("relatorio.txt")).contains("DIVERGÊNCIA"));
            e.replica("d", 8_000_000, 0); e.r(3);
            e.row(0, 0, "ArquivoCheck: ACK sem bin", "sim após MORTA", "ACK emitido antes da escrita; processo terminado na janela");
        }
    }

    private static void suspender() throws Exception {
        try (var e = new Run("falha4", 4, 1)) {
            e.start(); e.replicas(List.of("a", "b", "c"), 8_000_000); e.burst(120, 0); e.done(); e.r(3);
            e.replica("d", 8_000_000, 0); e.live(4);
            // Esgotar por rondas normais os desafios (sem os reutilizar), para isolar a
            // contagem de SUSPEITA do mecanismo independente de timeout de posse.
            waitFor(() -> Files.readAllLines(e.lider.resolve("desafios.txt")).isEmpty(), 110);
            long rondas = e.events().lines().filter(s -> s.endsWith(";RONDA_RECONCILIACAO")).count();
            waitFor(() -> e.events().lines().filter(s -> s.endsWith(";RONDA_RECONCILIACAO")).count() > rondas, 12);
            Thread.sleep(2200);
            e.signal("a", true);
            try { Thread.sleep(10_000); } finally { e.signal("a", false); }
            waitFor(() -> e.events().contains("REPARACAO;"), 15); e.r(3); e.physical(3);
            var eventos = e.events().lines().toList();
            Instant primeira = eventos.stream().filter(s -> s.contains(";REPARACAO;")).map(s -> Instant.parse(s.substring(0, s.indexOf(';')))).findFirst().orElseThrow();
            assertFalse("Reparação da Falha 4 deve anteceder MORTA", eventos.stream()
                    .filter(s -> s.contains("ESTADO a ") && s.endsWith(" -> MORTA"))
                    .anyMatch(s -> Instant.parse(s.substring(0, s.indexOf(';'))).isBefore(primeira)));
            assertFalse(e.events().contains("POSSE_FALHOU;"));
            e.report(3); e.row(0, 0, "SUSPEITA contada como perdida", "sim, prematura", "suspensão real de 10s; comparar instante SUSPEITA e REPARACAO");
        }
    }

    @FunctionalInterface interface Condition { boolean ok() throws Exception; }
    static void waitFor(Condition condition, int seconds) throws Exception {
        long limit = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (!condition.ok()) {
            if (System.nanoTime() > limit) throw new AssertionError("Prazo esgotado: " + seconds + "s");
            Thread.sleep(100);
        }
    }

    static final class Node implements AutoCloseable {
        final Process process;
        final BlockingQueue<String> lines = new LinkedBlockingQueue<>();
        final BufferedWriter input;
        Node(Path dir, String classe, int fault, int port, int alfa, boolean semDefesa, String... args) throws Exception {
            Files.createDirectories(dir);
            var command = new ArrayList<>(List.of(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                    "-Dtpf.ensaio=true", "-Dtpf.falha=" + fault, "-Dtpf.porto=" + port,
                    "-Dtpf.ensaio.atrasoStoreMs=" + (fault == 1 ? 2000 : 0),
                    "-Dtpf.margem.bytes=0", "-Dtpf.alfa=" + alfa, "-Dtpf.falha1.semDefesaLocal=" + semDefesa,
                    "-cp", CP, classe));
            command.addAll(List.of(args));
            process = new ProcessBuilder(command).directory(dir.toFile()).redirectError(ProcessBuilder.Redirect.appendTo(dir.resolve("stderr.txt").toFile())).start();
            Files.writeString(dir.resolve("processos.csv"), Instant.now() + ";" + process.pid() + ";" + classe + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            input = process.outputWriter(StandardCharsets.UTF_8);
            Thread reader = new Thread(() -> {
                try (var r = process.inputReader(StandardCharsets.UTF_8)) { for (String s; (s = r.readLine()) != null;) lines.add(s); }
                catch (IOException ignored) { }
            }); reader.setDaemon(true); reader.start();
        }
        String read() throws Exception {
            String line = lines.poll(90, TimeUnit.SECONDS);
            if (line == null) throw new AssertionError("Sem resposta do processo " + process.pid() + "; vivo=" + process.isAlive());
            return line;
        }
        String call(String text) throws Exception { input.write(text); input.newLine(); input.flush(); return read(); }
        @Override public void close() throws Exception {
            if (!process.isAlive()) return;
            if (!System.getProperty("os.name").startsWith("Windows")) {
                new ProcessBuilder("kill", "-9", Long.toString(process.pid())).start().waitFor();
            } else process.destroyForcibly();
            if (!process.waitFor(10, TimeUnit.SECONDS)) throw new AssertionError("Processo não terminou");
        }
    }

    static final class Run implements AutoCloseable {
        final String name; final int fault, alfa, port;
        final Path root, result; Path lider;
        final Map<String, Node> replicas = new ConcurrentHashMap<>();
        final Map<String, Long> quotas = new LinkedHashMap<>();
        Node leader; boolean semDefesa; long referenceCount, expectedLogs;
        final ScheduledExecutorService amostrador = Executors.newSingleThreadScheduledExecutor();
        volatile boolean medirFalha;
        volatile int minMedido = Integer.MAX_VALUE;
        Run(String name, int fault, int alfa) throws Exception {
            this.name = name; this.fault = fault; this.alfa = alfa;
            root = Files.createDirectories(RAW.resolve(name)); result = Files.createDirectories(OUTPUT.resolve(name));
            lider = Files.createDirectories(root.resolve("lider"));
            try (var socket = new ServerSocket(0)) { port = socket.getLocalPort(); }
            System.out.println("EXPERIENCIA " + name + " " + Instant.now());
            amostrador.scheduleWithFixedDelay(() -> {
                if (!medirFalha) return;
                try {
                    for (var c : entries()) if (c.estado() == EntradaCatalogo.Estado.DURAVEL) {
                        int count = 0;
                        for (var item : replicas.entrySet()) if (item.getValue().process.isAlive() && Files.exists(bin(item.getKey(), c))) count++;
                        minMedido = Math.min(minMedido, count);
                    }
                } catch (Exception ignored) { /* Troca de pasta durante o arranque; a próxima amostra retoma. */ }
            }, 100, 100, TimeUnit.MILLISECONDS);
        }
        void start() throws Exception { leader = new Node(lider, "tpf.ExperimentNode", fault, port, alfa, semDefesa); assertEquals("READY", leader.read()); }
        Path dados(String id) { return root.resolve("replica-" + id).resolve("dados-" + id); }
        Path bin(String id, EntradaCatalogo chunk) { return dados(id).resolve(chunk.chunkId() + ".bin"); }
        void replica(String id, long quota, int falha) throws Exception {
            boolean known = quotas.containsKey(id);
            String token = known ? null : leader.call("TOKEN"); quotas.put(id, quota);
            var args = new ArrayList<>(List.of(id, "ws://127.0.0.1:" + port, Long.toString(quota)));
            if (token != null) args.add(token);
            replicas.put(id, new Node(root.resolve("replica-" + id), "tpf.ReplicaService", fault == 1 && falha == 0 ? 1 : falha, port, alfa, semDefesa, args.toArray(String[]::new)));
        }
        void replicas(List<String> ids, long quota) throws Exception { for (String id : ids) replica(id, quota, 0); live(ids.size()); }
        void live(int n) throws Exception { waitFor(() -> leader.call("LIVE").equals(Integer.toString(n)), 25); }
        void burst(int n, int interval) throws Exception { expectedLogs = logs() + n; assertEquals("OK", leader.call("BURST " + n + " " + interval)); }
        void done() throws Exception { waitFor(() -> leader.call("BUSY").equals("false"), 65); assertEquals(expectedLogs, logs()); }
        long logs() throws Exception { return Files.exists(lider.resolve("registos.log")) ? Files.readAllLines(lider.resolve("registos.log")).size() : 0; }
        String events() throws Exception { return Files.exists(lider.resolve("eventos-lider.txt")) ? Files.readString(lider.resolve("eventos-lider.txt")) : ""; }
        long writesAfter(String marker) throws Exception {
            var linhas = events().lines().toList();
            var inicio = linhas.stream().filter(s -> s.contains(marker)).map(s -> Instant.parse(s.substring(0, s.indexOf(';')))).findFirst();
            if (inicio.isEmpty()) return 0;
            return linhas.stream().filter(s -> s.contains(";REGISTO;"))
                    .filter(s -> !Instant.parse(s.substring(0, s.indexOf(';'))).isBefore(inicio.get())).count();
        }
        List<EntradaCatalogo> entries() throws Exception { return Catalog.deManifesto(Files.readAllBytes(lider.resolve("catalogo.txt"))); }
        void r(int n) throws Exception {
            waitFor(() -> !entries().isEmpty() && entries().stream().mapToLong(EntradaCatalogo::lsnAte).max().orElse(0) == logs()
                    && leader.call("CHECK " + n).equals("true"), 45);
        }
        void physical(int n) throws Exception {
            waitFor(() -> { for (var c : entries()) { int count = 0; for (String id : quotas.keySet()) if (Files.exists(bin(id, c))) count++; if (count != n) return false; } return true; }, 25);
        }
        byte[] manifesto(String id, long lsn) throws Exception {
            Path f = dados(id).resolve("manifesto.bin"); byte[] key = Files.readAllBytes(lider.resolve("master.key"));
            waitFor(() -> Files.exists(f) && Manifestos.abrir(key, Wire.Manifesto.decode(Files.readString(f))).catalogo().stream()
                    .anyMatch(c -> c.estado() == EntradaCatalogo.Estado.DURAVEL && c.lsnAte() >= lsn), 25);
            return Files.readAllBytes(f);
        }
        void killReplica(String id) throws Exception {
            medirFalha = true;
            Files.writeString(root.resolve("falhas.txt"), id + ";" + Instant.now() + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            replicas.remove(id).close();
        }
        void stopLeader() throws Exception { if (leader != null) { leader.close(); leader = null; } }
        void stopReplicas() throws Exception { for (var node : replicas.values()) node.close(); replicas.clear(); }
        void recover(byte[] antigo, int falha) throws Exception {
            stopLeader(); medirFalha = false; stopReplicas(); referenceCount = logs();
            Path novo = Files.createDirectories(root.resolve("recuperado"));
            for (String file : List.of("master.key", "replicas.txt")) Files.copy(lider.resolve(file), novo.resolve(file));
            Path ref = Files.createDirectories(root.resolve("referencia"));
            for (String file : List.of("registos.log", "eventos-lider.txt")) Files.copy(lider.resolve(file), ref.resolve(file));
            if (antigo != null) Files.write(dados("a").resolve("manifesto.bin"), antigo);
            lider = novo; leader = new Node(lider, "tpf.ExperimentNode", falha, port, alfa, false);
            if (antigo != null) { replica("a", quotas.get("a"), 0); Thread.sleep(2000); }
            for (String id : new ArrayList<>(quotas.keySet())) if (antigo == null || !id.equals("a")) replica(id, quotas.get(id), 0);
            assertEquals("READY", leader.read());
            Path copiaReferencia = Files.createDirectories(novo.resolve("referencia"));
            for (String file : List.of("registos.log", "eventos-lider.txt")) Files.copy(ref.resolve(file), copiaReferencia.resolve(file));
        }
        void signal(String id, boolean stop) throws Exception {
            medirFalha = true;
            long pid = replicas.get(id).process.pid();
            Files.writeString(root.resolve("sinais.txt"), Instant.now() + ";" + id + ";" + (stop ? "STOP_PEDIDO" : "CONT_PEDIDO") + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            Process p;
            if (System.getProperty("os.name").startsWith("Windows")) {
                String method = stop ? "NtSuspendProcess" : "NtResumeProcess";
                String code = "$ProgressPreference='SilentlyContinue'; Add-Type -TypeDefinition 'using System; using System.Runtime.InteropServices; public class NativeE204 { [DllImport(\"ntdll.dll\")] public static extern int " + method + "(IntPtr h); }'; $procE204=Get-Process -Id " + pid + "; if ([NativeE204]::" + method + "($procE204.Handle) -ne 0) { exit 1 }";
                String encoded = Base64.getEncoder().encodeToString(code.getBytes(StandardCharsets.UTF_16LE));
                p = new ProcessBuilder("powershell.exe", "-NoProfile", "-NonInteractive", "-EncodedCommand", encoded).inheritIO().start();
            } else p = new ProcessBuilder("kill", stop ? "-STOP" : "-CONT", Long.toString(pid)).start();
            assertEquals(0, p.waitFor());
            Files.writeString(root.resolve("sinais.txt"), Instant.now() + ";" + id + ";" + (stop ? "STOP" : "CONT") + "\n", StandardOpenOption.APPEND);
        }
        void report(int r) throws Exception {
            Files.writeString(result.resolve("origem.txt"), root + "\n" + Instant.now() + "\n");
            Path eventosReferencia = lider.resolve("referencia/eventos-lider.txt");
            if (Files.exists(eventosReferencia)) Files.copy(eventosReferencia, result.resolve("eventos-referencia.txt"), StandardCopyOption.REPLACE_EXISTING);
            for (String id : quotas.keySet()) {
                Path log = dados(id).resolve("eventos-" + id + ".txt");
                if (Files.exists(log)) Files.copy(log, result.resolve("eventos-" + id + ".txt"), StandardCopyOption.REPLACE_EXISTING);
            }
            if (name.equals("falha2") || name.equals("falha6")) {
                var validacao = new StringBuilder("chunkId;sha256_bin;versaoChave;salt;nonce\n");
                for (var c : entries()) validacao.append(c.chunkId()).append(';')
                        .append(Protocol.sha256(Files.readAllBytes(lider.resolve("selados/" + c.chunkId() + ".bin"))))
                        .append(';').append(Files.readString(lider.resolve("selados/" + c.chunkId() + ".hdr")).strip()).append('\n');
                Files.writeString(result.resolve("validacao-cifra.csv"), validacao);
            }
            try (var out = new PrintStream(result.resolve("relatorio.txt").toFile(), StandardCharsets.UTF_8)) {
                ArquivoCheck.imprimir(lider, quotas.keySet().stream().map(this::dados).toList(), Files.exists(root.resolve("falhas.txt")) ? root.resolve("falhas.txt") : null, r, out);
            }
            for (String file : List.of("registos.log", "catalogo.txt", "eventos-lider.txt", "desempenho.csv")) if (Files.exists(lider.resolve(file))) Files.copy(lider.resolve(file), result.resolve(file), StandardCopyOption.REPLACE_EXISTING);
            for (String file : List.of("falhas.txt", "sinais.txt")) if (Files.exists(root.resolve(file))) Files.copy(root.resolve(file), result.resolve(file), StandardCopyOption.REPLACE_EXISTING);
        }
        void row(long writes, long lost, String detection, String repair, String detail) throws Exception {
            String minimo = minMedido == Integer.MAX_VALUE ? "n/a" : Integer.toString(minMedido);
            Path csv = OUTPUT.resolve("medicoes.csv");
            var linhas = Files.exists(csv) ? new ArrayList<>(Files.readAllLines(csv)) : new ArrayList<String>();
            linhas.removeIf(s -> s.startsWith(name + ";"));
            linhas.add(name + ";" + writes + ";" + minimo + ";" + lost + ";" + detection + ";" + repair + ";" + detail.replace(';', ','));
            Files.write(csv, linhas);
        }
        @Override public void close() throws Exception { medirFalha = false; amostrador.shutdownNow(); try { stopLeader(); } finally { stopReplicas(); } }
    }
}
