package tpf;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.BiPredicate;
import java.util.function.Function;
import java.util.function.IntSupplier;

/** Correlaciona respostas sem bloquear a thread que as recebe no hub. */
final class ReplicaRequests {
    record ManifestoRecebido(String replica, Wire.Manifesto manifesto) { }
    record Pedido<T>(boolean enviado, T resposta) { }
    private record Pendente<T>(String replica, CompletableFuture<T> resposta) { }

    private static final class Recolha {
        final String pedido = UUID.randomUUID().toString();
        final Map<String, ManifestoRecebido> manifestos = new LinkedHashMap<>();
        final Map<String, Wire.Inventario> inventarios = new LinkedHashMap<>();
    }

    private final BiPredicate<String, String> publicar;
    private final long espera;
    private final Map<String, Pendente<Wire.Data>> dados = new ConcurrentHashMap<>();
    private final Map<String, Pendente<Wire.Posse>> posses = new ConcurrentHashMap<>();
    private final Object difusao = new Object();
    private Recolha recolhaManifestos;
    private Recolha recolhaInventarios;

    ReplicaRequests(BiPredicate<String, String> publicar, long espera) {
        this.publicar = publicar;
        this.espera = espera;
    }

    Wire.Data fetch(String replica, String chunk) throws InterruptedException {
        return pedir(replica, dados, p -> new Wire.Fetch(p, chunk).encode()).resposta();
    }

    Pedido<Wire.Posse> posse(String replica, DesafiosPosse.Item desafio) throws InterruptedException {
        return pedir(replica, posses, p -> new Wire.PossePedido(p, desafio.chunk(), desafio.inicio(),
                desafio.comprimento(), desafio.nonce()).encode());
    }

    private <T> Pedido<T> pedir(String replica, Map<String, Pendente<T>> pendentes, Function<String, String> mensagem)
            throws InterruptedException {
        String pedido = UUID.randomUUID().toString();
        var resposta = new CompletableFuture<T>();
        var pendente = new Pendente<>(replica, resposta);
        pendentes.put(pedido, pendente);
        try {
            if (!publicar.test(Protocol.topico(replica), mensagem.apply(pedido))) return new Pedido<>(false, null);
            return new Pedido<>(true, resposta.get(espera, TimeUnit.MILLISECONDS));
        } catch (ExecutionException | TimeoutException exception) {
            return new Pedido<>(true, null);
        } finally {
            pendentes.remove(pedido, pendente);
        }
    }

    void onData(String origem, Wire.Data data) {
        validarOrigem(origem, data.replica());
        completar(dados, data.pedido(), origem, data);
    }

    void onPosse(String origem, Wire.Posse posse) {
        validarOrigem(origem, posse.replica());
        completar(posses, posse.pedido(), origem, posse);
    }

    private <T> void completar(Map<String, Pendente<T>> pendentes, String pedido, String origem, T resposta) {
        var pendente = pendentes.get(pedido);
        if (pendente != null && pendente.replica().equals(origem)) pendente.resposta().complete(resposta);
    }

    void onManifesto(String origem, Wire.Manifesto manifesto) {
        synchronized (difusao) {
            if (recolhaManifestos == null) return;
            // A mensagem do enunciado não inclui pedido nem réplica. O hub fornece a origem,
            // e o líder abre uma única janela de recolha no arranque.
            if (recolhaManifestos.manifestos.putIfAbsent(origem, new ManifestoRecebido(origem, manifesto)) == null) {
                difusao.notifyAll();
            }
        }
    }

    boolean onInventario(String origem, Wire.Inventario inventario) {
        validarOrigem(origem, inventario.replica());
        synchronized (difusao) {
            if (recolhaInventarios == null || !recolhaInventarios.pedido.equals(inventario.pedido())) return false;
            if (recolhaInventarios.inventarios.put(origem, inventario) == null) difusao.notifyAll();
            return true;
        }
    }

    List<ManifestoRecebido> manifestos(long esperaMs, IntSupplier esperadas) throws InterruptedException {
        var recolha = new Recolha();
        synchronized (difusao) {
            if (recolhaManifestos != null) throw new IllegalStateException("Já está a recolher manifestos.");
            recolhaManifestos = recolha;
        }
        try {
            recolher(() -> publicar.test(Protocol.CONTROLO, new Wire.ManifestoPedido(recolha.pedido).encode()),
                    () -> recolha.manifestos.size(), esperadas, esperaMs, true);
            synchronized (difusao) {
                return new ArrayList<>(recolha.manifestos.values());
            }
        } finally {
            synchronized (difusao) { recolhaManifestos = null; }
        }
    }

    List<Wire.Inventario> inventarios(long esperaMs, IntSupplier esperadas) throws InterruptedException {
        var recolha = new Recolha();
        synchronized (difusao) {
            if (recolhaInventarios != null) throw new IllegalStateException("Já está a recolher inventários.");
            recolhaInventarios = recolha;
        }
        try {
            recolher(() -> publicar.test(Protocol.CONTROLO, new Wire.InventarioPedido(recolha.pedido).encode()),
                    () -> recolha.inventarios.size(), esperadas, esperaMs, false);
            synchronized (difusao) {
                return new ArrayList<>(recolha.inventarios.values());
            }
        } finally {
            synchronized (difusao) { recolhaInventarios = null; }
        }
    }

    private void recolher(Runnable enviar, IntSupplier recebidas, IntSupplier esperadas, long esperaMs,
                          boolean aguardarJanela) throws InterruptedException {
        long fim = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(esperaMs);
        while (true) {
            // Reenvia a difusão para incluir réplicas ainda a estabelecer a ligação.
            enviar.run();
            synchronized (difusao) {
                int n = esperadas.getAsInt();
                if (!aguardarJanela && n > 0 && recebidas.getAsInt() >= n) return;
                long restante = fim - System.nanoTime();
                if (restante <= 0) return;
                TimeUnit.NANOSECONDS.timedWait(difusao, Math.min(restante, TimeUnit.MILLISECONDS.toNanos(250)));
            }
        }
    }

    static void validarOrigem(String autenticada, String declarada) {
        if (!autenticada.equals(declarada)) throw new IllegalArgumentException("Réplica da resposta inválida.");
    }
}
