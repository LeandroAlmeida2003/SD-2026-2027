package tpf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.Arrays;
import java.util.List;
import java.util.function.BiPredicate;
import java.util.function.LongSupplier;
import java.util.stream.Collectors;

final class Manifestos {
    record Aberto(long versao, List<EntradaCatalogo> catalogo) { }

    private static final String FORMATO = "tpf-manifesto-v1;";
    private final Path ficheiroVersao;
    private final byte[] masterKey;
    private final Catalog catalog;
    private final ReplicaRegistry registry;
    private final BiPredicate<String, String> publicar;
    private final LeaderEvents eventos;
    private final LongSupplier agora;
    private long versao;
    private long ultimaRevisao = -1;
    private long ultimaPublicacao;
    private Wire.Manifesto anterior;

    Manifestos(Path ficheiroVersao, byte[] masterKey, Catalog catalog, ReplicaRegistry registry,
               BiPredicate<String, String> publicar, LeaderEvents eventos, LongSupplier agora) throws IOException {
        this.ficheiroVersao = ficheiroVersao;
        this.masterKey = masterKey.clone();
        this.catalog = catalog;
        this.registry = registry;
        this.publicar = publicar;
        this.eventos = eventos;
        this.agora = agora;
        if (Files.exists(ficheiroVersao)) {
            try {
                versao = Long.parseLong(Files.readString(ficheiroVersao).strip());
                if (versao < 0) throw new NumberFormatException();
            } catch (NumberFormatException exception) {
                throw new IOException("Versão local do manifesto inválida.", exception);
            }
        }
    }

    synchronized long versao() { return versao; }

    synchronized void publicarManifesto() throws IOException, GeneralSecurityException {
        var vivas = registry.snapshot().stream().filter(r -> r.estado() == HeartbeatMonitor.Estado.VIVA).toList();
        if (vivas.isEmpty()) return;
        long instante = agora.getAsLong();
        boolean mudou = catalog.revisao() != ultimaRevisao;
        if (mudou || instante - ultimaPublicacao >= Wire.MANIFESTO_MS || anterior == null) {
            var imagem = catalog.imagem();
            long novaVersao = Math.incrementExact(versao);
            var novo = criar(masterKey, novaVersao, imagem.dados());
            persistir(novaVersao);
            anterior = novo;
            ultimaRevisao = imagem.revisao();
            ultimaPublicacao = instante;
            String mensagem = novo.encode();
            var enviados = vivas.stream().filter(r -> publicar.test(Protocol.topico(r.id()), mensagem))
                    .map(ReplicaRegistry.Snapshot::id).collect(Collectors.joining(","));
            eventos.registar("MANIFESTO;" + novaVersao);
            if (!enviados.isEmpty()) eventos.registar("MANIFESTO_ENVIADO;" + novaVersao + ";" + enviados);
        } else {
            // Repete a última imagem para uma ligação recente ou uma publicação que se tenha perdido.
            String mensagem = anterior.encode();
            for (var replica : vivas) {
                if (replica.versaoManifesto() < versao) publicar.test(Protocol.topico(replica.id()), mensagem);
            }
        }
    }

    synchronized void recuperarVersao(long recuperada) throws IOException {
        persistir(Math.max(versao, recuperada));
    }

    private void persistir(long versao) throws IOException {
        AtomicFiles.gravar(ficheiroVersao, (versao + "\n").getBytes(StandardCharsets.UTF_8));
        this.versao = versao;
    }

    static Wire.Manifesto criar(byte[] chave, long versao, byte[] catalogo) throws GeneralSecurityException {
        byte[] prefixo = (FORMATO + versao + "\n").getBytes(StandardCharsets.UTF_8);
        byte[] dados = Arrays.copyOf(prefixo, prefixo.length + catalogo.length);
        System.arraycopy(catalogo, 0, dados, prefixo.length, catalogo.length);
        Sealed sealed = ChunkCrypto.seal(chave, dados);
        return new Wire.Manifesto(versao, new Wire.Cifra(sealed.id(), sealed.keyVersion(),
                sealed.salt(), sealed.nonce(), sealed.ciphertext()));
    }

    static Aberto abrir(byte[] chave, Wire.Manifesto manifesto) throws IOException, GeneralSecurityException {
        byte[] claro = ChunkCrypto.open(chave, sealed(manifesto.cifra()));
        byte[] prefixo = (FORMATO + manifesto.versao() + "\n").getBytes(StandardCharsets.UTF_8);
        if (claro.length < prefixo.length || !Arrays.equals(claro, 0, prefixo.length, prefixo, 0, prefixo.length)) {
            throw new GeneralSecurityException("Versão ou formato do manifesto não autenticado.");
        }
        return new Aberto(manifesto.versao(), Catalog.deManifesto(Arrays.copyOfRange(claro, prefixo.length, claro.length)));
    }

    static Sealed sealed(Wire.Cifra c) {
        return new Sealed(c.chunkId(), c.versaoChave(), c.salt(), c.nonce(), c.dados());
    }
}
