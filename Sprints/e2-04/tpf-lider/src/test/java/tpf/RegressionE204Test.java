package tpf;

import static org.junit.Assert.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.Test;

public class RegressionE204Test {
    @Test public void inventarioNaoSubstituiAckENaoImpedeRevalidacao() throws Exception {
        Path root = Files.createTempDirectory("revalidar-");
        var catalog = new Catalog(root.resolve("catalogo.txt"), 3, 2);
        var registry = new ReplicaRegistry(new Placement(0, 1), 6000, 10000, e -> {});
        var sealed = ChunkCrypto.seal(new byte[32], new byte[4096]);
        catalog.adicionar(sealed.id(), 1, 1, sealed.ciphertext().length);
        for (String id : List.of("a", "b", "c")) {
            registry.registar(id); registry.onHeartbeat(id, 5000, 5000, 1);
            catalog.adicionarReplica(sealed.id(), id);
        }
        assertEquals(EntradaCatalogo.Estado.SELADO, catalog.entrada(sealed.id()).estado());
        var timer = Executors.newSingleThreadScheduledExecutor();
        var stores = new LinkedBlockingQueue<String>();
        var eventos = new LinkedBlockingQueue<String>();
        try (var co = new ReplicationCoordinator(root, catalog, registry, timer,
                (topic, message) -> { stores.add(topic.substring("tpf-r-".length())); return true; },
                eventos::add, 3, 3, 1000)) {
            assertTrue(co.reparar(catalog.entrada(sealed.id()), sealed, "a"));
            String primeira = stores.poll(2, TimeUnit.SECONDS);
            assertNotNull(primeira);
            co.ack(primeira, new String[]{"ACK", primeira, sealed.id(), sealed.id()});
            assertEquals(EntradaCatalogo.Estado.SELADO, catalog.entrada(sealed.id()).estado());
            String segunda = stores.poll(2, TimeUnit.SECONDS);
            co.ack(segunda, new String[]{"ACK", segunda, sealed.id(), sealed.id()});
            assertEquals(EntradaCatalogo.Estado.DURAVEL, catalog.entrada(sealed.id()).estado());
            assertTrue(eventos.stream().anyMatch(e -> e.startsWith("REPARACAO;" + sealed.id() + ";a;")));
        } finally { timer.shutdownNow(); }
    }

    @Test public void propriedadesAtivamFalhasReaisEExigemModoEnsaio() throws Exception {
        try {
            System.setProperty("tpf.falha", "6");
            assertThrows(IllegalStateException.class, () -> ChunkCrypto.seal(new byte[32], new byte[32]));
            System.setProperty("tpf.ensaio", "true");
            var zero = ChunkCrypto.seal(new byte[32], new byte[32]);
            assertArrayEquals(new byte[12], zero.nonce());
            assertArrayEquals(new byte[32], ChunkCrypto.open(new byte[32], zero));
            System.setProperty("tpf.falha", "2");
            var errado = ChunkCrypto.seal(new byte[32], new byte[32]);
            assertEquals(Protocol.sha256(new byte[32]), errado.id());
            assertNotEquals(Protocol.sha256(errado.ciphertext()), errado.id());
            System.setProperty("tpf.falha", "1");
            var registry = new ReplicaRegistry(new Placement(0, 1), 6000, 10000, e -> {});
            registry.registar("a"); registry.onHeartbeat("a", 0, 100, 1);
            assertEquals(List.of("a"), registry.reserveAndChoose("c1", 60, 1, Set.of()));
            assertEquals(List.of("a"), registry.reserveAndChoose("c2", 60, 1, Set.of()));
            System.setProperty("tpf.falha", "0");
            assertEquals(List.of("a"), registry.reserveAndChoose("c3", 60, 1, Set.of()));
            assertTrue(registry.reserveAndChoose("c4", 60, 1, Set.of()).isEmpty());
        } finally { System.clearProperty("tpf.falha"); System.clearProperty("tpf.ensaio"); }
    }
}
