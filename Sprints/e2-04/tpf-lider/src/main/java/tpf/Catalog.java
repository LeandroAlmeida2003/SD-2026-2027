package tpf;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

final class Catalog {
    record Resumo(long selados, long duraveis, long subreplicados, Map<String, Integer> porReplica) { }

    private final Path ficheiro;
    private volatile int r;
    private final int wMin;
    private long revisao;
    private final Map<String, EntradaCatalogo> entradas = new LinkedHashMap<>();
    // Inventário não é ACK. Após reiniciar, SELADO exige novas confirmações.
    private final Map<String, Set<String>> acks = new HashMap<>();

    Catalog(Path ficheiro, int r, int wMin) throws IOException {
        this.ficheiro = ficheiro;
        this.r = r;
        this.wMin = wMin;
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
        if (anterior == null) throw new IOException("Chunk desconhecido: " + id);
        Set<String> copias = new HashSet<>(anterior.replicas());
        copias.add(replica);
        var confirmacoes = new HashSet<>(acks.getOrDefault(id, Set.of()));
        confirmacoes.add(replica);
        var estado = anterior.estado() == EntradaCatalogo.Estado.DURAVEL
                || confirmacoes.size() >= Wire.ackMinimo(r, wMin)
                ? EntradaCatalogo.Estado.DURAVEL : EntradaCatalogo.Estado.SELADO;
        var atual = new EntradaCatalogo(id, anterior.lsnDe(), anterior.lsnAte(), anterior.tamanho(), copias, estado);
        atualizar(atual);
        acks.put(id, confirmacoes);
        return atual;
    }

    synchronized Set<String> confirmadas(String id) {
        var e = entradas.get(id);
        return e != null && e.estado() == EntradaCatalogo.Estado.DURAVEL
                ? e.replicas() : Set.copyOf(acks.getOrDefault(id, Set.of()));
    }

    synchronized EntradaCatalogo entrada(String id) { return entradas.get(id); }
    synchronized Set<String> copias(String id) {
        var entrada = entradas.get(id);
        return entrada == null ? Set.of() : entrada.replicas();
    }

    int r() { return r; }

    void configurarR(int novoR) {
        if (novoR < wMin) throw new IllegalArgumentException("R tem de ser pelo menos " + wMin + ".");
        r = novoR;
    }

    synchronized List<EntradaCatalogo> snapshot() { return List.copyOf(entradas.values()); }

    synchronized long revisao() { return revisao; }

    synchronized long ultimoLsn() {
        return entradas.values().stream().mapToLong(EntradaCatalogo::lsnAte).max().orElse(0);
    }

    synchronized List<EntradaCatalogo> chunksEntre(long de, long ate) {
        return entradas.values().stream().filter(e -> e.lsnDe() <= ate && e.lsnAte() >= de)
                .sorted(Comparator.comparingLong(EntradaCatalogo::lsnDe)).toList();
    }

    Set<String> copiasNaoMortas(String id, ReplicaRegistry registry) {
        var copias = copias(id);
        return registry.snapshot().stream()
                .filter(r -> (Falhas.ativa(4) ? r.estado() == HeartbeatMonitor.Estado.VIVA
                        : r.estado() != HeartbeatMonitor.Estado.MORTA) && copias.contains(r.id()))
                .map(ReplicaRegistry.Snapshot::id).collect(Collectors.toUnmodifiableSet());
    }

    synchronized void adicionarReplica(String id, String replica) throws IOException {
        // Um inventário prova presença no disco, não substitui os ACKs da escrita inicial.
        var anterior = entradas.get(id);
        if (anterior == null || anterior.replicas().contains(replica)) return;
        var copias = new HashSet<>(anterior.replicas());
        copias.add(replica);
        atualizar(comReplicas(anterior, copias));
    }

    synchronized boolean removerReplica(String id, String replica) throws IOException {
        var anterior = entradas.get(id);
        if (anterior == null || !anterior.replicas().contains(replica)) return false;
        var copias = new HashSet<>(anterior.replicas());
        copias.remove(replica);
        atualizar(comReplicas(anterior, copias));
        var confirmacoes = acks.get(id);
        if (confirmacoes != null) confirmacoes.remove(replica);
        return true;
    }

    private static EntradaCatalogo comReplicas(EntradaCatalogo anterior, Set<String> replicas) {
        return new EntradaCatalogo(anterior.chunkId(), anterior.lsnDe(), anterior.lsnAte(),
                anterior.tamanho(), replicas, anterior.estado());
    }

    synchronized void garantirPersistido() throws IOException {
        if (!Files.exists(ficheiro)) gravarAtomico(entradas);
    }

    record Imagem(long revisao, byte[] dados) { }

    synchronized Imagem imagem() { return new Imagem(revisao, paraManifesto()); }

    synchronized byte[] paraManifesto() { return serializar(entradas); }

    synchronized void restaurar(List<EntradaCatalogo> recuperadas) throws IOException {
        var novas = new LinkedHashMap<String, EntradaCatalogo>();
        for (var item : recuperadas) novas.put(item.chunkId(), item);
        gravarAtomico(novas);
        entradas.clear();
        acks.clear();
        entradas.putAll(novas);
        revisao++;
    }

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
        revisao++;
    }

    private void gravarAtomico(Map<String, EntradaCatalogo> versao) throws IOException {
        AtomicFiles.gravar(ficheiro, serializar(versao));
    }

    private static byte[] serializar(Map<String, EntradaCatalogo> versao) {
        StringBuilder linhas = new StringBuilder();
        for (EntradaCatalogo item : versao.values()) {
            String replicas = item.replicas().stream().sorted().collect(Collectors.joining(","));
            linhas.append(item.chunkId()).append(';').append(item.lsnDe()).append(';')
                    .append(item.lsnAte()).append(';').append(item.tamanho()).append(';')
                    .append(replicas).append(';').append(item.estado()).append('\n');
        }
        return linhas.toString().getBytes(StandardCharsets.UTF_8);
    }

    private void carregar() throws IOException {
        for (var entrada : deManifesto(Files.readAllBytes(ficheiro))) entradas.put(entrada.chunkId(), entrada);
    }

    static List<EntradaCatalogo> deManifesto(byte[] dados) throws IOException {
        Map<String, EntradaCatalogo> entradas = new LinkedHashMap<>();
        for (String linha : new String(dados, StandardCharsets.UTF_8).lines().toList()) {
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
                throw new IOException("Linha inválida no catálogo.", exception);
            }
        }
        var ordenadas = entradas.values().stream().sorted(Comparator.comparingLong(EntradaCatalogo::lsnDe)).toList();
        long anterior = 0;
        for (var entrada : ordenadas) {
            if (entrada.lsnDe() <= anterior) throw new IOException("Intervalos sobrepostos no catálogo.");
            anterior = entrada.lsnAte();
        }
        return ordenadas;
    }
}
