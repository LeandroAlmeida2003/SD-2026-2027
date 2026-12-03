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

    ReplicaStorage(Path pasta, long quota) throws IOException, GeneralSecurityException {
        this.pasta = Files.createDirectories(pasta);
        this.quota = quota;
        lock = FileChannel.open(pasta.resolve(".replica.lock"), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
        try {
            if (lock.tryLock() == null) {
                throw new IOException("Já existe uma réplica a usar " + pasta);
            }
            chaves = carregarChaves();
            try (var bins = Files.newDirectoryStream(pasta, "*.bin")) {
                for (Path bin : bins) {
                    usados = Math.addExact(usados, Files.size(bin));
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
        if (temBin && Files.isRegularFile(hdr)) {
            return Protocol.sha256(Files.readAllBytes(bin)).equals(id) && Arrays.equals(Files.readAllBytes(hdr), header)
                    ? Resultado.EXISTENTE : Resultado.HASH_INVALIDO;
        }
        long bytesAdicionais = cipher.length - (temBin ? Files.size(bin) : 0L);
        if (quota - usados < bytesAdicionais) {
            return Resultado.QUOTA;
        }
        AtomicFiles.gravar(hdr, header);
        AtomicFiles.gravar(bin, cipher);
        usados += bytesAdicionais;
        return Resultado.GRAVADO;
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
