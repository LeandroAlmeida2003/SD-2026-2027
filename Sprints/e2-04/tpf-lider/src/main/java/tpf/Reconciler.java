package tpf;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.BiPredicate;

final class Reconciler implements AutoCloseable {
    private record Prioridade(EntradaCatalogo entrada, int copias) { }

    private final AtomicBoolean manifestoPendente = new AtomicBoolean();
    private final Path selados;
    private final Catalog catalog;
    private final ReplicaRegistry registry;
    private final ReplicationCoordinator coordinator;
    private final ReplicaRequests pedidos;
    private final DesafiosPosse desafios;
    private final Manifestos manifestos;
    private final Recovery recovery;
    private final BiPredicate<String, String> publicar;
    private final LeaderEvents eventos;
    private final ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(tarefa -> {
        var thread = new Thread(tarefa, "arquivo-reconciliador");
        thread.setDaemon(true);
        return thread;
    });

    Reconciler(Path selados, Catalog catalog, ReplicaRegistry registry, ReplicationCoordinator coordinator,
               ReplicaRequests pedidos, DesafiosPosse desafios, Manifestos manifestos,
               Recovery recovery, BiPredicate<String, String> publicar, LeaderEvents eventos) {
        this.selados = selados;
        this.catalog = catalog;
        this.registry = registry;
        this.coordinator = coordinator;
        this.pedidos = pedidos;
        this.desafios = desafios;
        this.manifestos = manifestos;
        this.recovery = recovery;
        this.publicar = publicar;
        this.eventos = eventos;
    }

    void start() {
        executor.scheduleWithFixedDelay(this::executar, 0, Wire.RECONCILIACAO_MS, TimeUnit.MILLISECONDS);
    }

    void catalogoAlterado() {
        if (!manifestoPendente.compareAndSet(false, true)) return;
        try {
            executor.execute(() -> {
                manifestoPendente.set(false);
                try {
                    fase("MANIFESTO", manifestos::publicarManifesto);
                } catch (InterruptedException exception) {
                    Thread.currentThread().interrupt();
                }
            });
        } catch (RejectedExecutionException exception) {
            manifestoPendente.set(false);
        }
    }

