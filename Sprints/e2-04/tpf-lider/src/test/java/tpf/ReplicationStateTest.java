package tpf;

import static org.junit.Assert.*;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ReplicationStateTest {
    @Rule public TemporaryFolder temp = new TemporaryFolder();

    @Test
    public void cincoReplicasExigemTresAckDistintosEPersistem() throws Exception {
        Path file = temp.getRoot().toPath().resolve("catalogo.txt");
        Catalog catalog = new Catalog(file, 5, 2);
        String id = Protocol.sha256(new byte[] {1});
        catalog.adicionar(id, 1, 50, 42);
        catalog.confirmar(id, "a");
        catalog.confirmar(id, "a");
        catalog.confirmar(id, "b");
        assertEquals(EntradaCatalogo.Estado.SELADO, catalog.entrada(id).estado());
        catalog.confirmar(id, "c");
        Catalog reaberto = new Catalog(file, 5, 2);
        assertEquals(EntradaCatalogo.Estado.DURAVEL, reaberto.entrada(id).estado());
        assertEquals(Set.of("a", "b", "c"), reaberto.copias(id));
        assertEquals(1, reaberto.resumo().subreplicados());
    }

    @Test
    public void reservaAtomicaAntesEDepoisDoAckETransicoes() throws Exception {
        List<String> eventos = new ArrayList<>();
        ReplicaRegistry registry = new ReplicaRegistry(new Placement(0, 1.0), 6, 10, eventos::add);
        registry.registar("a");
        registry.onHeartbeat("a", 0, 100, 0);
        var pool = Executors.newFixedThreadPool(2);
        try {
            CountDownLatch start = new CountDownLatch(1);
            var first = pool.submit(() -> { start.await(); return registry.reserveAndChoose("first", 60, 1, Set.of()); });
            var second = pool.submit(() -> { start.await(); return registry.reserveAndChoose("second", 60, 1, Set.of()); });
            start.countDown();
            boolean firstWon = !first.get().isEmpty();
            assertNotEquals(firstWon, !second.get().isEmpty());
            assertTrue(registry.confirmarReserva("a", firstWon ? "first" : "second"));
            assertTrue(registry.reserveAndChoose("third", 60, 1, Set.of()).isEmpty());
            registry.atualizarEstados(6);
            assertEquals(HeartbeatMonitor.Estado.SUSPEITA, registry.snapshot().get(0).estado());
            registry.atualizarEstados(10);
            assertEquals(HeartbeatMonitor.Estado.MORTA, registry.snapshot().get(0).estado());
            registry.onHeartbeat("a", 60, 100, 11);
            assertEquals(HeartbeatMonitor.Estado.VIVA, registry.snapshot().get(0).estado());
            assertEquals(40, registry.snapshot().get(0).livre());
            assertTrue(eventos.contains("ESTADO a SUSPEITA -> MORTA"));
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    public void colocacaoFiltraMargemExclusaoEReproduzPesos() {
        var candidatos = List.of(new Placement.Candidato("a", 8_000_000),
                new Placement.Candidato("b", 2_000_000), new Placement.Candidato("c", 4_000_000),
                new Placement.Candidato("d", 6_000_000), new Placement.Candidato("e", 65_536));
        var invertidos = new ArrayList<>(candidatos);
        java.util.Collections.reverse(invertidos);
        for (int alfa = 0; alfa <= 2; alfa++) {
            Placement placement = new Placement(65_536, alfa);
            var contagem = new java.util.TreeMap<String, Integer>();
            for (int chunk = 0; chunk < 10_000; chunk++) {
                String id = Protocol.sha256(new byte[] {(byte) (chunk >> 8), (byte) chunk});
                var escolha = placement.choose(id, 1, 1, candidatos, Set.of());
                assertEquals(escolha, placement.choose(id, 1, 1, invertidos, Set.of()));
                contagem.merge(escolha.get(0), 1, Integer::sum);
            }
            double somaPesos = Math.pow(8, alfa) + Math.pow(2, alfa) + Math.pow(4, alfa) + Math.pow(6, alfa);
            int i = 0;
            for (int quota : new int[] {8, 2, 4, 6}) {
                String id = String.valueOf((char) ('a' + i++));
                assertEquals(Math.pow(quota, alfa) / somaPesos, contagem.get(id) / 10_000.0, 0.02);
            }
            assertFalse(placement.choose("chunk", 1, 4, candidatos, Set.of("b")).contains("b"));
            System.out.printf("alfa=%d primeiras escolhas em 10000 chunks: %s%n", alfa, contagem);
        }
    }
}
