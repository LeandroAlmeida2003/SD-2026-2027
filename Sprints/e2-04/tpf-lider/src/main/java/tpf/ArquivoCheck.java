package tpf;

import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;
import java.util.regex.Pattern;

/** Analisa cópias de uma execução. Nenhum ficheiro de entrada é alterado. */
public final class ArquivoCheck {
    private static final Pattern SELADO = Pattern.compile("SELADO;chunkId=([a-f0-9]{64}),lsn=(\\d+)-(\\d+),bytes=\\d+");
    private record Evento(Instant instante, String detalhe) { }
    private record Replica(String id, Path pasta, Set<String> chunks, long usados, long quota) { }
    private record Falha(String replica, Instant instante) { }

    private ArquivoCheck() { }

    public static void main(String[] args) {
        try {
            if (args.length < 2) throw new IllegalArgumentException(
                    "Uso: ArquivoCheck <pastaLider> <pastaReplica>... [falhas.txt]");
            Path lider = Path.of(args[0]);
            Path ultimo = Path.of(args[args.length - 1]);
            Path falhas = Files.isRegularFile(ultimo) ? ultimo : null;
            var replicas = new ArrayList<Path>();
            for (int i = 1; i < args.length - (falhas == null ? 0 : 1); i++) replicas.add(Path.of(args[i]));
            imprimir(lider, replicas, falhas, Wire.R, System.out);
        } catch (IOException | IllegalArgumentException exception) {
            System.err.println("ArquivoCheck: " + exception.getMessage());
            System.exit(1);
        }
    }

    static void imprimir(Path lider, List<Path> pastas, Path ficheiroFalhas, int r, PrintStream out) throws IOException {
        if (pastas.isEmpty()) throw new IllegalArgumentException("Indica pelo menos uma réplica.");
        var replicas = new TreeMap<String, Replica>();
        for (Path pasta : pastas) {
            var replica = lerReplica(pasta);
            if (replicas.putIfAbsent(replica.id(), replica) != null) {
                throw new IllegalArgumentException("Réplica duplicada: " + replica.id());
            }
        }
        var eventos = eventos(lider.resolve("eventos-lider.txt"));
        var registos = registos(lider.resolve("registos.log"));
        durabilidade(lider, eventos, registos, out);
        replicacao(lider, replicas, r, out);
        ocupacao(replicas, out);
        var historia = java.util.stream.Stream.concat(
                eventos(lider.resolve("referencia/eventos-lider.txt")).stream(), eventos.stream())
                .distinct().sorted(java.util.Comparator.comparing(Evento::instante)).toList();
        reparacoes(ficheiroFalhas, historia, out);
        zeroKnowledge(registos, replicas, out);
        integridade(replicas, historia, out);
    }

    private static void durabilidade(Path lider, List<Evento> eventos, List<Registo> finalLog, PrintStream out)
            throws IOException {
        out.println("1. Durabilidade");
        Path referencia = lider.resolve("referencia/registos.log");
        Path logEventos = lider.resolve("referencia/eventos-lider.txt");
        var esperados = new TreeSet<Long>();
        if (Files.isRegularFile(referencia)) {
            registos(referencia).forEach(item -> esperados.add(item.lsn()));
        } else {
            for (var evento : eventos) {
                if (evento.detalhe().startsWith("REGISTO;lsn=")) esperados.add(Long.parseLong(evento.detalhe().substring(12)));
            }
            out.println("  Referência: eventos REGISTO disponíveis. Para comparar um disco perdido, junta referencia/registos.log.");
        }
        var antes = Files.isRegularFile(logEventos) ? eventos(logEventos) : eventos;
        var duraveis = new HashSet<String>();
        antes.forEach(e -> {
            if (e.detalhe().startsWith("DURAVEL ")) duraveis.add(e.detalhe().substring(8));
            if (e.detalhe().startsWith("DURAVEL;")) duraveis.add(e.detalhe().substring(8));
        });
        record Faixa(String id, long de, long ate) { }
        var faixas = new ArrayList<Faixa>();
        for (var evento : antes) {
            var selado = SELADO.matcher(evento.detalhe());
            if (selado.matches()) faixas.add(new Faixa(selado.group(1),
                    Long.parseLong(selado.group(2)), Long.parseLong(selado.group(3))));
        }
        finalLog.forEach(item -> esperados.remove(item.lsn()));
        var nunca = new ArrayList<Long>();
        var semAck = new ArrayList<Long>();
        var perdidos = new ArrayList<Long>();
        for (long lsn : esperados) {
            var selados = faixas.stream().filter(f -> f.de() <= lsn && lsn <= f.ate()).toList();
            if (selados.isEmpty()) nunca.add(lsn);
            else if (selados.stream().anyMatch(f -> duraveis.contains(f.id()))) perdidos.add(lsn);
            else semAck.add(lsn);
        }
        out.println("  Nunca selados (" + nunca.size() + "): " + nunca);
        out.println("  Selados sem DURAVEL (" + semAck.size() + "): " + semAck);
        out.println("  Registos duráveis perdidos (" + perdidos.size() + "): " + perdidos);
    }

