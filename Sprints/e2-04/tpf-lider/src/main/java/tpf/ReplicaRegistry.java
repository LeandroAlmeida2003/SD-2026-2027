package tpf;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Consumer;

final class ReplicaRegistry {
    record Snapshot(String id, HeartbeatMonitor.Estado estado, long usados, long quota,
                    long reservados, long ultimoHeartbeat, long rtt, long versaoManifesto) {
        long livre() { return Math.max(0, quota - usados) - reservados; }
    }

    private static final class Replica {
        final HeartbeatMonitor monitor = new HeartbeatMonitor();
        final Map<String, Long> reservas = new HashMap<>();
        long usados;
        long quota;
        long reservados;
        long rtt = Long.MAX_VALUE;
        long versaoManifesto;
        boolean regresso;
    }

    private final Map<String, Replica> replicas = new TreeMap<>();
    private final Placement placement;
    private final long suspeitaMs;
    private final long mortaMs;
    private final Consumer<String> eventos;

    ReplicaRegistry(Placement placement, long suspeitaMs, long mortaMs, Consumer<String> eventos) {
        this.placement = placement;
        this.suspeitaMs = suspeitaMs;
        this.mortaMs = mortaMs;
        this.eventos = eventos;
    }

    synchronized void registar(String id) {
        replicas.computeIfAbsent(id, ignored -> new Replica());
    }

    synchronized void remover(String id) {
        replicas.remove(id);
    }

    synchronized void onHeartbeat(String id, long usados, long quota, long agora) {
        onHeartbeat(id, usados, quota, 0, agora);
    }

    synchronized void onHeartbeat(String id, long usados, long quota, long versaoManifesto, long agora) {
        Replica replica = replicas.get(id);
        if (replica == null) {
            return;
        }
        var antes = replica.monitor.estado();
        replica.regresso |= antes == HeartbeatMonitor.Estado.MORTA && replica.monitor.recebeuHeartbeat();
        replica.versaoManifesto = versaoManifesto;
        replica.usados = usados;
        replica.quota = quota;
        replica.monitor.onHeartbeat(agora);
        transicao(id, antes, replica.monitor.estado());
    }

    synchronized void onRtt(String id, long millis) {
        var replica = replicas.get(id);
        if (replica != null && millis >= 0) replica.rtt = millis;
    }

    synchronized boolean consumirRegresso(String id) {
        var replica = replicas.get(id);
        if (replica == null || !replica.regresso) return false;
        replica.regresso = false;
        return true;
    }

    synchronized void atualizarEstados(long agora) {
        replicas.forEach((id, replica) -> {
            var antes = replica.monitor.estado();
            replica.monitor.atualizar(agora, suspeitaMs, mortaMs);
            transicao(id, antes, replica.monitor.estado());
        });
    }

    synchronized List<String> reserveAndChoose(String chunkId, long tamanho, int count, Set<String> exclude) {
        var candidatos = new ArrayList<Placement.Candidato>();
        replicas.forEach((id, replica) -> {
            if (replica.monitor.estado() != HeartbeatMonitor.Estado.MORTA && !replica.reservas.containsKey(chunkId)) {
                candidatos.add(new Placement.Candidato(id, snapshot(id, replica).livre()));
            }
        });
        List<String> escolhidas = placement.choose(chunkId, tamanho, count, candidatos, exclude);
        for (String id : escolhidas) {
            if (Falhas.ativa(1)) continue;
            Replica replica = replicas.get(id);
            replica.reservas.put(chunkId, tamanho);
            replica.reservados += tamanho;
        }
        return escolhidas;
    }

    synchronized boolean confirmarReserva(String id, String chunkId) {
        Replica replica = replicas.get(id);
        Long bytes = retirarReserva(replica, chunkId);
        if (bytes == null) {
            return false;
        }
        replica.usados += Math.min(bytes, Long.MAX_VALUE - replica.usados);
        return true;
    }

    synchronized void libertar(String id, String chunkId) {
        retirarReserva(replicas.get(id), chunkId);
    }

    private static Long retirarReserva(Replica replica, String chunkId) {
        if (replica == null) {
            return null;
        }
        Long bytes = replica.reservas.remove(chunkId);
        if (bytes != null) {
            replica.reservados -= bytes;
        }
        return bytes;
    }

    synchronized List<Snapshot> snapshot() {
        return replicas.entrySet().stream().map(e -> snapshot(e.getKey(), e.getValue())).toList();
    }

    private static Snapshot snapshot(String id, Replica replica) {
        return new Snapshot(id, replica.monitor.estado(), replica.usados, replica.quota,
                replica.reservados, replica.monitor.ultimoHeartbeat(), replica.rtt, replica.versaoManifesto);
    }

    private void transicao(String id, HeartbeatMonitor.Estado antes, HeartbeatMonitor.Estado depois) {
        if (antes != depois) {
            eventos.accept("ESTADO " + id + " " + antes + " -> " + depois);
        }
    }
}
