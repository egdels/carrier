package de.schliweb.carrier.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * One small file, encrypted like the letters and bound to its name, so that none can be put in the place of
 * another. For what an app keeps beside them, the settings of the accounts for example.
 */
public final class Slip {
    private Slip() {}

    /** In place of what was there, as a whole or not at all. */
    public static void write(Path file, byte[] key, byte[] content) throws IOException {
        Path fresh = Files.createTempFile(file.toAbsolutePath().getParent(), "new", ".tmp");
        try {
            try (Sealed sealed = new Sealed(fresh, key, "slip/" + file.getFileName(), false)) {
                sealed.add(content);
                sealed.sync();
            }
            Files.move(fresh, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(fresh);
        }
    }

    /** Fails if it is not there, was changed, or was written with another key or under another name. */
    public static byte[] read(Path file, byte[] key) throws IOException {
        if (!Files.isRegularFile(file)) {
            throw new java.nio.file.NoSuchFileException(file.toString());
        }
        try (Sealed sealed = new Sealed(file, key, "slip/" + file.getFileName(), false)) {
            return sealed.get(0);
        } catch (RuntimeException e) {
            throw new IOException(e);
        }
    }
}
