package tpf;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Comparator;
import java.util.Collection;
import java.util.List;
import java.util.Set;

final class Placement {
    record Candidato(String id, long livre) { }
    private record Pontuacao(String id, double valor) { }

    private final long margem;
    private final double alfa;

    Placement(long margem, double alfa) {
        this.margem = margem;
        this.alfa = alfa;
    }

    List<String> choose(String chunkId, long tamanho, int count,
                        Collection<Candidato> vivas, Set<String> exclude) {
        return vivas.stream()
                .filter(c -> !exclude.contains(c.id()) && c.livre() >= tamanho
                        && c.livre() - tamanho >= margem)
                .map(c -> new Pontuacao(c.id(), score(chunkId, c)))
                .sorted(Comparator.comparingDouble(Pontuacao::valor).reversed().thenComparing(Pontuacao::id))
                .limit(count)
                .map(Pontuacao::id)
                .toList();
    }

    private double score(String chunkId, Candidato candidata) {
        byte[] hash = Protocol.shaBytes((chunkId + "|" + candidata.id()).getBytes(StandardCharsets.UTF_8));
        long v = ByteBuffer.wrap(hash).getLong() >>> 11;
        double u = Math.min(Math.nextDown(1.0), (v + 0.5) * 0x1.0p-53);
        // Ordenar pelo log da pontuação evita o overflow de livre elevado a alfa.
        double termoHash = Math.log(-Math.log(u));
        double logLivre = Math.log(candidata.livre());
        return alfa > 1 ? logLivre - termoHash / alfa : alfa * logLivre - termoHash;
    }
}
