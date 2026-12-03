package tpf;

import java.util.Set;

record EntradaCatalogo(String chunkId, long lsnDe, long lsnAte, long tamanho, Set<String> replicas, Estado estado) {
    enum Estado { SELADO, DURAVEL }

    EntradaCatalogo {
        replicas = Set.copyOf(replicas);
    }
}
