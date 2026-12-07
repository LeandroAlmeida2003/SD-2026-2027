package tpf;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.HexFormat;
import java.util.regex.Pattern;

final class Protocol {
    static final String LIDER = "tpf-lider";
    static final String CONTROLO = "tpf-ctl";
    private static final Pattern REPLICA_ID = Pattern.compile("[A-Za-z0-9][A-Za-z0-9_-]{0,63}");
    private static final Pattern CHUNK_ID = Pattern.compile("[0-9a-f]{64}");

    private Protocol() {
    }

    static boolean replicaId(String id) { return REPLICA_ID.matcher(id).matches(); }
    static boolean chunkId(String id) { return CHUNK_ID.matcher(id).matches(); }
    static String topico(String id) { return "tpf-r-" + id; }
    static String pub(String mensagem) { return "PUB;" + LIDER + ";" + mensagem; }
    static String b64(byte[] bytes) { return Base64.getEncoder().encodeToString(bytes); }
    static byte[] unb64(String text) { return Base64.getDecoder().decode(text); }

    static String hashPosse(byte[] nonce, byte[] bytes) {
        byte[] entrada = java.util.Arrays.copyOf(nonce, nonce.length + bytes.length);
        System.arraycopy(bytes, 0, entrada, nonce.length, bytes.length);
        return sha256(entrada);
    }

    static byte[] shaBytes(byte[] bytes) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(bytes);
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException(exception);
        }
    }

    static String sha256(byte[] bytes) {
        return HexFormat.of().formatHex(shaBytes(bytes));
    }

    static PublicKey publicKey(String encoded) throws GeneralSecurityException {
        return KeyFactory.getInstance("Ed25519").generatePublic(new X509EncodedKeySpec(unb64(encoded)));
    }

    static byte[] assinar(PrivateKey chave, String id, String nonce) throws GeneralSecurityException {
        Signature signature = Signature.getInstance("Ed25519");
        signature.initSign(chave);
        signature.update(prova(id, nonce));
        return signature.sign();
    }

    static boolean verificar(PublicKey chave, String id, String nonce, byte[] assinatura)
            throws GeneralSecurityException {
        Signature signature = Signature.getInstance("Ed25519");
        signature.initVerify(chave);
        signature.update(prova(id, nonce));
        return signature.verify(assinatura);
    }

    private static byte[] prova(String id, String nonce) {
        return ("tpf-registo|" + id + "|" + nonce).getBytes(StandardCharsets.UTF_8);
    }
}
