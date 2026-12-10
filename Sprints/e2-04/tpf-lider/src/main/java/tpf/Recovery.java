package tpf;

import java.io.IOException;
import java.nio.BufferUnderflowException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.BiPredicate;

final class Recovery {
    record Intervalo(long de, long ate) {
        @Override public String toString() { return de == ate ? Long.toString(de) : de + "–" + ate; }
    }

    record Resultado(List<Registo> registos, List<Intervalo> faltam, Set<String> replicas, List<String> falhas) { }
    record ChunkObtido(String replica, Sealed sealed, List<Registo> registos) { }

    private final Path pasta;
    private final byte[] chave;
    private final Catalog catalog;
    private final ReplicaRegistry registry;
    private final ReplicaRequests pedidos;
    private final Manifestos manifestos;
    private final DesafiosPosse desafios;
    private final BiPredicate<String, String> publicar;
    private final LeaderEvents eventos;

    Recovery(Path pasta, byte[] chave, Catalog catalog, ReplicaRegistry registry, ReplicaRequests pedidos,
             Manifestos manifestos, DesafiosPosse desafios, BiPredicate<String, String> publicar,
             LeaderEvents eventos) {
        this.pasta = pasta;
        this.chave = chave.clone();
        this.catalog = catalog;
        this.registry = registry;
        this.pedidos = pedidos;
        this.manifestos = manifestos;
        this.desafios = desafios;
        this.publicar = publicar;
        this.eventos = eventos;
    }

    List<Registo> recuperar(long de, long ate) throws IOException, InterruptedException {
        return recuperarDetalhado(de, ate).registos();
    }

    Resultado recuperarDetalhado(long de, long ate) throws IOException, InterruptedException {
        if (de < 1 || ate < de) throw new IllegalArgumentException("Intervalo LSN inválido.");
        var registos = new TreeMap<Long, Registo>();
        var usadas = new LinkedHashSet<String>();
        var falhas = new ArrayList<String>();
        for (var entrada : catalog.chunksEntre(de, ate)) {
            var obtido = pedirChunk(entrada, false, falhas);
            if (obtido == null) continue;
            usadas.add(obtido.replica());
            for (var registo : obtido.registos()) {
                if (registo.lsn() >= de && registo.lsn() <= ate) registos.put(registo.lsn(), registo);
            }
        }
        var faltam = intervalos(de, ate, registos.keySet());
        if (!faltam.isEmpty()) eventos.registar("ERRO;LSN_EM_FALTA;" + faltam);
        return new Resultado(List.copyOf(registos.values()), faltam, Set.copyOf(usadas), List.copyOf(falhas));
    }

    private static List<Intervalo> intervalos(long de, long ate, Iterable<Long> recuperados) {
        var faltam = new ArrayList<Intervalo>();
        long proximo = de;
        for (long lsn : recuperados) {
            if (lsn > proximo) faltam.add(new Intervalo(proximo, lsn - 1));
            if (lsn == ate) return List.copyOf(faltam);
            proximo = lsn + 1;
        }
        if (proximo <= ate) faltam.add(new Intervalo(proximo, ate));
        return List.copyOf(faltam);
    }

    ChunkObtido pedirChunk(EntradaCatalogo entrada, boolean arranque, List<String> falhas)
            throws IOException, InterruptedException {
        return pedirChunk(entrada, arranque, false, falhas);
    }

    ChunkObtido pedirChunk(EntradaCatalogo entrada, boolean arranque, boolean apenasVivas, List<String> falhas)
            throws IOException, InterruptedException {
        var candidatas = registry.snapshot().stream()
                .filter(r -> entrada.replicas().contains(r.id())
                        && (apenasVivas ? r.estado() == HeartbeatMonitor.Estado.VIVA
                            : arranque || r.estado() != HeartbeatMonitor.Estado.MORTA))
                .sorted(Comparator.comparingLong(ReplicaRegistry.Snapshot::rtt)
                        .thenComparing(ReplicaRegistry.Snapshot::id)).toList();
        for (var candidata : candidatas) {
            String id = candidata.id();
            var data = pedidos.fetch(id, entrada.chunkId());
            if (data == null) continue;
            try {
                var sealed = Manifestos.sealed(data.cifra());
                if (!entrada.chunkId().equals(sealed.id()) || entrada.tamanho() != data.cifra().dados().length) {
                    throw new GeneralSecurityException("O chunk devolvido não corresponde ao catálogo.");
                }
                List<Registo> registos = Chunk.ler(ChunkCrypto.open(chave, sealed));
                verificarIntervalo(entrada, registos);
                return new ChunkObtido(id, sealed, registos);
            } catch (GeneralSecurityException | IllegalArgumentException | BufferUnderflowException
                     | IndexOutOfBoundsException exception) {
                String falha = "INTEGRIDADE;" + entrada.chunkId() + ";" + id;
                eventos.registar(falha);
                falhas.add(falha);
                if (!arranque) invalidarCopia(entrada.chunkId(), id);
            }
        }
        return null;
    }

