package tpf;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.file.Path;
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
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor(task -> {
        Thread thread = new Thread(task, "arquivo-replicacao");
        thread.setDaemon(true);
        return thread;
    });
    private final LongSupplier agora;
    private final Opcoes opcoes;

    LeaderReplication(Path pasta, InetSocketAddress endereco, Opcoes opcoes, LongSupplier agora) throws IOException {
        this.opcoes = opcoes;
        this.agora = agora;
        eventos = new LeaderEvents(pasta);
        registry = new ReplicaRegistry(new Placement(opcoes.margem(), opcoes.alfa()),
                opcoes.suspeitaMs(), opcoes.mortaMs(), eventos::registar);
        catalog = new Catalog(pasta.resolve("catalogo.txt"), opcoes.r(), opcoes.wMin());
        hub = new PubSubHub(endereco, pasta.resolve("replicas.txt"), opcoes.tokenMs(),
                agora, registry, this::receber, eventos::registar);
        coordinator = new ReplicationCoordinator(pasta.resolve("selados"), catalog, registry, timer,
                hub::publish, eventos::registar, opcoes.r(), opcoes.rondas(), opcoes.ackMs());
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
    }

    void chunkPublicado(String id, long lsnDe, long lsnAte, long bytes, boolean recuperado) throws IOException {
        catalog.adicionar(id, lsnDe, lsnAte, bytes);
        if (!recuperado) {
            hub.pronto().thenRun(() -> coordinator.replicar(id, bytes));
        }
    }

    private void receber(String origem, String mensagem) {
        String[] campos = mensagem.split(";", -1);
        switch (campos[0]) {
            case "ACK" -> coordinator.ack(origem, campos);
            case "HB" -> {
                if (campos.length != 4 || !origem.equals(campos[1])) {
                    throw new IllegalArgumentException("HB inválido");
                }
                long usados = Long.parseLong(campos[2]);
                long quota = Long.parseLong(campos[3]);
                if (usados < 0 || quota < 0) {
                    throw new IllegalArgumentException("HB inválido");
                }
                registry.onHeartbeat(origem, usados, quota, agora.getAsLong());
            }
            case "INVENTARIO" -> {
                if (campos.length != 3 || !origem.equals(campos[1])) {
                    throw new IllegalArgumentException("INVENTARIO inválido");
                }
                String[] ids = campos[2].isEmpty() ? new String[0] : campos[2].split(",", -1);
                for (String id : ids) {
                    if (!Protocol.chunkId(id)) throw new IllegalArgumentException("INVENTARIO inválido");
                }
                eventos.registar("INVENTARIO " + origem + " " + ids.length + " chunks");
            }
            default -> throw new IllegalArgumentException("Mensagem desconhecida");
        }
    }

    String estado() {
        var resumo = catalog.resumo();
        String total = String.format(Locale.ROOT, "Chunks SELADO %d · DURAVEL %d · subreplicados %d · alvo %d",
                resumo.selados(), resumo.duraveis(), resumo.subreplicados(), opcoes.r());
        String linhas = registry.snapshot().stream()
                .map(item -> String.format(Locale.ROOT, "%s · %s · %d/%d bytes · %d chunks",
                        item.id(), item.estado(), item.usados(), item.quota(),
                        resumo.porReplica().getOrDefault(item.id(), 0)))
                .collect(Collectors.joining("\n"));
        return total + "\n" + (linhas.isEmpty() ? "Sem réplicas registadas." : linhas);
    }

    void aguardarEscritas() {
        try {
            coordinator.aguardar(opcoes.ackMs() * opcoes.rondas() + 1000);
        } catch (InterruptedException exception) {
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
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
