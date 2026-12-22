package de.schliweb.carrier.desktop;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.Locale;
import java.util.Properties;
import java.util.stream.Stream;

/** The app's own files, each written whole or not at all, and those the user saves. */
final class Files {
    private static final String OS = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);

    private Files() {}

    /** {@code -Dcarrier.data}, else the place each system has for it. Only the user may look into it. */
    static Path folder() throws IOException {
        String own = System.getProperty("carrier.data", "");
        String home = System.getProperty("user.home");
        Path folder;
        if (!own.isBlank()) {
            folder = Path.of(own);
        } else if (OS.contains("mac")) {
            folder = Path.of(home, "Library", "Application Support", "Carrier");
        } else if (OS.contains("win")) {
            String local = System.getenv("LOCALAPPDATA");
            folder = Path.of(local != null ? local : home, "Schliweb", "Carrier");
        } else {
            String data = System.getenv("XDG_DATA_HOME");
            folder = data != null && data.startsWith("/") ? Path.of(data, "carrier")
                    : Path.of(home, ".local", "share", "carrier");
        }
        java.nio.file.Files.createDirectories(folder);
        try {
            java.nio.file.Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwx------"));
        } catch (UnsupportedOperationException e) {
            // Windows: the folder belongs to the user anyway
        }
        return folder;
    }

    static Properties read(Path file) throws IOException {
        Properties all = new Properties();
        try {
            all.load(new ByteArrayInputStream(java.nio.file.Files.readAllBytes(file)));
        } catch (NoSuchFileException e) {
            // nothing yet
        } catch (IllegalArgumentException e) {
            throw new IOException(e);
        }
        return all;
    }

    static void write(Path file, Properties all) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        all.store(out, null);
        write(file, out.toByteArray());
    }

    static void write(Path file, byte[] bytes) throws IOException {
        // Under a name nobody can know before: a file or a link put there under a known one would be written through.
        Path fresh = java.nio.file.Files.createTempFile(file.toAbsolutePath().getParent(), "new", ".tmp");
        try {
            try (FileChannel channel = FileChannel.open(fresh, StandardOpenOption.TRUNCATE_EXISTING, StandardOpenOption.WRITE,
                    java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
                ByteBuffer buffer = ByteBuffer.wrap(bytes);
                while (buffer.hasRemaining()) {
                    channel.write(buffer);
                }
                channel.force(true);
            }
            java.nio.file.Files.move(fresh, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
        } finally {
            java.nio.file.Files.deleteIfExists(fresh);
        }
    }

    static void deleteAll(Path folder) throws IOException {
        if (!java.nio.file.Files.exists(folder)) {
            return;
        }
        try (Stream<Path> all = java.nio.file.Files.walk(folder)) {
            for (Path one : all.sorted(java.util.Comparator.reverseOrder()).toList()) {
                java.nio.file.Files.deleteIfExists(one);
            }
        }
    }

    /**
     * Saves what was attached to a letter, and marks it as coming from elsewhere, as a browser does: macOS
     * and Windows then ask before a program in it starts.
     */
    static void saveFromLetter(Path file, byte[] bytes) throws IOException {
        write(file, bytes);
        try {
            if (OS.contains("win")) {
                java.nio.file.Files.write(Path.of(file.toAbsolutePath() + ":Zone.Identifier"),
                        "[ZoneTransfer]\r\nZoneId=3\r\n".getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            } else if (OS.contains("mac")) {
                String mark = String.format("0081;%08x;Carrier;", System.currentTimeMillis() / 1000);
                Process marking = new ProcessBuilder("/usr/bin/xattr", "-w", "com.apple.quarantine", mark,
                        file.toAbsolutePath().toString()).redirectErrorStream(true)
                        .redirectOutput(ProcessBuilder.Redirect.DISCARD).start();
                if (marking.waitFor() != 0) {
                    throw new IOException("xattr: " + marking.exitValue());
                }
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException e) {
            System.getLogger("Files").log(System.Logger.Level.WARNING, "cannot mark a saved file", e);
        }
    }
}
