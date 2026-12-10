package tpf;

/** E2-02: regras de tamanho e tempo usadas na selagem dos chunks. */
final class Wire {
    private static final String CHUNK_MAX_PROPERTY = "tpf.chunk.max.bytes";
    private static final String PAD_PROPERTY = "tpf.pad.bytes";
    private static final String SELAGEM_PROPERTY = "tpf.selagem.ms";

    // Limite que desencadeia a selagem; o registo que o ultrapassa ainda fica no chunk.
    static final int CHUNK_MAX_BYTES = readInt(CHUNK_MAX_PROPERTY, 65536);
    // Completa a serialização com zeros até um múltiplo deste número de bytes.
    static final int PAD_BYTES = readInt(PAD_PROPERTY, 4096);
    // Prazo em milissegundos desde o primeiro registo do chunk: 5000 ms = 5 segundos.
    static final int SELAGEM_MS = readInt(SELAGEM_PROPERTY, 5000);
    static final int PORTO = readInt("tpf.porto", 8765);
    static final int PERIODO_HB_MS = readInt("tpf.periodo.hb.ms", 2000);
    static final int SUSPEITA_MS = readInt("tpf.suspeita.ms", 6000);
    static final int MORTA_MS = readInt("tpf.morta.ms", 10000);
    static final int TOKEN_VALIDADE_MS = readInt("tpf.token.validade.ms", 600000);
    static final int R = readInt("tpf.r", 3);
    static final int W_MIN = readInt("tpf.w.min", 2);
    static final int ACK_TIMEOUT_MS = readInt("tpf.ack.timeout.ms", 4000);
    static final int MAX_RONDAS = readInt("tpf.max.rondas", 3);
    static final int MARGEM_BYTES = System.getProperty("tpf.margem.bytes") == null
            ? 65536 : Integer.getInteger("tpf.margem.bytes", -1);
    static final double ALFA = readAlfa();
    static final int BACKOFF_MIN_MS = readInt("tpf.backoff.min.ms", 1000);
    static final int BACKOFF_MAX_MS = readInt("tpf.backoff.max.ms", 30000);

    static final int RECONCILIACAO_MS = readInt("tpf.reconciliacao", 5000);
    static final int MANIFESTO_MS = readInt("tpf.manifesto", 15000);
    static final int ESPERA_MANIFESTO_MS = readInt("tpf.esperaManifesto", 10000);
    static final int REPARACOES_POR_RONDA = readInt("tpf.reparacoes", 20);
    static final int DESAFIOS_POR_CHUNK = 8;
    static final int DESAFIO_BYTES = 1024;
    static final String INVENTARIO_LIGACAO = "ligacao";

    private Wire() {
    }

    /** Recusa parâmetros iguais a zero, negativos ou inválidos antes de arrancar. */
    static void validate() {
        Falhas.ativa(0);
        requirePositive(CHUNK_MAX_PROPERTY, CHUNK_MAX_BYTES);
        requirePositive(PAD_PROPERTY, PAD_BYTES);
        requirePositive(SELAGEM_PROPERTY, SELAGEM_MS);
        requirePositive("tpf.porto", PORTO);
        requirePositive("tpf.periodo.hb.ms", PERIODO_HB_MS);
        requirePositive("tpf.token.validade.ms", TOKEN_VALIDADE_MS);
        requirePositive("tpf.r", R);
        requirePositive("tpf.w.min", W_MIN);
        requirePositive("tpf.ack.timeout.ms", ACK_TIMEOUT_MS);
        requirePositive("tpf.max.rondas", MAX_RONDAS);
        requirePositive("tpf.reconciliacao", RECONCILIACAO_MS);
        requirePositive("tpf.manifesto", MANIFESTO_MS);
        requirePositive("tpf.esperaManifesto", ESPERA_MANIFESTO_MS);
        requirePositive("tpf.reparacoes", REPARACOES_POR_RONDA);
        requirePositive("tpf.backoff.min.ms", BACKOFF_MIN_MS);
        if (PORTO > 65535 || SUSPEITA_MS <= PERIODO_HB_MS || MORTA_MS <= SUSPEITA_MS
                || W_MIN > R || MARGEM_BYTES < 0 || !Double.isFinite(ALFA) || ALFA < 0
                || BACKOFF_MAX_MS < BACKOFF_MIN_MS) {
            throw new IllegalStateException("Parâmetros de replicação inválidos.");
        }
    }

    static int ackMinimo(int r, int wMin) {
        return Math.max(wMin, r / 2 + 1);
    }

    private static double readAlfa() {
        try {
            return Double.parseDouble(System.getProperty("tpf.alfa", "1.0"));
        } catch (NumberFormatException exception) {
            return Double.NaN;
        }
    }

    /** Lê uma opção -D; sem opção usa o valor predefinido, e texto inválido produz zero. */
    private static int readInt(String property, int defaultValue) {
        String value = System.getProperty(property);
        if (value == null) {
            return defaultValue;
        }

        try {
            return Integer.parseInt(value);
        } catch (NumberFormatException exception) {
            return 0;
        }
    }

    /** O zero devolvido por readInt também é recusado aqui. */