    private static void verificarIntervalo(EntradaCatalogo entrada, List<Registo> registos)
            throws GeneralSecurityException {
        if (registos.size() != entrada.lsnAte() - entrada.lsnDe() + 1) {
            throw new GeneralSecurityException("Número de registos inesperado.");
        }
        for (int i = 0; i < registos.size(); i++) {
            if (registos.get(i).lsn() != entrada.lsnDe() + i) {
                throw new GeneralSecurityException("Intervalo LSN inesperado.");
            }
        }
    }

    void invalidarCopia(String chunkId, String replica) throws IOException {
        // Envia DELETE antes de disponibilizar o destino a um STORE da próxima ronda.
        synchronized (catalog) {
            publicar.test(Protocol.topico(replica), new Wire.Delete(chunkId).encode());
            catalog.removerReplica(chunkId, replica);
        }
    }

    void recuperarTudo() throws IOException, InterruptedException {
        List<ReplicaRequests.ManifestoRecebido> respostas = pedidos.manifestos(Wire.ESPERA_MANIFESTO_MS,
                () -> registry.snapshot().size());
        Manifestos.Aberto escolhido = null;
        var ordenadas = Falhas.ativa(5) ? respostas : respostas.stream()
                .sorted(Comparator.comparingLong((ReplicaRequests.ManifestoRecebido r) -> r.manifesto().versao()).reversed())
                .toList();
        for (var resposta : ordenadas) {
            try {
                var verificado = Manifestos.abrir(chave, resposta.manifesto());
                if (escolhido == null) {
                    escolhido = verificado;
                } else {
                    eventos.registar("MANIFESTO_IGNORADO;" + verificado.versao() + ";" + resposta.replica());
                }
            } catch (GeneralSecurityException | IOException exception) {
                eventos.registar("INTEGRIDADE;" + resposta.manifesto().cifra().chunkId() + ";" + resposta.replica());
            }
        }
        if (escolhido == null) {
            eventos.registar("ERRO;SEM_MANIFESTO_VALIDO");
            throw new IOException("Nenhum manifesto válido disponível para recuperação total.");
        }
        var inventarios = pedidos.inventarios(Wire.ESPERA_MANIFESTO_MS, () -> registry.snapshot().size());
        var entradas = new ArrayList<EntradaCatalogo>();
        var log = new StringBuilder();
        long primeiroLsn = 0;
        long ultimoLsn = 0;
        long nRegistos = 0;
        var falhas = new ArrayList<String>();
        for (var entrada : escolhido.catalogo()) {
            if (entrada.estado() != EntradaCatalogo.Estado.DURAVEL) continue;
            for (var inventario : inventarios) {
                if (entrada.replicas().contains(inventario.replica())
                        && !inventario.chunks().contains(entrada.chunkId())) {
                    eventos.registar("INVENTARIO_FALTA;" + entrada.chunkId() + ";" + inventario.replica());
                }
            }
            var reconciliada = comInventarios(entrada, inventarios);
            int antes = falhas.size();
            var obtido = pedirChunk(reconciliada, true, falhas);
            if (obtido == null) {
                eventos.registar("ERRO;RECUPERACAO_INCOMPLETA;" + entrada.lsnDe() + ";" + entrada.lsnAte());
                throw new IOException("O chunk durável " + entrada.chunkId() + " não está recuperável.");
            }
            var copias = new HashSet<>(reconciliada.replicas());
            for (String falha : falhas.subList(antes, falhas.size())) {
                copias.remove(falha.substring(falha.lastIndexOf(';') + 1));
            }
            entradas.add(comReplicas(reconciliada, copias));
            for (var registo : obtido.registos()) {
                if (primeiroLsn == 0) primeiroLsn = registo.lsn();
                ultimoLsn = registo.lsn();
                nRegistos++;
                log.append(registo.linha()).append('\n');
            }
            desafios.acrescentar(entrada.chunkId(), obtido.sealed().ciphertext());
        }
        // O catálogo é o marcador de conclusão. Sem ele, o próximo arranque tenta de novo.
        AtomicFiles.gravar(pasta.resolve("registos.log"), log.toString().getBytes(StandardCharsets.UTF_8));
        manifestos.recuperarVersao(escolhido.versao());
        catalog.restaurar(entradas);
        for (var inventario : inventarios) {
            for (String id : inventario.chunks()) {
                var entrada = catalog.entrada(id);
                if (entrada == null || !entrada.replicas().contains(inventario.replica())) {
                    publicar.test(Protocol.topico(inventario.replica()), new Wire.Delete(id).encode());
                }
            }
        }
        eventos.registar("RECUPERADO;" + primeiroLsn + ";" + ultimoLsn + ";" + nRegistos);
    }

    private static EntradaCatalogo comInventarios(EntradaCatalogo entrada, List<Wire.Inventario> inventarios) {
        var copias = new HashSet<>(entrada.replicas());
        for (var inventario : inventarios) {
            if (inventario.chunks().contains(entrada.chunkId())) {
                copias.add(inventario.replica());
            } else {
                copias.remove(inventario.replica());
            }
        }
        return comReplicas(entrada, copias);
    }

    private static EntradaCatalogo comReplicas(EntradaCatalogo entrada, Set<String> copias) {
        return new EntradaCatalogo(entrada.chunkId(), entrada.lsnDe(), entrada.lsnAte(), entrada.tamanho(),
                copias, entrada.estado());
    }
}