    private void executar() {
        try {
            ronda();
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    synchronized void ronda() throws InterruptedException {
        eventos.registar("RONDA_RECONCILIACAO");
        fase("REPARAR", this::repararSubreplicados);
        fase("EXCESSO", this::removerExcesso);
        fase("POSSE", this::desafiarPosse);
        fase("MANIFESTO", manifestos::publicarManifesto);
    }

    @FunctionalInterface
    private interface Fase {
        void executar() throws IOException, GeneralSecurityException, InterruptedException;
    }

    private void fase(String nome, Fase fase) throws InterruptedException {
        try {
            fase.executar();
        } catch (IOException | GeneralSecurityException | RuntimeException exception) {
            eventos.registar("ERRO;" + nome + ";" + exception.getClass().getSimpleName());
        }
    }

    void repararSubreplicados() throws IOException, InterruptedException {
        int r = catalog.r();
        var prioridades = catalog.snapshot().stream()
                .map(e -> new Prioridade(e, catalog.copiasNaoMortas(e.chunkId(), registry).size()))
                .filter(p -> p.copias() < r || p.entrada().estado() == EntradaCatalogo.Estado.SELADO)
                .sorted(Comparator.comparingInt(Prioridade::copias).thenComparingLong(p -> p.entrada().lsnDe()))
                .toList();
        int tentadas = 0;
        for (var prioridade : prioridades) {
            var entrada = catalog.entrada(prioridade.entrada().chunkId());
            if (entrada == null || coordinator.emCurso(entrada.chunkId())) continue;
            eventos.registar("SUBREPLICADO;" + entrada.chunkId() + ";" + prioridade.copias() + "/" + r);
            if (tentadas == Wire.REPARACOES_POR_RONDA) continue;
            // Evita FETCH se não houver uma réplica que possa receber este chunk.
            var possuidoras = entrada.replicas();
            if (entrada.estado() != EntradaCatalogo.Estado.SELADO && registry.snapshot().stream().noneMatch(rp -> rp.estado() != HeartbeatMonitor.Estado.MORTA
                    && rp.livre() >= entrada.tamanho() && !possuidoras.contains(rp.id()))) continue;
            tentadas++;
            var sealed = obterLocal(entrada.chunkId());
            String origem = "selados";
            if (sealed == null) {
                var obtido = recovery.pedirChunk(entrada, false, true, new ArrayList<>());
                if (obtido == null) continue;
                origem = obtido.replica();
                sealed = obtido.sealed();
            }
            coordinator.reparar(entrada, sealed, origem);
        }
    }

    private Sealed obterLocal(String chunk) {
        try {
            byte[] dados = Files.readAllBytes(selados.resolve(chunk + ".bin"));
            if (!Protocol.sha256(dados).equals(chunk)) {
                eventos.registar("INTEGRIDADE;" + chunk + ";selados");
                return null;
            }
            String cabecalho = Files.readString(selados.resolve(chunk + ".hdr"));
            return Sealed.read(chunk, cabecalho, dados);
        } catch (IOException | IllegalArgumentException exception) {
            return null;
        }
    }

    void removerExcesso() throws IOException {
        for (var entrada : catalog.snapshot()) {
            String id = entrada.chunkId();
            synchronized (catalog) {
                var copias = catalog.copiasNaoMortas(id, registry);
                int excesso = copias.size() - catalog.r();
                if (excesso <= 0) continue;
                eventos.registar("EXCESSO;" + id + ";" + copias.size());
                var candidatas = registry.snapshot().stream()
                        .filter(r -> copias.contains(r.id()))
                        .sorted(Comparator.comparingLong(ReplicaRegistry.Snapshot::livre)
                                .thenComparing(ReplicaRegistry.Snapshot::id)).toList();
                for (var replica : candidatas) {
                    if (publicar.test(Protocol.topico(replica.id()), new Wire.Delete(id).encode())) {
                        catalog.removerReplica(id, replica.id());
                        eventos.registar("REMOVIDO;" + id + ";" + replica.id());
                        if (--excesso == 0) break;
                    }
                }
            }
        }
    }

    void desafiarPosse() throws IOException, InterruptedException {
        var vivas = new HashSet<String>();
        registry.snapshot().stream().filter(r -> r.estado() == HeartbeatMonitor.Estado.VIVA)
                .forEach(r -> vivas.add(r.id()));
        Map<String, List<String>> elegiveis = new HashMap<>();
        for (var entrada : catalog.snapshot()) {
            var origem = entrada.replicas().stream().filter(vivas::contains).toList();
            if (!origem.isEmpty()) elegiveis.put(entrada.chunkId(), origem);
        }
        var item = desafios.retirar(elegiveis::containsKey);
        if (item == null) return;
        var candidatas = elegiveis.get(item.chunk());
        String replica = candidatas.get(ThreadLocalRandom.current().nextInt(candidatas.size()));
        var pedido = pedidos.posse(replica, item);
        var resposta = pedido.resposta();
        if (pedido.enviado() && (resposta == null || !item.esperado().equals(resposta.hash()))) {
            eventos.registar("POSSE_FALHOU;" + item.chunk() + ";" + replica);
            recovery.invalidarCopia(item.chunk(), replica);
        }
    }

    void onInventario(String replica, List<String> chunkIds) throws IOException {
        if (registry.consumirRegresso(replica)) eventos.registar("REGRESSO;" + replica);
        synchronized (catalog) {
            var presentes = new HashSet<>(chunkIds);
            for (var entrada : catalog.snapshot()) {
                if (presentes.contains(entrada.chunkId())) {
                    catalog.adicionarReplica(entrada.chunkId(), replica);
                } else {
                    if (catalog.removerReplica(entrada.chunkId(), replica)) {
                        eventos.registar("INVENTARIO_FALTA;" + entrada.chunkId() + ";" + replica);
                    }
                }
            }
            for (String id : chunkIds) {
                if (catalog.entrada(id) == null) {
                    publicar.test(Protocol.topico(replica), new Wire.Delete(id).encode());
                }
            }
        }
    }

    @Override public void close() { executor.shutdownNow(); }
}
