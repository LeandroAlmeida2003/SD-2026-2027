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

    private Wire() {
    }

    /** Recusa parâmetros iguais a zero, negativos ou inválidos antes de arrancar. */
    static void validate() {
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
    private static void requirePositive(String property, int value) {
        if (value <= 0) {
            throw new IllegalStateException(property + " tem de ser um inteiro positivo.");
        }
    }
}
