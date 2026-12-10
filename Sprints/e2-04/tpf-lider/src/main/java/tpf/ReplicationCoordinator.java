package tpf;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.function.BiPredicate;
import java.util.function.Consumer;

final class ReplicationCoordinator implements AutoCloseable {
    private static final class Escrita {
        final String id;
        final long tamanho;
        final Set<String> tentadas = new HashSet<>();
        final Set<String> pendentes = new HashSet<>();
        ScheduledFuture<?> prazo;
        int ronda;
        boolean reparacao;
        String store;
        String origem;

        Escrita(String id, long tamanho) {
            this.id = id;
            this.tamanho = tamanho;
        }
    }

    private final Path selados;
    private final Catalog catalog;
    private final ReplicaRegistry registry;
    private final ScheduledExecutorService timer;
    private final BiPredicate<String, String> publicar;
    private final Consumer<String> eventos;
    private final int maxRondas;
    private final long ackTimeout;
    private final Map<String, Escrita> escritas = new HashMap<>();
    private boolean fechado;

    ReplicationCoordinator(Path selados, Catalog catalog, ReplicaRegistry registry,
                           ScheduledExecutorService timer, BiPredicate<String, String> publicar,
                           Consumer<String> eventos, int r, int maxRondas, long ackTimeout) {
        this.selados = selados;
        this.catalog = catalog;
        this.registry = registry;
        this.timer = timer;
        this.publicar = publicar;
        this.eventos = eventos;
        this.maxRondas = maxRondas;
        this.ackTimeout = ackTimeout;
    }

    synchronized void replicar(String id, long tamanho) {
        if (fechado || escritas.containsKey(id) || catalog.confirmadas(id).size() >= catalog.r()) {
            return;
        }
        Escrita escrita = new Escrita(id, tamanho);
        escritas.put(id, escrita);
        escrita.prazo = timer.schedule(() -> primeiraRonda(escrita), 0, TimeUnit.MILLISECONDS);
    }

    private synchronized void primeiraRonda(Escrita escrita) {
        if (!fechado) ronda(escrita);
    }

    private void ronda(Escrita escrita) {
        eventos.accept("RONDA " + escrita.id + " " + ++escrita.ronda);
        int confirmadas = catalog.confirmadas(escrita.id).size();
        int faltam = catalog.r() - confirmadas;
        var exclude = new HashSet<>(escrita.tentadas);
        exclude.addAll(catalog.confirmadas(escrita.id));
        var escolhidas = new ArrayList<String>();
        // STORE idempotente volta a obter ACK de cópias conhecidas só por inventário.
        registry.snapshot().stream().filter(r -> r.estado() != HeartbeatMonitor.Estado.MORTA
                && catalog.copias(escrita.id).contains(r.id()) && !exclude.contains(r.id()))
                .limit(Math.max(0, faltam)).forEach(r -> escolhidas.add(r.id()));
        exclude.addAll(catalog.copias(escrita.id));
        escolhidas.addAll(registry.reserveAndChoose(escrita.id, escrita.tamanho,
                Math.max(0, faltam - escolhidas.size()), exclude));
        escrita.tentadas.addAll(escolhidas);
        escrita.pendentes.addAll(escolhidas);
        if (!escolhidas.isEmpty()) {
            try {
                String store = escrita.store == null ? mensagemStore(escrita.id) : escrita.store;
                for (String id : escolhidas) {
                    if (publicar.test(Protocol.topico(id), store)) {
                        eventos.accept("STORE " + escrita.id + " -> " + id);
                        if (escrita.origem != null) eventos.accept("REPARACAO;" + escrita.id + ";" + escrita.origem + ";" + id);
                    } else {
                        escrita.pendentes.remove(id);
                        registry.libertar(id, escrita.id);
                    }
                }
            } catch (IOException exception) {
                eventos.accept("ERRO leitura de chunk " + escrita.id);
                terminar(escrita);
                return;
            }
        }
        if (escrita.pendentes.size() < faltam) {
            subreplicado(escrita.id, confirmadas);
        }
        escrita.prazo = timer.schedule(() -> expirar(escrita), ackTimeout, TimeUnit.MILLISECONDS);
    }

    private String mensagemStore(String id) throws IOException {
        return "STORE;" + id + ";" + Protocol.b64(Files.readAllBytes(selados.resolve(id + ".hdr")))
                + ";" + Protocol.b64(Files.readAllBytes(selados.resolve(id + ".bin")));
    }

