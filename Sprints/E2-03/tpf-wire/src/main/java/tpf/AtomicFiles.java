package tpf;

import java.io.IOException;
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
        Path temp = Files.createTempFile(destino.toAbsolutePath().getParent(), ".tpf-", ".tmp", permissoes);
        try {
            Files.write(temp, dados, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.SYNC);
            Files.move(temp, destino, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException | RuntimeException exception) {
            try {
                Files.deleteIfExists(temp);
            } catch (IOException cleanup) {
                exception.addSuppressed(cleanup);
            }
            throw exception;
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