    private static void replicacao(Path lider, Map<String, Replica> replicas, int r, PrintStream out) throws IOException {
        out.println("2. Replicação final");
        var entradas = Catalog.deManifesto(Files.readAllBytes(lider.resolve("catalogo.txt")));
        var real = new TreeMap<String, Set<String>>();
        for (var replica : replicas.values()) {
            for (String id : replica.chunks()) real.computeIfAbsent(id, k -> new TreeSet<>()).add(replica.id());
        }
        int menos = 0, iguais = 0, mais = 0;
        for (var item : entradas) {
            var emDisco = real.remove(item.chunkId());
            if (emDisco == null) emDisco = Set.of();
            out.println("  " + item.chunkId() + " disco=" + emDisco
                    + " catálogo=" + new TreeSet<>(item.replicas())
                    + (emDisco.equals(item.replicas()) ? "" : " DIVERGÊNCIA"));
            if (emDisco.size() < r) menos++;
            else if (emDisco.size() == r) iguais++;
            else mais++;
        }
        real.forEach((id, ids) -> out.println("  " + id + " disco=" + ids + " catálogo=[] DESCONHECIDO"));
        out.printf("  R=%d, menos=%d, exatamente=%d, mais=%d, desconhecidos=%d%n", r, menos, iguais, mais, real.size());
    }

    private static void ocupacao(Map<String, Replica> replicas, PrintStream out) {
        out.println("3. Ocupação");
        var percentagens = new ArrayList<Double>();
        for (var r : replicas.values()) {
            if (r.quota() <= 0) {
                out.printf("  %s: %d bytes; quota %s%n", r.id(), r.usados(), r.quota() == 0 ? "0" : "desconhecida");
                continue;
            }
            double pct = 100.0 * r.usados() / r.quota();
            percentagens.add(pct);
            out.printf(Locale.ROOT, "  %s: %d/%d bytes (%.4f%%)%s%n", r.id(), r.usados(), r.quota(), pct,
                    pct > 100.0 ? " EXCEDE_QUOTA" : "");
        }
        if (percentagens.isEmpty()) {
            out.println("  Desvio-padrão: indisponível sem quotas positivas.");
        } else {
            double media = percentagens.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
            double variancia = percentagens.stream().mapToDouble(p -> Math.pow(p - media, 2)).average().orElseThrow();
            out.printf(Locale.ROOT, "  Desvio-padrão: %.4f pontos percentuais%n", Math.sqrt(variancia));
        }
    }

    private static void reparacoes(Path ficheiro, List<Evento> eventos, PrintStream out) throws IOException {
        out.println("4. Reparações");
        if (ficheiro == null) {
            out.println("  Sem falhas.txt.");
            return;
        }
        var falhas = new ArrayList<Falha>();
        for (String linha : Files.readAllLines(ficheiro)) {
            if (linha.isBlank()) continue;
            var campos = linha.split(";", -1);
            if (campos.length != 2 || !Protocol.replicaId(campos[0])) throw new IOException("Linha inválida em falhas.txt.");
            falhas.add(new Falha(campos[0], Instant.parse(campos[1])));
        }
        falhas.sort(java.util.Comparator.comparing(Falha::instante));
        for (int i = 0; i < falhas.size(); i++) {
            var falha = falhas.get(i);
            Instant fim = i + 1 < falhas.size() ? falhas.get(i + 1).instante() : Instant.MAX;
            Instant morta = null, primeira = null, ultimo = null;
            var enviados = new HashMap<String, Instant>();
            var confirmados = new HashSet<String>();
            for (var e : eventos) {
                if (e.instante().isBefore(falha.instante()) || !e.instante().isBefore(fim)) continue;
                if (morta == null) {
                    if (e.detalhe().startsWith("ESTADO " + falha.replica() + " ") && e.detalhe().endsWith(" -> MORTA")) {
                        morta = e.instante();
                    }
                } else if (e.detalhe().startsWith("REPARACAO;")) {
                    var campos = e.detalhe().split(";", -1);
                    if (campos.length != 4) continue;
                    if (primeira == null) primeira = e.instante();
                    enviados.put(campos[1] + ";" + campos[3], e.instante());
                } else if (e.detalhe().startsWith("ACK ") || e.detalhe().startsWith("ACK;")) {
                    var campos = e.detalhe().split("[ ;]", -1);
                    if (campos.length != 3) continue;
                    var envio = enviados.get(campos[1] + ";" + campos[2]);
                    if (envio != null && !e.instante().isBefore(envio)) {
                        confirmados.add(campos[1]);
                        ultimo = e.instante();
                    }
                }
            }
            out.println("  " + falha.replica() + ": falha=" + falha.instante() + " MORTA=" + valor(morta)
                    + " primeira REPARACAO=" + valor(primeira) + " último ACK=" + valor(ultimo)
                    + " chunks reparados=" + confirmados.size());
            if (primeira != null && morta != null && ultimo != null) {
                out.println("    espera após MORTA=" + Duration.between(morta, primeira).toMillis()
                        + " ms; duração=" + Duration.between(primeira, ultimo).toMillis() + " ms");
            }
        }
    }

