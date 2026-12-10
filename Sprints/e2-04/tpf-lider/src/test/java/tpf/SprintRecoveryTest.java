package tpf;

import static org.junit.Assert.*;
import static tpf.SprintFixture.*;

import java.nio.file.Files;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.List;
import org.junit.Test;

public class SprintRecoveryTest {
    @Test
    public void figura4ReparaERecupera90De95() throws Exception {
        try (var e = new SprintFixture("11a-figura4", 1)) {
            e.ligar(List.of("a", "b", "c"));
            for (int i = 1; i <= 90; i++) e.arquivo.registar("autor", "arquivo", "Registo inicial " + i);
            e.selar();
            e.esperarR(3);
            String chunk = e.lider.catalog.snapshot().get(0).chunkId();
            byte[] antigo = e.manifesto("a", 90);
            e.ligar("d", QUOTA);
            e.esperarVivas(4);
            e.desligar("a");
            e.esperarEstado("a", HeartbeatMonitor.Estado.SUSPEITA);
            assertFalse(e.eventos().contains("REPARACAO;" + chunk));
            e.esperarEstado("a", HeartbeatMonitor.Estado.MORTA);
            e.esperarR(3);
            assertTrue(e.eventos().contains("REPARACAO;" + chunk + ";selados;d"));
            esperar(() -> Files.isRegularFile(e.dados("d").resolve("manifesto.bin"))
                    && versao(Files.readAllBytes(e.dados("d").resolve("manifesto.bin"))) > versao(antigo));
            e.abrirArquivo();
            e.rajada(5);
            e.perderDisco();
            Files.write(e.dados("a").resolve("manifesto.bin"), antigo);
            e.recuperar("a");
            assertEquals(90, e.registos().size());
            assertTrue(e.eventos().contains("RECUPERADO;1;90;90"));
            assertTrue(e.eventos().contains("MANIFESTO_IGNORADO;" + versao(antigo) + ";a"));
            e.esperarR(3);
            esperar(() -> e.copiasFisicas(chunk) == 3);
            assertEquals(List.of(89L, 90L), e.lider.recovery.recuperar(89, 90).stream().map(Registo::lsn).toList());
            String relatorio = e.relatorio(3);
            assertTrue(relatorio.contains("Nunca selados (5): [91, 92, 93, 94, 95]"));
            assertTrue(relatorio.contains("Registos duráveis perdidos (0)"));
            assertTrue(relatorio.contains("Ocorrências de texto em claro: 0"));
            assertEquals(91L, e.arquivo.registar("autor", "arquivo", "Primeira escrita após a recuperação"));
            e.medir("11(a);90 recuperados;5 perdidos;3 cópias;LSN seguinte 91");
        }
    }

    @Test
    public void recuperaRajadaDe300() throws Exception {
        ensaio300(false);
    }

    @Test
    public void recuperaRajadaDe300EIgnoraManifestoAntigo() throws Exception {
        ensaio300(true);
    }

    private void ensaio300(boolean usarAntigo) throws Exception {
        try (var e = new SprintFixture(usarAntigo ? "11e-manifesto-antigo" : "11e-lider", 1)) {
            e.ligar(IDS);
            e.rajada(100);
            e.selar();
            e.esperarR(3);
            byte[] antigo = e.manifesto("a", 100);
            e.abrirArquivo();
            e.rajada(200);
            esperar(() -> e.lider.catalog.ultimoLsn() > 100 && e.lider.catalog.snapshot().stream()
                    .allMatch(c -> c.estado() == EntradaCatalogo.Estado.DURAVEL));
            long ultimoDuravel = e.lider.catalog.ultimoLsn();
            assertTrue(ultimoDuravel < 300);
            e.manifesto("b", ultimoDuravel);
            e.manifesto("c", ultimoDuravel);
            if (usarAntigo) e.desligar("a");
            e.perderDisco();
            if (usarAntigo) Files.write(e.dados("a").resolve("manifesto.bin"), antigo);
            e.recuperar(usarAntigo ? "a" : null);
            assertEquals(ultimoDuravel, e.registos().size());
            if (usarAntigo) assertTrue(e.eventos().contains("MANIFESTO_IGNORADO;" + versao(antigo) + ";a"));
            e.esperarR(3);
            assertTrue(e.relatorio(3).contains("Registos duráveis perdidos (0)"));
            e.medir("11(e);300 aceites;duraveis=" + ultimoDuravel + ";perdidos=" + (300 - ultimoDuravel)
                    + (usarAntigo ? ";manifesto antigo ignorado" : ";sem substituição de manifesto"));
        }
    }

