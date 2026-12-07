package tpf;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;

final class LeaderEvents {
    private final Path ficheiro;

    LeaderEvents(Path pasta) {
        ficheiro = pasta.resolve("eventos-lider.txt");
    }

    Path ficheiro() { return ficheiro; }

    synchronized void append(Instant instante, String detalhe) throws IOException {
        Files.writeString(ficheiro, instante + ";" + detalhe + "\n",
                StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.SYNC);
    }

    void registar(String detalhe) {
        try {
            append(Instant.now(), detalhe);
        } catch (IOException exception) {
            System.err.println("Falhou a escrita em eventos-lider.txt: " + exception.getMessage());
        }
    }
}
