package tpf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

final class Catalog {
    record Resumo(long selados, long duraveis, long subreplicados, Map<String, Integer> porReplica) { }

    private final Path ficheiro;
    private final int r;
    private final int ackMinimo;
    private final Map<String, EntradaCatalogo> entradas = new LinkedHashMap<>();

    Catalog(Path ficheiro, int r, int wMin) throws IOException {
        this.ficheiro = ficheiro;
        this.r = r;
        ackMinimo = Wire.ackMinimo(r, wMin);
        if (Files.exists(ficheiro)) {
            carregar();
        }
    }

    synchronized void adicionar(String id, long de, long ate, long tamanho) throws IOException {
        EntradaCatalogo existente = entradas.get(id);
        if (existente != null) {
            if (existente.lsnDe() != de || existente.lsnAte() != ate || existente.tamanho() != tamanho) {
                throw new IOException("Metadados divergentes no catálogo para " + id);
            }
            return;
        }
        atualizar(new EntradaCatalogo(id, de, ate, tamanho, Set.of(), EntradaCatalogo.Estado.SELADO));
    }

    synchronized EntradaCatalogo confirmar(String id, String replica) throws IOException {
        EntradaCatalogo anterior = entradas.get(id);
        Set<String> copias = new HashSet<>(anterior.replicas());
        if (!copias.add(replica)) {
            return anterior;
        }
        var estado = copias.size() >= ackMinimo ? EntradaCatalogo.Estado.DURAVEL : EntradaCatalogo.Estado.SELADO;
        var atual = new EntradaCatalogo(id, anterior.lsnDe(), anterior.lsnAte(), anterior.tamanho(), copias, estado);
        atualizar(atual);
        return atual;
    }

    synchronized EntradaCatalogo entrada(String id) { return entradas.get(id); }
    synchronized Set<String> copias(String id) { return entradas.get(id).replicas(); }

    synchronized Resumo resumo() {
        long duraveis = 0;
        long subreplicados = 0;
        Map<String, Integer> porReplica = new HashMap<>();
        for (EntradaCatalogo entrada : entradas.values()) {
            if (entrada.estado() == EntradaCatalogo.Estado.DURAVEL) duraveis++;
            if (entrada.replicas().size() < r) subreplicados++;
            entrada.replicas().forEach(id -> porReplica.merge(id, 1, Integer::sum));
        }
        return new Resumo(entradas.size() - duraveis, duraveis, subreplicados, Map.copyOf(porReplica));
    }

    private void atualizar(EntradaCatalogo entrada) throws IOException {
        Map<String, EntradaCatalogo> proximo = new LinkedHashMap<>(entradas);
        proximo.put(entrada.chunkId(), entrada);
        gravarAtomico(proximo);
        entradas.put(entrada.chunkId(), entrada);
    }

    private void gravarAtomico(Map<String, EntradaCatalogo> versao) throws IOException {
        StringBuilder linhas = new StringBuilder();
        for (EntradaCatalogo item : versao.values()) {
            String replicas = item.replicas().stream().sorted().collect(Collectors.joining(","));
            linhas.append(item.chunkId()).append(';').append(item.lsnDe()).append(';')
                    .append(item.lsnAte()).append(';').append(item.tamanho()).append(';')
                    .append(replicas).append(';').append(item.estado()).append('\n');
        }
        AtomicFiles.gravar(ficheiro, linhas.toString().getBytes(StandardCharsets.UTF_8));
    }

    private void carregar() throws IOException {
        for (String linha : Files.readAllLines(ficheiro, StandardCharsets.UTF_8)) {
            try {
                String[] c = linha.split(";", -1);
                if (c.length != 6 || !Protocol.chunkId(c[0])) {
                    throw new IllegalArgumentException("Campos inválidos");
                }
                Set<String> replicas = c[4].isEmpty() ? Set.of() : Set.of(c[4].split(",", -1));
                long de = Long.parseLong(c[1]);
                long ate = Long.parseLong(c[2]);
                long tamanho = Long.parseLong(c[3]);
                if (de < 1 || ate < de || tamanho < 1 || !replicas.stream().allMatch(Protocol::replicaId)) {
                    throw new IllegalArgumentException("Metadados inválidos");
                }
                var item = new EntradaCatalogo(c[0], de, ate, tamanho, replicas, EntradaCatalogo.Estado.valueOf(c[5]));
                if (entradas.putIfAbsent(c[0], item) != null) {
                    throw new IllegalArgumentException("Chunk repetido");
                }
            } catch (IllegalArgumentException exception) {
                throw new IOException("Linha inválida em catalogo.txt.", exception);
            }
        }
    }
}