    @Test
    public void recuperaComDadosCorrompidosTrocadosEEmFalta() throws Exception {
        try (var e = new SprintFixture("11f-integridade", 1)) {
            e.ligar(List.of("b", "c", "d"));
            for (int i = 0; i < 8; i++) {
                e.arquivo.registar("autor", "arquivo", "Teste " + i + " " + "x".repeat(51_000));
            }
            e.esperarR(3);
            var chunks = e.lider.catalog.snapshot();
            assertEquals(8, chunks.size());

            var parcial = chunks.get(0);
            inverterByte(e.bin("b", parcial.chunkId()));
            // Com b/c/d, b vence o desempate por ID. O RTT dos pares fica maior durante a consulta.
            for (String id : List.of("b", "c", "d")) e.lider.registry.onRtt(id, id.equals("b") ? 0 : 500);
            var recuperados = e.lider.recovery.recuperarDetalhado(1, 1);
            assertEquals(1, recuperados.registos().size());
            assertTrue(recuperados.falhas().contains("INTEGRIDADE;" + parcial.chunkId() + ";b"));

            e.ligar("a", QUOTA);
            e.esperarVivas(4);
            e.esperarR(3);
            e.manifesto("c", 8);
            e.perderDisco();
            inverterByte(e.bin("b", chunks.get(1).chunkId()));
            var c1 = e.bin("c", chunks.get(2).chunkId());
            var c2 = e.bin("c", chunks.get(3).chunkId());
            byte[] original = Files.readAllBytes(c1);
            Files.write(c1, Files.readAllBytes(c2));
            Files.write(c2, original);
            for (int i = 4; i < 7; i++) Files.delete(e.bin("d", chunks.get(i).chunkId()));
            e.recuperar(null);
            assertEquals(8, e.registos().size());
            assertTrue(e.eventos().contains("RECUPERADO;1;8;8"));
            for (int i = 4; i < 7; i++) {
                assertTrue(e.eventos().contains("INVENTARIO_FALTA;" + chunks.get(i).chunkId() + ";d"));
            }
            // Se o arranque recebeu dados válidos primeiro, audita a cópia restante por leitura parcial.
            for (int i = 2; i < 4; i++) {
                var chunk = chunks.get(i);
                esperar(() -> {
                    String eventos = e.eventos();
                    if (eventos.contains("INTEGRIDADE;" + chunk.chunkId() + ";c")
                            || eventos.contains("POSSE_FALHOU;" + chunk.chunkId() + ";c")) return true;
                    for (String id : IDS) e.lider.registry.onRtt(id, id.equals("c") ? 0 : 500);
                    assertEquals(1, e.lider.recovery.recuperar(chunk.lsnDe(), chunk.lsnAte()).size());
                    return false;
                });
            }
            e.esperarR(3);
            String relatorio = e.relatorio(3);
            assertTrue(relatorio.contains("Registos duráveis perdidos (0)"));
            assertTrue(relatorio.contains("Ocorrências de texto em claro: 0"));
            e.medir("11(f);1 byte alterado;2 ficheiros trocados;3 ficheiros apagados;8 recuperados;0 perdidos");
        }
    }

    @Test
    public void autenticaVersaoDoManifestoEAChave() throws Exception {
        var chave = new byte[32];
        var valido = Manifestos.criar(chave, 9, new byte[0]);
        assertEquals(9L, Manifestos.abrir(chave, Wire.Manifesto.decode(valido.encode())).versao());
        assertThrows(GeneralSecurityException.class, () -> Manifestos.abrir(chave, new Wire.Manifesto(10, valido.cifra())));
        chave[0] = 1;
        assertThrows(GeneralSecurityException.class, () -> Manifestos.abrir(chave, valido));
    }

    private static long versao(byte[] dados) {
        return Wire.Manifesto.decode(new String(dados, StandardCharsets.UTF_8)).versao();
    }

    private static void inverterByte(java.nio.file.Path file) throws java.io.IOException {
        byte[] dados = Files.readAllBytes(file);
        dados[0] ^= 1;
        Files.write(file, dados);
    }
}