    synchronized void ack(String autentica, String[] campos) {
        String id = campos.length >= 3 && Protocol.chunkId(campos[2]) ? campos[2] : "-";
        String prefixo = "ACK-REJEITADO " + id + " " + autentica + " ";
        if (campos.length != 4 || !campos[1].equals(autentica) || !Protocol.chunkId(id) || !id.equals(campos[3])) {
            eventos.accept(prefixo + "id ou hash inválido");
            return;
        }
        Escrita escrita = escritas.get(id);
        if (escrita == null || !escrita.pendentes.contains(autentica)) {
            eventos.accept(prefixo + "sem STORE pendente");
            return;
        }
        try {
            var antes = catalog.entrada(id);
            var depois = catalog.confirmar(id, autentica);
            registry.confirmarReserva(autentica, id);
            escrita.pendentes.remove(autentica);
            eventos.accept("ACK " + id + " " + autentica);
            if (antes.estado() != depois.estado()) {
                eventos.accept("DURAVEL " + id);
            }
            if (escrita.reparacao ? escrita.pendentes.isEmpty() : catalog.confirmadas(id).size() >= catalog.r()) {
                terminar(escrita);
            }
        } catch (IOException exception) {
            eventos.accept(prefixo + "falha ao gravar catálogo");
        }
    }

    private synchronized void expirar(Escrita escrita) {
        if (fechado || escritas.get(escrita.id) != escrita) {
            return;
        }
        libertarPendentes(escrita);
        int copias = catalog.copias(escrita.id).size();
        if (!escrita.reparacao && escrita.ronda < maxRondas) {
            ronda(escrita);
        } else {
            subreplicado(escrita.id, copias);
            terminar(escrita);
        }
    }

    private void subreplicado(String id, int copias) {
        eventos.accept("SUBREPLICADO " + id + " " + copias + "/" + catalog.r());
    }

    private void libertarPendentes(Escrita escrita) {
        for (String id : escrita.pendentes) {
            registry.libertar(id, escrita.id);
        }
        escrita.pendentes.clear();
    }

    private void terminar(Escrita escrita) {
        libertarPendentes(escrita);
        if (escrita.prazo != null) escrita.prazo.cancel(false);
        escritas.remove(escrita.id);
        notifyAll();
    }

    synchronized boolean emCurso(String chunk) { return escritas.containsKey(chunk); }

    synchronized long reparacoesEmCurso() {
        return escritas.values().stream().filter(e -> e.reparacao).count();
    }

    synchronized boolean reparar(EntradaCatalogo entrada, Sealed sealed, String origem) {
        String id = entrada.chunkId();
        if (fechado || escritas.containsKey(id)) return false;
        if (entrada.estado() == EntradaCatalogo.Estado.SELADO) {
            var escrita = new Escrita(id, entrada.tamanho());
            escrita.origem = origem;
            escrita.store = "STORE;" + id + ";" + Protocol.b64(sealed.header().getBytes(java.nio.charset.StandardCharsets.UTF_8))
                    + ";" + Protocol.b64(sealed.ciphertext());
            escritas.put(id, escrita);
            escrita.prazo = timer.schedule(() -> primeiraRonda(escrita), 0, TimeUnit.MILLISECONDS);
            return true;
        }
        int faltam = catalog.r() - catalog.copiasNaoMortas(id, registry).size();
        if (faltam <= 0) return false;
        var candidatos = registry.reserveAndChoose(id, entrada.tamanho(), faltam, catalog.copias(id));
        if (candidatos.isEmpty()) return false;
        var escrita = new Escrita(id, entrada.tamanho());
        escrita.reparacao = true;
        escrita.pendentes.addAll(candidatos);
        escritas.put(id, escrita);
        String store = "STORE;" + id + ";" + Protocol.b64(sealed.header().getBytes(java.nio.charset.StandardCharsets.UTF_8))
                + ";" + Protocol.b64(sealed.ciphertext());
        for (String destino : candidatos) {
            if (publicar.test(Protocol.topico(destino), store)) {
                eventos.accept("REPARACAO;" + id + ";" + origem + ";" + destino);
            } else {
                escrita.pendentes.remove(destino);
                registry.libertar(destino, id);
            }
        }
        if (escrita.pendentes.isEmpty()) {
            terminar(escrita);
            return false;
        }
        escrita.prazo = timer.schedule(() -> expirar(escrita), ackTimeout, TimeUnit.MILLISECONDS);
        return true;
    }

    synchronized void aguardar(long timeoutMs) throws InterruptedException {
        long inicio = System.nanoTime();
        long timeout = TimeUnit.MILLISECONDS.toNanos(timeoutMs);
        while (!escritas.isEmpty()) {
            long restante = timeout - (System.nanoTime() - inicio);
            if (restante <= 0) {
                return;
            }
            TimeUnit.NANOSECONDS.timedWait(this, restante);
        }
    }

    @Override
    public synchronized void close() {
        fechado = true;
        for (Escrita escrita : new ArrayList<>(escritas.values())) {
            terminar(escrita);
        }
    }
}
