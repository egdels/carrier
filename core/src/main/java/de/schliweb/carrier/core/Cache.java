package de.schliweb.carrier.core;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.FileTime;
import java.security.GeneralSecurityException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Whole letters that were opened, encrypted; those not looked at for the longest time go first. */
final class Cache {
    private final Path directory;
    private final byte[] key;
    private final long most;

    Cache(Path directory, byte[] key, long most) throws IOException {
        this.directory = Files.createDirectories(directory);
        this.key = key.clone();
        this.most = most;
    }

    /** The name of the file tells nothing without the key. */
    private Path file(String name) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update("Carrier cache".getBytes(StandardCharsets.US_ASCII));
            byte[] hash = mac.doFinal(name.getBytes(StandardCharsets.UTF_8));
            return directory.resolve(HexFormat.of().formatHex(hash, 0, 16) + ".bin");
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Null if it is not there. */
    synchronized byte[] get(String name) {
        Path file = file(name);
        if (!Files.exists(file)) {
            return null;
        }
        try (Sealed sealed = new Sealed(file, key, "opened/" + file.getFileName(), false)) {
            byte[] letter = sealed.get(0);
            Files.setLastModifiedTime(file, FileTime.fromMillis(System.currentTimeMillis()));
            return letter;
        } catch (IOException e) {
            return null; // it comes from the server again
        }
    }

    synchronized void remove(String name) {
        try {
            Files.deleteIfExists(file(name));
        } catch (IOException e) {
            // it goes when the room is needed
        }
    }

    synchronized void put(String name, byte[] letter) throws IOException {
        Path fresh = Files.createTempFile(directory, "new", ".tmp");
        try {
            Path file = file(name);
            try (Sealed sealed = new Sealed(fresh, key, "opened/" + file.getFileName(), false)) {
                sealed.add(letter);
            }
            Files.move(fresh, file, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(fresh);
        }
        record Kept(Path path, long time, long size) {}
        List<Kept> all = new ArrayList<>();
        long sum = 0;
        try (DirectoryStream<Path> files = Files.newDirectoryStream(directory, "*.{bin,tmp}")) {
            for (Path path : files) {
                try {
                    all.add(new Kept(path, Files.getLastModifiedTime(path).toMillis(), Files.size(path)));
                    sum += all.get(all.size() - 1).size();
                } catch (NoSuchFileException e) {
                    // gone already
                }
            }
        }
        all.sort(Comparator.comparingLong(Kept::time));
        for (int i = 0; i < all.size() - 1 && sum > most; i++) {
            Files.deleteIfExists(all.get(i).path());
            sum -= all.get(i).size();
        }
    }
}
