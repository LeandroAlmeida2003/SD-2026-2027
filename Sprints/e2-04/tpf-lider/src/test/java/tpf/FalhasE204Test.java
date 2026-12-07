package tpf;

import static org.junit.Assert.*;
import static org.junit.Assume.assumeTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import org.junit.Test;

/** Modelos negativos isolados. A propriedade serve para selecionar uma fixture, nunca para alterar o líder. */
public class FalhasE204Test {
    @Test
    public void falha1OcupacaoAcimaDaQuota() throws Exception {
        selecionar(1);
        var raiz = raiz(1);
        byte[] dados = new byte[120];
        String id = Protocol.sha256(dados);
        var replica = Files.createDirectory(raiz.resolve("dados-a"));
        var catalogo = new Catalog(raiz.resolve("catalogo.txt"), 3, 2);
        catalogo.adicionar(id, 1, 1, dados.length);
        catalogo.confirmar(id, "a");
        Files.writeString(replica.resolve("quota.bytes"), "100\n");
        // Estado resultante de duas escritas de 60 B que tenham usado a mesma reserva de 100 B.
        Files.write(replica.resolve(id + ".bin"), dados);
        Files.writeString(replica.resolve(id + ".hdr"), "fixture");
        assertTrue(relatorio(raiz, replica).contains("EXCEDE_QUOTA"));
    }

    @Test
    public void falha2IdentificadorQueNaoCorrespondeACifra() throws Exception {
        selecionar(2);
        byte[] chave = new byte[32];
        var claro = "Registo sintético do ensaio".getBytes(StandardCharsets.UTF_8);
        var selado = ChunkCrypto.seal(chave, claro);
        String idDoClaro = Protocol.sha256(claro);
        var fixture = new Sealed(idDoClaro, selado.keyVersion(), selado.salt(), selado.nonce(), selado.ciphertext());
        assertNotEquals(idDoClaro, selado.id());
        assertThrows(GeneralSecurityException.class, () -> ChunkCrypto.open(chave, fixture));
        Files.writeString(raiz(2).resolve("resultado.txt"), "Identificador incompatível detetado antes da cifra ser aberta.\n");
    }

    @Test
    public void falha3AckSemFicheiro() throws Exception {
        selecionar(3);
        var raiz = raiz(3);
        var replica = Files.createDirectory(raiz.resolve("dados-a"));
        var catalogo = new Catalog(raiz.resolve("catalogo.txt"), 3, 2);
        String id = Protocol.sha256(new byte[24]);
        catalogo.adicionar(id, 1, 1, 24);
        catalogo.confirmar(id, "a");
        // A cópia está confirmada no catálogo da fixture, mas o ficheiro nunca chegou ao disco.
        assertTrue(relatorio(raiz, replica).contains("disco=[] catálogo=[a] DIVERGÊNCIA"));
    }

    @Test
    public void falha4DiferencaEntreApenasVivaEContarSuspeita() throws Exception {
        selecionar(4);
        var raiz = raiz(4);
        var registry = new ReplicaRegistry(new Placement(0, 1), 6000, 10000, event -> { });
        var catalogo = new Catalog(raiz.resolve("catalogo.txt"), 3, 2);
        String id = Protocol.sha256(new byte[24]);
        catalogo.adicionar(id, 1, 1, 24);
        for (String replica : List.of("a", "b", "c")) {
            registry.registar(replica);
            registry.onHeartbeat(replica, 24, 100, replica.equals("a") ? 1000 : 10000);
            catalogo.confirmar(id, replica);
        }
        registry.atualizarEstados(10000);
        long vivas = registry.snapshot().stream().filter(r -> r.estado() == HeartbeatMonitor.Estado.VIVA).count();
        assertEquals(2, vivas);
        assertEquals(3, catalogo.copiasNaoMortas(id, registry).size());
        registry.atualizarEstados(11000);
        assertEquals(Set.of("b", "c"), catalogo.copiasNaoMortas(id, registry));
        Files.writeString(raiz.resolve("resultado.txt"), "Só VIVA: 2; VIVA ou SUSPEITA: 3; depois de MORTA: 2.\n");
    }

    @Test
    public void falha5PrimeiraRespostaPodeSerMaisAntiga() throws Exception {
        selecionar(5);
        var raiz = raiz(5);
        var catalogo = new Catalog(raiz.resolve("catalogo.txt"), 3, 2);
        byte[] chave = new byte[32];
        var v1 = Manifestos.criar(chave, 1, catalogo.paraManifesto());
        String id = Protocol.sha256(new byte[24]);
        catalogo.adicionar(id, 1, 1, 24);
        var v2 = Manifestos.criar(chave, 2, catalogo.paraManifesto());
        assertEquals(0, Manifestos.abrir(chave, v1).catalogo().size());
        assertEquals(1, Manifestos.abrir(chave, v2).catalogo().size());
        Files.writeString(raiz.resolve("resultado.txt"), "Primeira resposta v1: 0 chunks; versão v2 autenticada: 1 chunk.\n");
    }

    @Test
    public void falha6NonceZeroNaFixtureNaoAutentica() throws Exception {
        selecionar(6);
        byte[] chave = new byte[32];
        byte[] texto = new byte[32];
        var a = ChunkCrypto.seal(chave, texto);
        var b = ChunkCrypto.seal(chave, texto);
        assertFalse(Arrays.equals(a.nonce(), b.nonce()));
        byte[] nonceZero = new byte[12];
        assertFalse(Arrays.equals(a.nonce(), nonceZero));
        var fixture = new Sealed(a.id(), a.keyVersion(), a.salt(), nonceZero, a.ciphertext());
        assertThrows(GeneralSecurityException.class, () -> ChunkCrypto.open(chave, fixture));
        Files.writeString(raiz(6).resolve("resultado.txt"), "Nonce aleatório nas duas selagens e tag inválida com metadado alterado.\n");
    }

    private static void selecionar(int n) {
        int escolhida = Integer.getInteger("tpf.falha", 0);
        assumeTrue(escolhida == 0 || escolhida == n);
    }

    private static Path raiz(int n) throws Exception {
        Path saida = Files.createDirectories(Path.of(System.getProperty("tpf.experiencias.dir", "target/experiencias")));
        return Files.createTempDirectory(saida, "falha-" + n + "-");
    }

    private static String relatorio(Path raiz, Path replica) throws Exception {
        var bytes = new ByteArrayOutputStream();
        try (var out = new PrintStream(bytes, false, StandardCharsets.UTF_8)) {
            ArquivoCheck.imprimir(raiz, List.of(replica), null, 3, out);
        }
        String relatorio = bytes.toString(StandardCharsets.UTF_8);
        Files.writeString(raiz.resolve("relatorio.txt"), relatorio);
        return relatorio;
    }
}
