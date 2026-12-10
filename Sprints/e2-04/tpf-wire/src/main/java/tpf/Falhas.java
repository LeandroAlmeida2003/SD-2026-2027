package tpf;

/** Injeções deliberadas: só são aceites com a autorização explícita de ensaio. */
final class Falhas {
    private Falhas() { }

    static boolean ativa(int numero) {
        int selecionada = Integer.getInteger("tpf.falha", 0);
        if (selecionada < 0 || selecionada > 6) throw new IllegalStateException("tpf.falha: usar 0 a 6");
        if (selecionada != 0 && !Boolean.getBoolean("tpf.ensaio")) {
            throw new IllegalStateException("Falhas exigem -Dtpf.ensaio=true; usar apenas dados sintéticos.");
        }
        return selecionada == numero;
    }
}
