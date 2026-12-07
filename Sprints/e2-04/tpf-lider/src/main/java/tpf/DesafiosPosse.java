package tpf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.function.Predicate;

final class DesafiosPosse {
    record Item(String chunk, int inicio, int comprimento, byte[] nonce, String esperado) {
        String linha() {
            return chunk + ";" + inicio + ";" + comprimento + ";" + Protocol.b64(nonce) + ";" + esperado;
        }
    }

    private final Path ficheiro;
    private final SecureRandom random = new SecureRandom();
    private List<Item> disponiveis;

    DesafiosPosse(Path ficheiro) throws IOException {
        this.ficheiro = ficheiro;
        disponiveis = new ArrayList<>();
        if (Files.exists(ficheiro)) {
            for (String linha : Files.readAllLines(ficheiro)) {
                try {
                    var c = linha.split(";", -1);
                    var pedido = Wire.PossePedido.decode("POSSE?;local;" + c[0] + ";" + c[1] + ";" + c[2] + ";" + c[3]);
                    if (c.length != 5 || !Protocol.chunkId(c[4])) throw new IllegalArgumentException();
                    disponiveis.add(new Item(pedido.chunkId(), pedido.inicio(), pedido.comprimento(), pedido.nonce(), c[4]));
                } catch (IllegalArgumentException | IndexOutOfBoundsException exception) {
                    throw new IOException("Desafio persistido inválido.", exception);
                }
            }
        }
    }

    synchronized void acrescentar(String id, byte[] dados) throws IOException {
        var proximos = new ArrayList<>(disponiveis);
        proximos.removeIf(item -> item.chunk().equals(id));
        int comprimento = Math.min(dados.length, Wire.DESAFIO_BYTES);
        for (int i = 0; i < Wire.DESAFIOS_POR_CHUNK; i++) {
            int inicio = random.nextInt(dados.length - comprimento + 1);
            byte[] nonce = new byte[32];
            random.nextBytes(nonce);
            byte[] trecho = Arrays.copyOfRange(dados, inicio, inicio + comprimento);
            proximos.add(new Item(id, inicio, comprimento, nonce, Protocol.hashPosse(nonce, trecho)));
        }
        gravar(proximos);
    }

    synchronized Item retirar(Predicate<String> elegivel) throws IOException {
        var candidatos = disponiveis.stream().filter(item -> elegivel.test(item.chunk())).toList();
        if (candidatos.isEmpty()) return null;
        var item = candidatos.get(random.nextInt(candidatos.size()));
        var proximos = new ArrayList<>(disponiveis);
        proximos.remove(item);
        // Persiste o consumo antes de publicar, mesmo se a ligação falhar a seguir.
        gravar(proximos);
        return item;
    }

    private void gravar(List<Item> proximos) throws IOException {
        var texto = new StringBuilder();
        proximos.forEach(item -> texto.append(item.linha()).append('\n'));
        AtomicFiles.gravar(ficheiro, texto.toString().getBytes(StandardCharsets.UTF_8));
        disponiveis = proximos;
    }
}
