package tpf;

import static org.junit.Assert.*;
import static tpf.SprintFixture.*;

import java.nio.file.Files;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.Test;

public class SprintMaintenanceTest {
    @Test
    public void comparaColocacaoNosTresAlfas() throws Exception {
        for (int alfa = 0; alfa <= 2; alfa++) {
            try (var e = new SprintFixture("11b-alfa-" + alfa, alfa)) {
                e.ligar("a", 100_000);
                e.ligar("b", 150_000);
                e.ligar("c", 185_000);
                e.ligar("d", 225_000);
                e.esperarVivas(4);
                e.rajada(400);
                e.selar();
                e.lider.aguardarEscritas();
                esperar(() -> e.eventos().contains("SUBREPLICADO"));
                String relatorio = e.relatorio(3);
                assertTrue(relatorio.contains("Desvio-padrão: "));
                assertFalse(relatorio.contains("EXCEDE_QUOTA"));
                e.medir("11(b);alfa=" + alfa + ";400 escritas");
            }
        }
    }

    @Test
    public void reparaPorFetchETrataORegressoDeTresReplicas() throws Exception {
        for (String id : List.of("a", "b", "c")) {
            try (var e = new SprintFixture("11c-falha-" + id, 1)) {
                e.ligar(List.of("a", "b", "c"));
                e.rajada(100);
                e.selar();
                e.esperarR(3);
                String primeiro = e.lider.catalog.snapshot().get(0).chunkId();
                Files.delete(e.pasta.resolve("selados/" + primeiro + ".bin"));
                e.ligar("d", QUOTA);
                e.esperarVivas(4);
                e.abrirArquivo();
                e.desligar(id);
                e.rajada(200);
                e.selar();
                e.esperarEstado(id, HeartbeatMonitor.Estado.MORTA);
                e.esperarR(3);
                assertTrue(e.eventos().contains("REPARACAO;" + primeiro));
                assertFalse(e.eventos().contains("REPARACAO;" + primeiro + ";selados;"));
                e.ligar(id, QUOTA);
                e.esperarVivas(4);
                esperar(() -> e.eventos().contains("REGRESSO;" + id));
                esperar(() -> e.eventos().contains("REMOVIDO;" + primeiro));
                esperar(() -> e.copiasFisicas(primeiro) == 3);
                assertEquals(300, e.registos().size());
                e.relatorio(3);
                e.medir("11(c);" + id + ";200 escritas após a falha;0 perdidos;3 cópias finais");
            }
        }
    }

    @Test
    public void convergeRDoisQuatroTresEAdicionaReplica() throws Exception {
        try (var e = new SprintFixture("11d-config-r", 1)) {
            e.ligar(IDS);
            e.rajada(180);
            e.selar();
            e.esperarR(3);
            for (int r : List.of(2, 4, 3)) {
                long inicio = System.nanoTime();
                e.lider.configurarR(r);
                e.esperarR(r);
                e.medir("11(d);R=" + r + ";convergencia_ms=" + TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - inicio));
            }
            e.ligar("e", 10_000_000);
            e.esperarVivas(5);
            e.abrirArquivo();
            e.rajada(200);
            e.selar();
            e.esperarR(3);
            var novos = e.lider.catalog.chunksEntre(181, 380);
            long deE = novos.stream().filter(c -> c.replicas().contains("e")).count();
            e.relatorio(3);
            e.medir("11(d);E;chunks=" + deE + "/" + novos.size());
        }
    }
}