    private static String valor(Instant instante) { return instante == null ? "—" : instante.toString(); }

    private static void zeroKnowledge(List<Registo> registos, Map<String, Replica> replicas, PrintStream out)
            throws IOException {
        out.println("5. Zero-knowledge");
        var excertos = new HashSet<String>();
        for (var registo : registos) janelas(registo.texto(), s -> { excertos.add(s); return false; });
        int ocorrencias = 0;
        if (!excertos.isEmpty()) {
            for (var replica : replicas.values()) {
                try (var paths = Files.walk(replica.pasta())) {
                    for (Path file : paths.filter(p -> Files.isRegularFile(p, java.nio.file.LinkOption.NOFOLLOW_LINKS)).toList()) {
                        String nome = file.getFileName().toString();
                        if (nome.startsWith(".tpf-") && nome.endsWith(".tmp")) continue;
                        if (Files.size(file) == 0) continue;
                        String texto = new String(Files.readAllBytes(file), StandardCharsets.UTF_8);
                        if (janelas(texto, excertos::contains)) {
                            ocorrencias++;
                            out.println("  Possível texto em claro: " + replica.id() + "/" + replica.pasta().relativize(file));
                        }
                    }
                }
            }
        }
        out.println("  Ocorrências de texto em claro: " + ocorrencias);
    }

    private static boolean janelas(String texto, java.util.function.Predicate<String> aceitar) {
        if (texto.codePointCount(0, texto.length()) < 9) return false;
        int inicio = 0;
        int fim = texto.offsetByCodePoints(0, 9);
        while (true) {
            if (aceitar.test(texto.substring(inicio, fim))) return true;
            if (fim == texto.length()) return false;
            inicio += Character.charCount(texto.codePointAt(inicio));
            fim += Character.charCount(texto.codePointAt(fim));
        }
    }

    private static void integridade(Map<String, Replica> replicas, List<Evento> eventos, PrintStream out) {
        out.println("6. Integridade");
        var porReplica = new TreeMap<String, int[]>();
        for (String replica : replicas.keySet()) porReplica.put(replica, new int[2]);
        for (var evento : eventos) {
            var c = evento.detalhe().split(";", -1);
            if (c.length == 3 && ("INTEGRIDADE".equals(c[0]) || "POSSE_FALHOU".equals(c[0]))) {
                porReplica.computeIfAbsent(c[2], id -> new int[2])["INTEGRIDADE".equals(c[0]) ? 0 : 1]++;
            }
        }
        porReplica.forEach((id, n) -> out.println("  " + id + ": INTEGRIDADE=" + n[0] + " POSSE_FALHOU=" + n[1]));
    }

    private static Replica lerReplica(Path pasta) throws IOException {
        if (!pasta.getFileName().toString().startsWith("dados-")) {
            try (var entradas = Files.list(pasta)) {
                var filhas = entradas.filter(Files::isDirectory)
                        .filter(p -> p.getFileName().toString().startsWith("dados-")).toList();
                if (filhas.size() != 1) throw new IOException("Indica uma pasta dados-<id> em " + pasta);
                pasta = filhas.get(0);
            }
        }
        var chunks = new TreeSet<String>();
        long usados = 0;
        try (var ficheiros = Files.newDirectoryStream(pasta, "*.bin")) {
            for (Path ficheiro : ficheiros) {
                String nome = ficheiro.getFileName().toString();
                String id = nome.substring(0, nome.length() - 4);
                if (!Protocol.chunkId(id)) continue;
                usados += Files.size(ficheiro);
                if (Files.isRegularFile(pasta.resolve(id + ".hdr"))) chunks.add(id);
            }
        }
        var opcao = pasta.resolve("quota.bytes");
        long quota = Files.isRegularFile(opcao) ? Long.parseLong(Files.readString(opcao).strip()) : -1;
        return new Replica(pasta.getFileName().toString().substring(6), pasta, chunks, usados, quota);
    }

    private static List<Registo> registos(Path ficheiro) throws IOException {
        if (!Files.isRegularFile(ficheiro)) return List.of();
        try (var linhas = Files.lines(ficheiro)) {
            return linhas.filter(linha -> !linha.isBlank()).map(Registo::ler).toList();
        }
    }

    private static List<Evento> eventos(Path ficheiro) throws IOException {
        if (!Files.isRegularFile(ficheiro)) return List.of();
        try (var linhas = Files.lines(ficheiro)) {
            return linhas.filter(linha -> !linha.isBlank()).map(linha -> {
                int separador = linha.indexOf(';');
                return new Evento(Instant.parse(linha.substring(0, separador)), linha.substring(separador + 1));
            }).toList();
        }
    }
}
