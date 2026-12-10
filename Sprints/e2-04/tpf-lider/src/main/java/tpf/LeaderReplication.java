package tpf;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

final class LeaderReplication implements AutoCloseable {
    record Opcoes(int r, int wMin, int rondas, int margem, double alfa, long ackMs,
                  long suspeitaMs, long mortaMs, long tokenMs, long monitorMs) {
        static Opcoes wire() {
            long monitor = Math.max(1, Math.min(500, Wire.PERIODO_HB_MS));
            return new Opcoes(Wire.R, Wire.W_MIN, Wire.MAX_RONDAS, Wire.MARGEM_BYTES, Wire.ALFA,
                    Wire.ACK_TIMEOUT_MS, Wire.SUSPEITA_MS, Wire.MORTA_MS, Wire.TOKEN_VALIDADE_MS, monitor);
        }
    }

    final LeaderEvents eventos;
    final Catalog catalog;
    final ReplicaRegistry registry;
    final PubSubHub hub;
    private final ReplicationCoordinator coordinator;
    private final ReplicaRequests pedidos;
    private final DesafiosPosse desafios;
    private final Manifestos manifestos;
    final Recovery recovery;
    final Reconciler reconciler;
    private volatile boolean discoPerdido;
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "arquivo-replicacao");
        thread.setDaemon(true);
        return thread;
    });
    private final LongSupplier agora;
    private final Path selados;
    private final Opcoes opcoes;

    LeaderReplication(Path pasta, InetSocketAddress endereco, Opcoes opcoes, LongSupplier agora) throws IOException {
        this(pasta, endereco, opcoes, agora, null, false);
    }

    LeaderReplication(Path pasta, InetSocketAddress endereco, Opcoes opcoes, LongSupplier agora,
                      byte[] masterKey, boolean discoPerdido) throws IOException {
        this.opcoes = opcoes;
        this.discoPerdido = discoPerdido;
        this.agora = agora;
        eventos = new LeaderEvents(pasta);
        registry = new ReplicaRegistry(new Placement(opcoes.margem(), opcoes.alfa()),
                opcoes.suspeitaMs(), opcoes.mortaMs(), eventos::registar);
        catalog = new Catalog(pasta.resolve("catalogo.txt"), opcoes.r(), opcoes.wMin());
        hub = new PubSubHub(endereco, pasta.resolve("replicas.txt"), opcoes.tokenMs(),
                agora, registry, this::receber, eventos::registar);
        coordinator = new ReplicationCoordinator(pasta.resolve("selados"), catalog, registry, timer,
                hub::publish, eventos::registar, opcoes.r(), opcoes.rondas(), opcoes.ackMs());
        pedidos = new ReplicaRequests(hub::publish, opcoes.ackMs());
        if (masterKey != null) {
            desafios = new DesafiosPosse(pasta.resolve("desafios.txt"));
            manifestos = new Manifestos(pasta.resolve("manifesto.versao"), masterKey, catalog, registry,
                    hub::publish, eventos, agora);
            recovery = new Recovery(pasta, masterKey, catalog, registry, pedidos, manifestos, desafios,
                    hub::publish, eventos);
            reconciler = new Reconciler(pasta.resolve("selados"), catalog, registry, coordinator, pedidos,
                    desafios, manifestos, recovery, hub::publish, eventos);
        } else {
            desafios = null;
            manifestos = null;
            recovery = null;
            reconciler = null;
        }
        selados = pasta.resolve("selados");
    }

    void start() throws IOException, InterruptedException {
        hub.start();
        try {
            hub.pronto().get(10, TimeUnit.SECONDS);
        } catch (ExecutionException | TimeoutException exception) {
            throw new IOException("Não foi possível iniciar o hub WebSocket.", exception);
        }
        timer.scheduleWithFixedDelay(() -> registry.atualizarEstados(agora.getAsLong()),
                opcoes.monitorMs(), opcoes.monitorMs(), TimeUnit.MILLISECONDS);
        if (discoPerdido) {
            recovery.recuperarTudo();
            discoPerdido = false;
        } else {
            catalog.garantirPersistido();
        }
    }

    void iniciarManutencao() {
        if (reconciler != null) reconciler.start();
    }

    void chunkPublicado(String id, long lsnDe, long lsnAte, long bytes, boolean recuperado) throws IOException {
        if (desafios != null && !recuperado) {
            desafios.acrescentar(id, Files.readAllBytes(selados.resolve(id + ".bin")));
        }
        catalog.adicionar(id, lsnDe, lsnAte, bytes);
        if (reconciler != null) reconciler.catalogoAlterado();
        if (!recuperado) {
            hub.pronto().thenRun(() -> coordinator.replicar(id, bytes));
        }
    }

    private void receber(String origem, String mensagem) {
        String[] campos = mensagem.split(";", -1);
        switch (campos[0]) {
            case "ACK" -> {
                long antes = catalog.revisao();
                coordinator.ack(origem, campos);
                if (reconciler != null && antes != catalog.revisao()) reconciler.catalogoAlterado();
            }
            case "HB" -> {
                if ((campos.length != 4 && campos.length != 5) || !origem.equals(campos[1])) {
                    throw new IllegalArgumentException("HB inválido");
                }
                long usados = Long.parseLong(campos[2]);
                long quota = Long.parseLong(campos[3]);
                long versao = campos.length == 5 ? Long.parseLong(campos[4]) : 0;
                if (usados < 0 || quota < 0 || versao < 0) {
                    throw new IllegalArgumentException("HB inválido");
                }
                registry.onHeartbeat(origem, usados, quota, versao, agora.getAsLong());
                if (reconciler != null) hub.medirHeartbeat(origem);
            }
            case "INVENTARIO" -> {
                var inventario = Wire.Inventario.decode(mensagem);
                boolean recolhido = pedidos.onInventario(origem, inventario);
                eventos.registar("INVENTARIO " + origem + " " + inventario.chunks().size() + " chunks");
                if (!recolhido && !discoPerdido && reconciler != null
                        && Wire.INVENTARIO_LIGACAO.equals(inventario.pedido())) {
                    try {
                        reconciler.onInventario(origem, inventario.chunks());
                        reconciler.catalogoAlterado();
                    } catch (IOException exception) {
                        eventos.registar("ERRO;INVENTARIO;" + origem);
                    }
                }
            }
            case "DATA" -> pedidos.onData(origem, Wire.Data.decode(mensagem));
            case "POSSE" -> pedidos.onPosse(origem, Wire.Posse.decode(mensagem));
            case "MANIFESTO" -> pedidos.onManifesto(origem, Wire.Manifesto.decode(mensagem));
            default -> throw new IllegalArgumentException("Mensagem desconhecida");
        }
    }

    String estado() {
        var resumo = catalog.resumo();
        int r = catalog.r();
        var naoMortas = registry.snapshot().stream()
                .filter(p -> p.estado() != HeartbeatMonitor.Estado.MORTA)
                .map(ReplicaRegistry.Snapshot::id).collect(Collectors.toSet());
        List<Long> contagens = catalog.snapshot().stream()
                .map(item -> item.replicas().stream().filter(naoMortas::contains).count()).toList();
        long menos = contagens.stream().filter(n -> n < r).count();
        long iguais = contagens.stream().filter(n -> n == r).count();
        long mais = contagens.size() - menos - iguais;
        String total = String.format(Locale.ROOT,
                "Chunks SELADO %d · DURAVEL %d · alvo %d\nCópias < R: %d · = R: %d · > R: %d\nManifesto v%d · reparações em curso: %d",
                resumo.selados(), resumo.duraveis(), r, menos, iguais, mais,
                manifestos == null ? 0 : manifestos.versao(), coordinator.reparacoesEmCurso());
        String linhas = registry.snapshot().stream()
                .map(item -> String.format(Locale.ROOT, "%s · %s · %d/%d bytes · %d chunks · manifesto v%d",
                        item.id(), item.estado(), item.usados(), item.quota(),
                        resumo.porReplica().getOrDefault(item.id(), 0), item.versaoManifesto()))
                .collect(Collectors.joining("\n"));
        return total + "\n" + (linhas.isEmpty() ? "Sem réplicas registadas." : linhas);
    }

    void configurarR(int r) { catalog.configurarR(r); }

    void aguardarEscritas() {
        try {
            coordinator.aguardar(opcoes.ackMs() * opcoes.rondas() + 1000);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        if (reconciler != null) reconciler.close();
        coordinator.close();
        timer.shutdownNow();
        try {
            hub.stop(1000);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    static long agoraMs() {
        return TimeUnit.NANOSECONDS.toMillis(System.nanoTime());
    }
}
