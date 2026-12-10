package tpf;

import static org.junit.Assert.*;

import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiPredicate;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SprintProtocolTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void desafioConsumidoComRespostaIncorretaRetiraCopia() throws Exception {
        var pasta = temp.getRoot().toPath();
        var eventos = new LeaderEvents(pasta);
        var registry = new ReplicaRegistry(new Placement(0, 1), 6000, 10000, eventos::registar);
        registry.registar("b");
        registry.onHeartbeat("b", 1024, 8000, 10);
        byte[] dados = new byte[1024];
        String id = Protocol.sha256(dados);
        var catalogo = new Catalog(pasta.resolve("catalogo.txt"), 3, 2);
        catalogo.adicionar(id, 1, 1, dados.length);
        catalogo.adicionarReplica(id, "b");
        var desafios = new DesafiosPosse(pasta.resolve("desafios.txt"));
        desafios.acrescentar(id, dados);
        var pedidos = new AtomicReference<ReplicaRequests>();
        var delete = new ArrayList<String>();
        BiPredicate<String, String> transporte = (topico, mensagem) -> {
            assertEquals(Protocol.topico("b"), topico);
            if (mensagem.startsWith("POSSE?;")) {
                var query = Wire.PossePedido.decode(mensagem);
                String respostaIncorreta = Protocol.hashPosse(query.nonce(), new byte[]{1});
                pedidos.get().onPosse("b", new Wire.Posse("b", query.pedido(), respostaIncorreta));
            } else {
                delete.add(Wire.Delete.decode(mensagem).chunkId());
            }
            return true;
        };
        pedidos.set(new ReplicaRequests(transporte, 300));
        var recovery = new Recovery(pasta, new byte[32], catalogo, registry, pedidos.get(),
                null, desafios, transporte, eventos);
        try (var reconciler = new Reconciler(pasta, catalogo, registry, null, pedidos.get(),
                desafios, null, recovery, transporte, eventos)) {
            reconciler.desafiarPosse();
        }
        assertTrue(catalogo.copias(id).isEmpty());
        assertEquals(List.of(id), delete);
        assertTrue(Files.readString(eventos.ficheiro()).contains("POSSE_FALHOU;" + id + ";b"));
        assertEquals(7, Files.readAllLines(pasta.resolve("desafios.txt")).size());
    }

    @Test
    public void fetchIgnoraRespostaDeOutraReplicaOuPessoa() throws Exception {
        byte[] dados = new byte[16];
        String id = Protocol.sha256(dados);
        var cifra = new Wire.Cifra(id, 1, new byte[32], new byte[12], dados);
        var contexto = new AtomicReference<ReplicaRequests>();
        var pedidoCerto = new AtomicReference<String>();
        BiPredicate<String, String> transporte = (topico, mensagem) -> {
            var fetch = Wire.Fetch.decode(mensagem);
            pedidoCerto.set(fetch.pedido());
            var pedidos = contexto.get();
            assertThrows(IllegalArgumentException.class,
                    () -> pedidos.onData("c", new Wire.Data("b", fetch.pedido(), cifra)));
            pedidos.onData("c", new Wire.Data("c", fetch.pedido(), cifra));
            pedidos.onData("b", new Wire.Data("b", "atrasado", cifra));
            pedidos.onData("b", Wire.Data.decode(new Wire.Data("b", fetch.pedido(), cifra).encode()));
            return true;
        };
        contexto.set(new ReplicaRequests(transporte, 300));
        var resposta = contexto.get().fetch("b", id);
        assertEquals("b", resposta.replica());
        assertEquals(pedidoCerto.get(), resposta.pedido());
        assertArrayEquals(dados, resposta.cifra().dados());
    }
}
