package tpf;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

final class ReplicaStorage implements AutoCloseable {
    enum Resultado { GRAVADO, EXISTENTE, QUOTA, HASH_INVALIDO }

    private final Path pasta;
    private final FileChannel lock;
    private final KeyPair chaves;
    private final long quota;
    private long usados;
    private Wire.Manifesto manifesto;

    ReplicaStorage(Path pasta, long quota) throws IOException, GeneralSecurityException {
        this.pasta = Files.createDirectories(pasta);
        this.quota = quota;
        lock = FileChannel.open(pasta.resolve(".replica.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            if (lock.tryLock() == null) {
                throw new IOException("Já existe uma réplica a usar " + pasta);
            }
            chaves = carregarChaves();
            AtomicFiles.gravar(pasta.resolve("quota.bytes"), (quota + "\n").getBytes(StandardCharsets.UTF_8));
            Path manifestoPath = pasta.resolve("manifesto.bin");
            if (Files.isRegularFile(manifestoPath)) {
                try {
                    manifesto = Wire.Manifesto.decode(Files.readString(manifestoPath));
                } catch (IllegalArgumentException exception) {
                    // Um manifesto local inválido não impede o acesso aos chunks.
                }
            }
            try (var bins = Files.newDirectoryStream(pasta, "*.bin")) {
                for (Path bin : bins) {
                    String nome = bin.getFileName().toString();
                    if (Protocol.chunkId(nome.substring(0, nome.length() - 4))) {
                        usados = Math.addExact(usados, Files.size(bin));
                    }
                }
            }
        } catch (IOException | GeneralSecurityException | RuntimeException exception) {
            lock.close();
            throw exception;
        }
    }

    KeyPair chaves() { return chaves; }
    synchronized long usados() { return usados; }

    synchronized List<String> inventario() throws IOException {
        List<String> ids = new ArrayList<>();
        try (var bins = Files.newDirectoryStream(pasta, "*.bin")) {
            for (Path bin : bins) {
                String nome = bin.getFileName().toString();
                String id = nome.substring(0, nome.length() - 4);
                if (Protocol.chunkId(id) && Files.isRegularFile(pasta.resolve(id + ".hdr"))) {
                    ids.add(id);
                }
            }
        }
        Collections.sort(ids);
        return ids;
    }

    synchronized Resultado guardar(String id, byte[] header, byte[] cipher) throws IOException {
        if (!Protocol.chunkId(id) || !Protocol.sha256(cipher).equals(id)) {
            return Resultado.HASH_INVALIDO;
        }
        validarHeader(header);
        Path bin = pasta.resolve(id + ".bin");
        Path hdr = pasta.resolve(id + ".hdr");
        boolean temBin = Files.isRegularFile(bin);
        if (temBin && Files.isRegularFile(hdr) && Arrays.equals(Files.readAllBytes(bin), cipher)
                && Arrays.equals(Files.readAllBytes(hdr), header)) {
            return Resultado.EXISTENTE;
        }
        long bytesAdicionais = cipher.length - (temBin ? Files.size(bin) : 0L);
        // Controlo adicional separado: o ensaio 1 compara reserva desativada com e sem esta defesa.
        boolean semDefesaLocal = Falhas.ativa(1) && Boolean.getBoolean("tpf.falha1.semDefesaLocal");
        if (!semDefesaLocal && quota - usados < bytesAdicionais) {
            return Resultado.QUOTA;
        }
        AtomicFiles.gravar(hdr, header);
        AtomicFiles.gravar(bin, cipher);
        usados += bytesAdicionais;
        return Resultado.GRAVADO;
    }

    synchronized Wire.Cifra ler(String id) throws IOException {
        var bin = pasta.resolve(id + ".bin");
        var hdr = pasta.resolve(id + ".hdr");
        if (!Files.isRegularFile(bin) || !Files.isRegularFile(hdr)) return null;
        byte[] bytes = Files.readAllBytes(bin);
        try {
            var campos = (id + ";" + Files.readString(hdr).strip() + ";" + Protocol.b64(bytes)).split(";", -1);
            if (campos.length == 5) return Wire.Cifra.ler(campos, 0);
        } catch (IllegalArgumentException exception) {
            // O cabeçalho continua a ser validado apenas pelo líder.
        }
        return new Wire.Cifra(id, 0, new byte[0], new byte[0], bytes);
    }

    synchronized boolean remover(String id) throws IOException {
        var bin = pasta.resolve(id + ".bin");
        long tamanho = Files.exists(bin) ? Files.size(bin) : 0;
        boolean apagouBin = Files.deleteIfExists(bin);
        if (apagouBin) usados = Math.max(0, usados - tamanho);
        boolean apagouHeader = Files.deleteIfExists(pasta.resolve(id + ".hdr"));
        return apagouBin || apagouHeader;
    }

    synchronized Wire.Manifesto manifesto() { return manifesto; }

    synchronized long versaoManifesto() { return manifesto == null ? 0 : manifesto.versao(); }

    synchronized void guardarManifesto(Wire.Manifesto recebido) throws IOException {
        if (recebido.versao() <= versaoManifesto()) return;
        AtomicFiles.gravar(pasta.resolve("manifesto.bin"), recebido.encode().getBytes(StandardCharsets.UTF_8));
        manifesto = recebido;
    }

    synchronized String posse(Wire.PossePedido desafio) throws IOException {
        var bin = pasta.resolve(desafio.chunkId() + ".bin");
        if (!Files.isRegularFile(bin)) return null;
        try (var canal = FileChannel.open(bin, StandardOpenOption.READ)) {
            var bytes = java.nio.ByteBuffer.allocate(desafio.comprimento());
            canal.position(desafio.inicio());
            while (bytes.hasRemaining()) {
                if (canal.read(bytes) < 0) return null;
            }
            return Protocol.hashPosse(desafio.nonce(), bytes.array());
        }
    }

    private static void validarHeader(byte[] header) {
        String[] campos = new String(header, StandardCharsets.UTF_8).split(";", -1);
        if (campos.length != 3 || !campos[0].equals("1") || Protocol.unb64(campos[1]).length != 32
                || Protocol.unb64(campos[2]).length != 12) {
            throw new IllegalArgumentException("Cabeçalho inválido");
        }
    }

    private KeyPair carregarChaves() throws IOException, GeneralSecurityException {
        Path privada = pasta.resolve("ed25519.pk8");
        Path publica = pasta.resolve("ed25519.x509");
        if (Files.exists(privada)) {
            var factory = KeyFactory.getInstance("Ed25519");
            return new KeyPair(factory.generatePublic(new X509EncodedKeySpec(Files.readAllBytes(publica))),
                    factory.generatePrivate(new PKCS8EncodedKeySpec(Files.readAllBytes(privada))));
        }
        KeyPair par = KeyPairGenerator.getInstance("Ed25519").generateKeyPair();
        AtomicFiles.gravar(publica, par.getPublic().getEncoded(), AtomicFiles.ownerOnlyPermissions(publica));
        AtomicFiles.gravar(privada, par.getPrivate().getEncoded(), AtomicFiles.ownerOnlyPermissions(privada));
        return par;
    }

    @Override public void close() throws IOException { lock.close(); }
}
