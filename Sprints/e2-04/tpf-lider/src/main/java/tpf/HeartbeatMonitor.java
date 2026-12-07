package tpf;

final class HeartbeatMonitor {
    enum Estado { VIVA, SUSPEITA, MORTA }

    private Estado estado = Estado.MORTA;
    private long ultimoHeartbeat;
    private boolean recebeuHeartbeat;

    Estado estado() { return estado; }
    long ultimoHeartbeat() { return ultimoHeartbeat; }
    boolean recebeuHeartbeat() { return recebeuHeartbeat; }

    void onHeartbeat(long agora) {
        recebeuHeartbeat = true;
        ultimoHeartbeat = agora;
        estado = Estado.VIVA;
    }

    void atualizar(long agora, long suspeitaMs, long mortaMs) {
        long silencio = agora - ultimoHeartbeat;
        if (!recebeuHeartbeat || silencio >= mortaMs) {
            estado = Estado.MORTA;
        } else if (silencio >= suspeitaMs) {
            estado = Estado.SUSPEITA;
        }
    }
}
