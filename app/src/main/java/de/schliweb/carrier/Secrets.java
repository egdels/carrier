package de.schliweb.carrier;

import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;
import java.io.IOException;
import java.io.StringReader;
import java.io.StringWriter;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.NoSuchFileException;
import java.nio.file.Path;
import java.security.GeneralSecurityException;
import java.security.KeyStore;
import java.security.ProviderException;
import java.util.Arrays;
import java.util.Properties;
import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/**
 * The key of the letters kept here and the passwords, in one file that only a key in Android's Keystore
 * opens. That key never leaves the device's security hardware; it is asked once when the app starts and
 * whenever something is put here, not for every file: that would be slow, and the letters' files need
 * their key as bytes.
 *
 * <p>The key is not bound to the screen being unlocked or to a fingerprint: letters are to be fetched while
 * the device lies locked.
 */
final class Secrets {
    /**
     * What is kept cannot be read, and will not be later either: the key in the Keystore is gone or another
     * one, or the file is damaged. Nothing is thrown away because of that; see {@link #startAnew}.
     */
    static final class Lost extends IOException {
        private static final long serialVersionUID = 1L;

        Lost(String what, Throwable cause) {
            super(what, cause);
        }
    }

    private static final String KEYSTORE = "AndroidKeyStore";
    private static final String CIPHER = "AES/GCM/NoPadding";
    private static final int NONCE = 12;
    private static final int LARGEST = 1 << 20;

    private final Path file;
    private final String alias;
    private final Properties all = new Properties();

    /**
     * Fails if the Keystore does not answer, which may pass, or with {@link Lost}. Only if there is neither a
     * file nor a key it begins with nothing.
     *
     * @param alias the name of the key in the Keystore
     */
    Secrets(Path file, String alias) throws IOException {
        this.file = file;
        this.alias = alias;
        byte[] sealed;
        try {
            sealed = Files.readAllBytes(file);
        } catch (NoSuchFileException e) {
            return; // nothing yet; the key is made with the first thing to keep
        }
        if (sealed.length < NONCE || sealed.length > LARGEST) {
            throw new Lost("damaged", null);
        }
        try {
            SecretKey key = key(false);
            if (key == null) {
                throw new Lost("the key is gone", null);
            }
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(128, sealed, 0, NONCE));
            byte[] clear = cipher.doFinal(sealed, NONCE, sealed.length - NONCE);
            all.load(new StringReader(new String(clear, StandardCharsets.UTF_8)));
            Arrays.fill(clear, (byte) 0);
        } catch (AEADBadTagException e) {
            throw new Lost("another key, or damaged", e);
        } catch (GeneralSecurityException | ProviderException | IllegalArgumentException e) {
            throw new IOException("the Keystore does not answer", e); // may be better the next time
        }
    }

    private SecretKey key(boolean make) throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance(KEYSTORE);
        store.load(null);
        if (store.getKey(alias, null) instanceof SecretKey key) {
            return key;
        }
        if (!make) {
            return null;
        }
        KeyGenerator maker = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE);
        maker.init(new KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(256)
                .build());
        return maker.generateKey();
    }

    synchronized String get(String name) {
        return all.getProperty(name);
    }

    synchronized void put(String name, String value) throws IOException {
        String before = all.getProperty(name);
        all.setProperty(name, value);
        try {
            write();
        } catch (IOException | RuntimeException e) {
            restore(name, before); // what is said to be kept is what is on the disk
            throw e;
        }
    }

    synchronized void remove(String name) throws IOException {
        String before = all.getProperty(name);
        if (before == null) {
            return;
        }
        all.remove(name);
        try {
            write();
        } catch (IOException | RuntimeException e) {
            restore(name, before);
            throw e;
        }
    }

    private void restore(String name, String before) {
        if (before == null) {
            all.remove(name);
        } else {
            all.setProperty(name, before);
        }
    }

    private void write() throws IOException {
        try {
            StringWriter text = new StringWriter();
            all.store(text, null);
            Cipher cipher = Cipher.getInstance(CIPHER);
            cipher.init(Cipher.ENCRYPT_MODE, key(true)); // the Keystore chooses the nonce, a new one each time
            byte[] nonce = cipher.getIV();
            if (nonce.length != NONCE) {
                throw new IOException("nonce of " + nonce.length);
            }
            byte[] sealed = cipher.doFinal(text.toString().getBytes(StandardCharsets.UTF_8));
            byte[] both = Arrays.copyOf(nonce, NONCE + sealed.length);
            System.arraycopy(sealed, 0, both, NONCE, sealed.length);
            Stored.write(file, both);
        } catch (GeneralSecurityException | ProviderException e) {
            throw new IOException("the Keystore does not answer", e);
        }
    }

    /**
     * Throws away what is kept and its key, after {@link Lost}: only when the user has said so. The letters
     * kept on this device cannot be read after that and are fetched again.
     */
    static void startAnew(Path file, String alias) throws IOException {
        try {
            KeyStore store = KeyStore.getInstance(KEYSTORE);
            store.load(null);
            store.deleteEntry(alias);
        } catch (GeneralSecurityException | ProviderException e) {
            throw new IOException("the Keystore does not answer", e);
        }
        Files.deleteIfExists(file);
    }
}
