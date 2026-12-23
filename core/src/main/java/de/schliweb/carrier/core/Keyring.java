package de.schliweb.carrier.core;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;

/**
 * Where the OpenPGP keys are kept: one's own, with their private part, and those of others. Encrypted like
 * everything kept here; what the keys are is not known here.
 */
public final class Keyring {
    private static final String NAME = "keys";

    private final Path file;
    private final byte[] master;

    public Keyring(Path file, byte[] master) {
        this.file = file;
        this.master = master.clone();
    }

    /** One's own keys as they were handed in; empty if there are none. To be overwritten after use. */
    public synchronized byte[] own() throws IOException {
        return read(0);
    }

    /** The keys of others, one after the other; empty if there are none. */
    public synchronized byte[] others() throws IOException {
        return read(1);
    }

    private byte[] read(int which) throws IOException {
        if (!Files.exists(file)) {
            return new byte[0];
        }
        try (Sealed sealed = new Sealed(file, master, NAME, false)) {
            return sealed.count() > which ? sealed.get(which) : new byte[0];
        } catch (RuntimeException e) {
            throw new IOException(e);
        }
    }

    /** Both anew, in one step: either the old ones stay or the new ones are there. */
    public synchronized void keep(byte[] own, byte[] others) throws IOException {
        Path fresh = Files.createTempFile(file.toAbsolutePath().getParent(), "new", ".tmp");
        try {
            try (Sealed sealed = new Sealed(fresh, master, NAME, false)) {
                sealed.add(own);
                sealed.add(others);
                sealed.sync();
            }
            Files.move(fresh, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            Files.deleteIfExists(fresh);
        }
    }
}