    record Cifra(String chunkId, int versaoChave, byte[] salt, byte[] nonce, byte[] dados) {
        String campos() {
            return chunkId + ";" + versaoChave + ";" + Protocol.b64(salt) + ";" + Protocol.b64(nonce)
                    + ";" + Protocol.b64(dados);
        }

        static Cifra ler(String[] campos, int offset) {
            return new Cifra(chunk(campos[offset]), Integer.parseInt(campos[offset + 1]),
                    Protocol.unb64(campos[offset + 2]), Protocol.unb64(campos[offset + 3]),
                    Protocol.unb64(campos[offset + 4]));
        }
    }

    record Fetch(String pedido, String chunkId) {
        String encode() { return "FETCH;" + pedido + ";" + chunkId; }
        static Fetch decode(String texto) {
            var c = campos(texto, "FETCH", 3);
            return new Fetch(Wire.pedido(c[1]), chunk(c[2]));
        }
    }

    record Data(String replica, String pedido, Cifra cifra) {
        String encode() { return "DATA;" + replica + ";" + pedido + ";" + cifra.campos(); }
        static Data decode(String texto) {
            var c = campos(texto, "DATA", 8);
            return new Data(Wire.replica(c[1]), Wire.pedido(c[2]), Cifra.ler(c, 3));
        }
    }

    record Delete(String chunkId) {
        String encode() { return "DELETE;" + chunkId; }
        static Delete decode(String texto) {
            return new Delete(chunk(campos(texto, "DELETE", 2)[1]));
        }
    }

    record Manifesto(long versao, Cifra cifra) {
        String encode() { return "MANIFESTO;" + versao + ";" + cifra.campos(); }
        static Manifesto decode(String texto) {
            var c = campos(texto, "MANIFESTO", 7);
            long versao = Long.parseLong(c[1]);
            if (versao < 1) throw new IllegalArgumentException("Versão de manifesto inválida");
            return new Manifesto(versao, Cifra.ler(c, 2));
        }
    }

    record ManifestoPedido(String pedido) {
        String encode() { return "MANIFESTO?;" + pedido; }
        static ManifestoPedido decode(String texto) {
            return new ManifestoPedido(Wire.pedido(campos(texto, "MANIFESTO?", 2)[1]));
        }
    }

    record InventarioPedido(String pedido) {
        String encode() { return "INVENTARIO?;" + pedido; }
        static InventarioPedido decode(String texto) {
            return new InventarioPedido(Wire.pedido(campos(texto, "INVENTARIO?", 2)[1]));
        }
    }

    record Inventario(String replica, String pedido, java.util.List<String> chunks) {
        String encode() {
            return "INVENTARIO;" + replica + ";" + pedido + ";" + chunks.size() + ";" + String.join(",", chunks);
        }

        static Inventario decode(String texto) {
            var c = campos(texto, "INVENTARIO", 5);
            var chunks = c[4].isEmpty() ? java.util.List.<String>of() : java.util.List.of(c[4].split(",", -1));
            if (Integer.parseInt(c[3]) != chunks.size() || !chunks.stream().allMatch(Protocol::chunkId)
                    || new java.util.HashSet<>(chunks).size() != chunks.size()) {
                throw new IllegalArgumentException("INVENTARIO inválido");
            }
            return new Inventario(Wire.replica(c[1]), Wire.pedido(c[2]), chunks);
        }
    }

    record PossePedido(String pedido, String chunkId, int inicio, int comprimento, byte[] nonce) {
        String encode() {
            return "POSSE?;" + pedido + ";" + chunkId + ";" + inicio + ";" + comprimento + ";" + Protocol.b64(nonce);
        }

        static PossePedido decode(String texto) {
            var c = campos(texto, "POSSE?", 6);
            int inicio = Integer.parseInt(c[3]);
            int comprimento = Integer.parseInt(c[4]);
            byte[] nonce = Protocol.unb64(c[5]);
            if (inicio < 0 || comprimento < 1 || comprimento > DESAFIO_BYTES || nonce.length != 32) {
                throw new IllegalArgumentException("Intervalo ou nonce inválido");
            }
            return new PossePedido(Wire.pedido(c[1]), chunk(c[2]), inicio, comprimento, nonce);
        }
    }

    record Posse(String replica, String pedido, String hash) {
        String encode() { return "POSSE;" + replica + ";" + pedido + ";" + hash; }
        static Posse decode(String texto) {
            var c = campos(texto, "POSSE", 4);
            return new Posse(Wire.replica(c[1]), Wire.pedido(c[2]), chunk(c[3]));
        }
    }

    private static String[] campos(String texto, String tipo, int n) {
        var c = texto.split(";", -1);
        if (c.length != n || !tipo.equals(c[0])) throw new IllegalArgumentException(tipo + " inválido");
        return c;
    }

    private static String pedido(String valor) {
        if (!Protocol.replicaId(valor)) throw new IllegalArgumentException("Pedido inválido");
        return valor;
    }

    private static String replica(String valor) {
        if (!Protocol.replicaId(valor)) throw new IllegalArgumentException("Réplica inválida");
        return valor;
    }

    private static String chunk(String valor) {
        if (!Protocol.chunkId(valor)) throw new IllegalArgumentException("ID de chunk inválido");
        return valor;
    }

    private static void requirePositive(String property, int value) {
        if (value <= 0) {
            throw new IllegalStateException(property + " tem de ser um inteiro positivo.");
        }
    }
}
