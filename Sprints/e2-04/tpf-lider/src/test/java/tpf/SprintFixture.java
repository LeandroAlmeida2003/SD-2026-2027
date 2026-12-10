package tpf;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

final class SprintFixture implements AutoCloseable {
    static final long QUOTA = 8_000_000;
    static final List<String> IDS = List.of("a", "b", "c", "d");
    final Path raiz;
    final byte[] chave;
    final Map<String, Long> quotas = new LinkedHashMap<>();
    private final Map<String, Worker> workers = new LinkedHashMap<>();
    private final double alfa;
    final int porto;
    Path pasta;
    LeaderReplication lider;
    Arquivo arquivo;
    long gerados;

    SprintFixture(String nome, double alfa) throws Exception {
        this.alfa = alfa;
        var saida = Files.createDirectories(Path.of(System.getProperty("tpf.experiencias.dir", "target/experiencias")));
        raiz = Files.createTempDirectory(saida, nome + "-");
        pasta = Files.createDirectory(raiz.resolve("lider"));
        chave = MasterKey.loadOrCreate(pasta.resolve("master.key"));
        lider = criar(0, false);
        lider.start();
        porto = lider.hub.getPort();
        abrirArquivo();
        lider.iniciarManutencao();
    }

    private LeaderReplication criar(int porto, boolean recuperar) throws IOException {
        return new LeaderReplication(pasta, new InetSocketAddress("127.0.0.1", porto),
                new LeaderReplication.Opcoes(3, 2, 3, 0, alfa, 550, 650, 1400, 60_000, 30),
                LeaderReplication::agoraMs, chave, recuperar);
    }

    void ligar(String id, long quota) throws Exception {
        String token = quotas.containsKey(id) ? null : lider.hub.gerarToken();
        quotas.put(id, quota);
        var replica = new ReplicaService(raiz, id, URI.create("ws://127.0.0.1:" + porto),
                quota, token, new ReplicaService.Tempos(120, 40, 240));
        var thread = new Thread(replica, "replica-local-" + id);
        workers.put(id, new Worker(replica, thread));
        thread.setDaemon(true);
        thread.start();
    }

    void ligar(List<String> ids) throws Exception {
        for (String id : ids) ligar(id, QUOTA);
        esperarVivas(workers.size());
    }

    void desligar(String id) throws Exception {
        var worker = workers.remove(id);
        if (worker == null) return;
        Files.writeString(raiz.resolve("falhas.txt"), id + ";" + Instant.now() + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        worker.close();
    }

    void esperarVivas(long n) throws Exception {
        esperar(() -> lider.registry.snapshot().stream().filter(r -> r.estado() == HeartbeatMonitor.Estado.VIVA).count() == n);
    }

    void esperarEstado(String id, HeartbeatMonitor.Estado estado) throws Exception {
        esperar(() -> lider.registry.snapshot().stream().anyMatch(r -> id.equals(r.id()) && r.estado() == estado));
    }

    void esperarR(int r) throws Exception {
        esperar(() -> !lider.catalog.snapshot().isEmpty() && lider.catalog.snapshot().stream()
                .allMatch(c -> lider.catalog.copiasNaoMortas(c.chunkId(), lider.registry).size() == r));
    }

    void abrirArquivo() throws IOException {
        arquivo = new Arquivo(pasta, chave, lider.eventos, lider::chunkPublicado, lider.catalog::ultimoLsn);
    }

    void selar() throws IOException {
        arquivo.close();
        arquivo = null;
    }

    void rajada(int n) throws IOException {
        for (int i = 0; i < n; i++) {
            arquivo.registar("autor", "arquivo", "Registo sintético " + ++gerados + " " + "x".repeat(512));
        }
    }

    void perderDisco() throws Exception {
        Path novo = Files.createDirectory(raiz.resolve("recuperado"));
        Files.copy(pasta.resolve("master.key"), novo.resolve("master.key"));
        Files.copy(pasta.resolve("replicas.txt"), novo.resolve("replicas.txt"));
        var ref = Files.createDirectory(raiz.resolve("referencia"));
        Files.copy(pasta.resolve("registos.log"), ref.resolve("registos.log"));
        Files.copy(pasta.resolve("eventos-lider.txt"), ref.resolve("eventos-lider.txt"));
        lider.close();
        lider = null;
        if (arquivo != null) selar();
        pasta = novo;
    }

    void recuperar(String religar) throws Exception {
        lider = criar(porto, true);
        if (religar != null) ligar(religar, quotas.get(religar));
        lider.start();
        abrirArquivo();
        lider.iniciarManutencao();
        var ref = Files.createDirectory(pasta.resolve("referencia"));
        for (String name : List.of("registos.log", "eventos-lider.txt")) {
            Files.copy(raiz.resolve("referencia").resolve(name), ref.resolve(name));
        }
    }

    Path dados(String id) { return raiz.resolve("dados-" + id); }
    Path bin(String id, String chunk) { return dados(id).resolve(chunk + ".bin"); }
    int copiasFisicas(String chunk) {
        return (int) quotas.keySet().stream().filter(id -> Files.isRegularFile(bin(id, chunk))).count();
    }

    byte[] manifesto(String id, long lsn) throws Exception {
        Path file = dados(id).resolve("manifesto.bin");
        esperar(() -> Files.isRegularFile(file) && Manifestos.abrir(chave, Wire.Manifesto.decode(Files.readString(file)))
                .catalogo().stream().anyMatch(c -> c.lsnAte() >= lsn && c.estado() == EntradaCatalogo.Estado.DURAVEL));
        return Files.readAllBytes(file);
    }

    String eventos() throws IOException { return Files.readString(pasta.resolve("eventos-lider.txt")); }
    List<Registo> registos() throws IOException {
        return Files.readAllLines(pasta.resolve("registos.log")).stream().map(Registo::ler).toList();
    }

    String relatorio(int r) throws IOException {
        var bytes = new ByteArrayOutputStream();
        var falhas = raiz.resolve("falhas.txt");
        try (var out = new PrintStream(bytes, false, StandardCharsets.UTF_8)) {
            ArquivoCheck.imprimir(pasta, quotas.keySet().stream().map(this::dados).toList(),
                    Files.exists(falhas) ? falhas : null, r, out);
        }
        String relatorio = bytes.toString(StandardCharsets.UTF_8);
        Files.writeString(raiz.resolve("relatorio.txt"), relatorio);
        return relatorio;
    }

    void medir(String texto) throws IOException {
        Files.writeString(raiz.resolve("metricas.txt"), texto + "\n", StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    }

    @FunctionalInterface interface Condicao { boolean ok() throws Exception; }
    static void esperar(Condicao condicao) throws Exception {
        long fim = System.nanoTime() + TimeUnit.SECONDS.toNanos(18);
        while (!condicao.ok()) {
            if (System.nanoTime() >= fim) throw new AssertionError("A condição não ficou verdadeira no prazo.");
            Thread.sleep(25);
        }
    }

    @Override public void close() throws Exception {
        try {
            if (arquivo != null) arquivo.close();
        } finally {
            try {
                if (lider != null) lider.close();
            } finally {
                for (var worker : workers.values()) worker.close();
            }
        }
    }

    private record Worker(ReplicaService replica, Thread thread) {
        void close() throws Exception {
            replica.close();
            thread.join(3000);
            if (thread.isAlive()) throw new IllegalStateException("Réplica de teste não terminou.");
        }
    }
}
