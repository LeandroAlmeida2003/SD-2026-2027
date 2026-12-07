package tpf;

import java.io.IOException;
import java.io.InterruptedIOException;
import java.nio.file.AccessDeniedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.AclEntry;
import java.nio.file.attribute.AclEntryPermission;
import java.nio.file.attribute.AclEntryType;
import java.nio.file.attribute.FileAttribute;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.List;

final class AtomicFiles {
    private AtomicFiles() {
    }

    static void gravar(Path destino, byte[] dados, FileAttribute<?>... permissoes) throws IOException {
        destino = destino.toAbsolutePath();
        Path temp = Files.createTempFile(destino.getParent(), ".tpf-", ".tmp", permissoes);
        try {
            Files.write(temp, dados, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.SYNC);
            publicar(temp, destino);
        } catch (IOException | RuntimeException exception) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException cleanup) {
                exception.addSuppressed(cleanup);
            }
            throw exception;
        }
    }

    private static void publicar(Path temp, Path destino) throws IOException {
        for (int tentativa = 0; ; tentativa++) {
            try {
                Files.move(temp, destino, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                return;
            } catch (AccessDeniedException exception) {
                // A partilha do ficheiro no Windows pode impedir brevemente a troca do nome.
                if (tentativa == 5) throw exception;
                try {
                    Thread.sleep(10L << tentativa);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    var erro = new InterruptedIOException("Publicação atómica interrompida.");
                    erro.initCause(interrupted);
                    throw erro;
                }
            }
        }
    }

    static FileAttribute<?> ownerOnlyPermissions(Path path) throws IOException {
        var fileStore = Files.getFileStore(path.toAbsolutePath().getParent());
        if (fileStore.supportsFileAttributeView("posix")) {
            return PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"));
        }
        if (!fileStore.supportsFileAttributeView("acl")) {
            throw new IOException("O sistema de ficheiros não permite restringir o acesso ao dono.");
        }
        var owner = path.getFileSystem().getUserPrincipalLookupService()
                .lookupPrincipalByName(System.getProperty("user.name"));
        AclEntry entry = AclEntry.newBuilder().setType(AclEntryType.ALLOW).setPrincipal(owner)
                .setPermissions(AclEntryPermission.values()).build();
        return new FileAttribute<List<AclEntry>>() {
            @Override
            public String name() { return "acl:acl"; }

            @Override
            public List<AclEntry> value() { return List.of(entry); }
        };
    }
}
