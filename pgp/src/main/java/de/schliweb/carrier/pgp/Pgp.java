package de.schliweb.carrier.pgp;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Date;
import java.util.HexFormat;
import java.util.List;
import org.bouncycastle.bcpg.KeyIdentifier;
import org.bouncycastle.openpgp.PGPEncryptedData;
import org.bouncycastle.openpgp.PGPEncryptedDataList;
import org.bouncycastle.openpgp.PGPException;
import org.bouncycastle.openpgp.PGPMarker;
import org.bouncycastle.openpgp.PGPPublicKeyEncryptedData;
import org.bouncycastle.openpgp.PGPSignature;
import org.bouncycastle.openpgp.PGPSignatureList;
import org.bouncycastle.openpgp.PGPUtil;
import org.bouncycastle.openpgp.api.OpenPGPApi;
import org.bouncycastle.openpgp.api.OpenPGPCertificate;
import org.bouncycastle.openpgp.api.OpenPGPKey;
import org.bouncycastle.openpgp.api.OpenPGPMessageInputStream;
import org.bouncycastle.openpgp.api.OpenPGPMessageProcessor;
import org.bouncycastle.openpgp.api.OpenPGPSignature.OpenPGPDocumentSignature;
import org.bouncycastle.openpgp.api.bc.BcOpenPGPApi;
import org.bouncycastle.openpgp.bc.BcPGPObjectFactory;

/**
 * OpenPGP for letters: what was encrypted to one's own key is opened, and what was signed is checked. The work
 * itself is Bouncy Castle's; here is only what Carrier asks of it and what it refuses.
 *
 * <p>Everything given may come from a stranger: a message, a signature, also a key. Nothing here keeps a key
 * or a password longer than one call.
 */
public final class Pgp {
    /** No letter is larger; what unpacks to more is refused, so that a small message cannot fill the memory. */
    public static final int LARGEST = 64 << 20;

    private Pgp() {}

    /** Why something was not done. */
    public enum Reason {
        /** Not OpenPGP, cut off, or changed on the way. */
        DAMAGED,
        /** Encrypted, but to none of the keys given. */
        NOT_FOR_THESE_KEYS,
        /** The key is protected and no password was given. */
        PASSWORD_NEEDED,
        WRONG_PASSWORD,
        /** Encrypted in the old way that does not notice changes: what it shows could have been arranged by an attacker. */
        NOT_PROTECTED_AGAINST_CHANGES,
        TOO_LARGE,
        /** A key that was to sign or to be encrypted to is not there, or cannot do that (any more). */
        NO_USABLE_KEY
    }

    public static final class Refused extends Exception {
        private static final long serialVersionUID = 1L;
        private final Reason reason;

        Refused(Reason reason, Throwable cause) {
            super(reason.name(), cause);
            this.reason = reason;
        }

        public Reason reason() {
            return reason;
        }
    }

    /**
     * A key as it can be shown.
     *
     * @param fingerprint in capital hex digits
     * @param users as the key names them, e.g. "Erika <erika@example.org>"; only those the key itself still vouches for
     * @param isSecret the private part is there too
     * @param isLocked the private part needs a password
     * @param canDecrypt it has a part for encryption that is valid now: letters can be encrypted to it
     * @param canSign it has a part for signing that is valid now
     * @param expires null if never
     */
    public record Key(String fingerprint, List<String> users, boolean isSecret, boolean isLocked, boolean canDecrypt,
            boolean canSign, Instant expires) {}

    /** What a signature is worth. */
    public enum Proof {
        /** Nothing was signed. */
        NONE,
        /** Signed by one of the keys given, and unchanged since. */
        GOOD,
        /** Signed with one of the keys given, but it does not fit: changed, or the key was not valid then. */
        BAD,
        /** Signed by a key that was not given: nothing can be said. */
        UNKNOWN
    }

    /**
     * @param fingerprint of the key that signed, as far as known; else empty
     * @param users of that key; empty unless {@link Proof#GOOD} or {@link Proof#BAD}
     * @param when as the signature says; null if unknown
     */
    public record Signer(Proof proof, String fingerprint, List<String> users, Instant when) {
        static final Signer NOBODY = new Signer(Proof.NONE, "", List.of(), null);
    }

    /**
     * @param content what was inside, to be overwritten after use
     * @param isEncrypted false if the message was only packed or signed
     */
    public record Opened(byte[] content, boolean isEncrypted, Signer signer) {}

    private static OpenPGPApi api() {
        return new BcOpenPGPApi();
    }

    /** The keys in a file, armored or not, private or public ones. */
    public static List<Key> keys(byte[] data) throws Refused {
        List<Key> result = new ArrayList<>();
        for (OpenPGPCertificate one : read(data)) {
            boolean isLocked = false;
            if (one instanceof OpenPGPKey key) {
                isLocked = key.getSecretKeys().values().stream().anyMatch(OpenPGPKey.OpenPGPSecretKey::isLocked);
            }
            Date expires = one.getExpirationTime();
            result.add(new Key(hex(one.getFingerprint()), users(one), one.isSecretKey(), isLocked,
                    !one.getEncryptionKeys().isEmpty(), !one.getSigningKeys().isEmpty(), expires == null ? null : expires.toInstant()));
        }
        if (result.isEmpty()) {
            throw new Refused(Reason.DAMAGED, null);
        }
        return result;
    }

    /** Whether the password opens every private key in the file that needs one. */
    public static boolean opens(byte[] secretKeys, char[] password) throws Refused {
        for (OpenPGPCertificate one : read(secretKeys)) {
            if (one instanceof OpenPGPKey key) {
                for (OpenPGPKey.OpenPGPSecretKey secret : key.getSecretKeys().values()) {
                    if (secret.isLocked() && (password == null || !secret.isPassphraseCorrect(password))) {
                        return false;
                    }
                }
            }
        }
        return true;
    }

    /**
     * The public keys of {@code kept} and {@code added} together, each once, in the form with letters. A key
     * that is in both is joined: what either says about it counts, so that an older copy does not take back
     * that a key was revoked. Private parts are left out.
     */
    public static byte[] together(byte[] kept, byte[] added) throws Refused {
        List<OpenPGPCertificate> all = new ArrayList<>(added == null || added.length == 0 ? List.of() : read(added));
        List<String> known = new ArrayList<>(all.stream().map(one -> hex(one.getFingerprint())).toList());
        for (OpenPGPCertificate one : kept == null || kept.length == 0 ? List.<OpenPGPCertificate>of() : read(kept)) {
            int at = known.indexOf(hex(one.getFingerprint()));
            if (at < 0) {
                all.add(one);
                continue;
            }
            try {
                all.set(at, new OpenPGPCertificate(org.bouncycastle.openpgp.PGPPublicKeyRing.join(
                        publicOf(one).getPGPPublicKeyRing(), publicOf(all.get(at)).getPGPPublicKeyRing())));
            } catch (org.bouncycastle.openpgp.PGPException | RuntimeException e) {
                throw new Refused(Reason.DAMAGED, e);
            }
        }
        return armored(all);
    }

    private static OpenPGPCertificate publicOf(OpenPGPCertificate one) {
        return one instanceof OpenPGPKey key ? key.toCertificate() : one;
    }

    /** {@code kept} without the key of that fingerprint. */
    public static byte[] without(byte[] kept, String fingerprint) throws Refused {
        List<OpenPGPCertificate> all = new ArrayList<>(kept == null || kept.length == 0 ? List.of() : read(kept));
        all.removeIf(one -> hex(one.getFingerprint()).equals(fingerprint));
        return armored(all);
    }

    /**
     * The public keys of {@code certificates} with only those of their names that {@code isKept} takes. A key can
     * name anybody: whoever vouches for it vouches for one name. A key none of whose names is taken is left out.
     */
    public static byte[] withUsers(byte[] certificates, java.util.function.Predicate<String> isKept) throws Refused {
        List<OpenPGPCertificate> all = new ArrayList<>();
        try {
            for (OpenPGPCertificate one : read(certificates)) {
                List<String> valid = users(one);
                org.bouncycastle.openpgp.PGPPublicKeyRing ring = one.getPGPPublicKeyRing();
                org.bouncycastle.openpgp.PGPPublicKey first = ring.getPublicKey();
                boolean isNamed = false;
                for (java.util.Iterator<byte[]> names = ring.getPublicKey().getRawUserIDs(); names.hasNext();) {
                    byte[] raw = names.next();
                    String user = org.bouncycastle.util.Strings.fromUTF8ByteArray(raw);
                    if (valid.contains(user) && isKept.test(user)) {
                        isNamed = true;
                    } else {
                        first = java.util.Objects.requireNonNull(org.bouncycastle.openpgp.PGPPublicKey.removeCertification(first, raw));
                    }
                }
                if (isNamed) {
                    all.add(new OpenPGPCertificate(org.bouncycastle.openpgp.PGPPublicKeyRing.insertPublicKey(ring, first)));
                }
            }
        } catch (RuntimeException e) {
            throw new Refused(Reason.DAMAGED, e);
        }
        return all.isEmpty() ? new byte[0] : armored(all);
    }

    private static byte[] armored(List<OpenPGPCertificate> all) throws Refused {
        StringBuilder text = new StringBuilder();
        try {
            for (OpenPGPCertificate one : all) {
                text.append((one instanceof OpenPGPKey key ? key.toCertificate() : one).toAsciiArmoredString()).append('\n');
            }
        } catch (IOException | RuntimeException e) {
            throw new Refused(Reason.DAMAGED, e);
        }
        return text.toString().getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    }

    // ---- Signing and encrypting

    /**
     * @param armored the signature beside what was signed, in the form with letters
     * @param micalg what a letter has to say about it, e.g. "pgp-sha512" (RFC 3156)
     */
    public record Signature(byte[] armored, String micalg) {}

    private static OpenPGPKey signer(byte[] secretKey, char[] password) throws Refused {
        if (!opens(secretKey, password)) {
            throw new Refused(password == null ? Reason.PASSWORD_NEEDED : Reason.WRONG_PASSWORD, null);
        }
        for (OpenPGPCertificate one : read(secretKey)) {
            if (one instanceof OpenPGPKey key && !key.getSigningKeys().isEmpty()) {
                return key;
            }
        }
        throw new Refused(Reason.NO_USABLE_KEY, null);
    }

    /**
     * Signs with one's own key, beside the data: these stay as they are.
     *
     * @param secretKey as {@link #keys} takes it
     * @param password may be null
     */
    public static Signature sign(byte[] data, byte[] secretKey, char[] password) throws Refused {
        OpenPGPKey key = signer(secretKey, password);
        try {
            var generator = api().createDetachedSignature();
            if (password != null) {
                generator.addKeyPassphrase(password);
            }
            List<OpenPGPDocumentSignature> made = generator.addSigningKey(key).sign(new ByteArrayInputStream(data));
            if (made.size() != 1) {
                throw new Refused(Reason.NO_USABLE_KEY, null);
            }
            String hash = switch (made.get(0).getSignature().getHashAlgorithm()) {
                case org.bouncycastle.bcpg.HashAlgorithmTags.SHA256 -> "pgp-sha256";
                case org.bouncycastle.bcpg.HashAlgorithmTags.SHA384 -> "pgp-sha384";
                case org.bouncycastle.bcpg.HashAlgorithmTags.SHA512 -> "pgp-sha512";
                case org.bouncycastle.bcpg.HashAlgorithmTags.SHA224 -> "pgp-sha224";
                case org.bouncycastle.bcpg.HashAlgorithmTags.SHA3_256 -> "pgp-sha3-256";
                case org.bouncycastle.bcpg.HashAlgorithmTags.SHA3_512 -> "pgp-sha3-512";
                default -> throw new Refused(Reason.NO_USABLE_KEY, null);
            };
            return new Signature(made.get(0).toAsciiArmoredString().getBytes(java.nio.charset.StandardCharsets.US_ASCII), hash);
        } catch (IOException | org.bouncycastle.openpgp.PGPException | RuntimeException e) {
            throw new Refused(Reason.NO_USABLE_KEY, e);
        }
    }

    /**
     * Encrypts to keys, and signs inside if a key for that is given. Only the kinds of encryption that notice
     * changes are made.
     *
     * @param certificates keys as {@link #keys} takes them; private parts among them are not used
     * @param fingerprints those of them to encrypt to, as {@link Key#fingerprint} gives them; each has to be there
     * @param secretKey to sign with, or null
     * @param password for it; may be null
     * @return the message in the form with letters
     */
    public static byte[] encrypt(byte[] data, byte[] certificates, List<String> fingerprints, byte[] secretKey, char[] password)
            throws Refused {
        List<OpenPGPCertificate> all = read(certificates);
        if (fingerprints.isEmpty()) {
            throw new Refused(Reason.NO_USABLE_KEY, null);
        }
        try {
            var generator = api().signAndOrEncryptMessage().setArmored(true);
            for (String wanted : new java.util.LinkedHashSet<>(fingerprints)) {
                OpenPGPCertificate found = all.stream().filter(one -> hex(one.getFingerprint()).equals(wanted)).findFirst()
                        .orElseThrow(() -> new Refused(Reason.NO_USABLE_KEY, null));
                if (found.getEncryptionKeys().isEmpty()) {
                    throw new Refused(Reason.NO_USABLE_KEY, null);
                }
                generator.addEncryptionCertificate(found instanceof OpenPGPKey key ? key.toCertificate() : found);
            }
            if (secretKey != null) {
                OpenPGPKey key = signer(secretKey, password);
                if (password != null) {
                    generator.addKeyPassphrase(password);
                }
                generator.addSigningKey(key);
            }
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            try (var stream = generator.open(out)) {
                stream.write(data);
            }
            return out.toByteArray();
        } catch (IOException | org.bouncycastle.openpgp.PGPException | RuntimeException e) {
            throw new Refused(Reason.NO_USABLE_KEY, e);
        }
    }

    private static List<OpenPGPCertificate> read(byte[] data) throws Refused {
        try {
            return api().readKeyOrCertificate().parseKeysOrCertificates(data);
        } catch (IOException | RuntimeException e) {
            throw new Refused(Reason.DAMAGED, e);
        }
    }

    private static List<String> users(OpenPGPCertificate one) {
        return one.getValidUserIds().stream().map(OpenPGPCertificate.OpenPGPUserId::getUserId).toList();
    }

    private static String hex(byte[] bytes) {
        return HexFormat.of().withUpperCase().formatHex(bytes);
    }

    /**
     * Opens a message with one's own keys and checks who signed it.
     *
     * @param secretKeys one's own keys, as {@link #keys} takes them; public ones among them are passed over
     * @param password for those; may be null
     * @param certificates the keys of others, for the signature; may be empty
     */
    public static Opened decrypt(byte[] message, byte[] secretKeys, char[] password, byte[] certificates) throws Refused {
        List<OpenPGPKey> own = new ArrayList<>();
        for (OpenPGPCertificate one : read(secretKeys)) {
            if (one instanceof OpenPGPKey key) {
                own.add(key);
            }
        }
        check(message, own, password);
        OpenPGPMessageProcessor processor = api().decryptAndOrVerifyMessage();
        for (OpenPGPKey key : own) {
            processor.addDecryptionKey(key, password);
        }
        for (OpenPGPCertificate one : certificates == null || certificates.length == 0 ? List.<OpenPGPCertificate>of() : read(certificates)) {
            processor.addVerificationCertificate(one);
        }
        for (OpenPGPKey key : own) { // one's own letters are signed with one's own key
            processor.addVerificationCertificate(key.toCertificate());
        }
        // The library passes over a signature whose key it does not have; that there was one is worth saying.
        List<KeyIdentifier> strangers = new ArrayList<>();
        processor.setMissingOpenPGPCertificateProvider(id -> {
            strangers.add(id);
            return null;
        });
        byte[] content = null;
        try {
            OpenPGPMessageInputStream in = processor.process(new ByteArrayInputStream(message));
            content = whole(in);
            in.close(); // only now is it known whether anything was changed
            OpenPGPMessageInputStream.Result result = in.getResult();
            boolean isEncrypted = result.getEncryptionMethod() != null && result.getEncryptionMethod().isEncrypted();
            if (isEncrypted && "SED".equals(result.getEncryptionMethod().getMode().name()) /* the library marks the constant itself as outdated */) {
                throw new Refused(Reason.NOT_PROTECTED_AGAINST_CHANGES, null);
            }
            Opened opened = new Opened(content, isEncrypted, orStranger(signer(result.getSignatures()), strangers));
            content = null;
            return opened;
        } catch (IOException | PGPException | RuntimeException e) {
            throw new Refused(Reason.DAMAGED, e);
        } finally {
            if (content != null) {
                java.util.Arrays.fill(content, (byte) 0);
            }
        }
    }

    /** Says beforehand what the library would only say as "it did not work": not for us, or the password. */
    private static void check(byte[] message, List<OpenPGPKey> own, char[] password) throws Refused {
        List<KeyIdentifier> meant = new ArrayList<>();
        boolean isOld = false;
        try {
            BcPGPObjectFactory packets = new BcPGPObjectFactory(PGPUtil.getDecoderStream(new ByteArrayInputStream(message)));
            Object first = packets.nextObject();
            while (first instanceof PGPMarker) {
                first = packets.nextObject();
            }
            if (first == null) {
                throw new Refused(Reason.DAMAGED, null);
            }
            if (!(first instanceof PGPEncryptedDataList list)) {
                return; // only signed or packed
            }
            for (PGPEncryptedData one : list) {
                isOld |= !one.isIntegrityProtected() && !one.isAEAD();
                if (one instanceof PGPPublicKeyEncryptedData forKey) {
                    meant.add(forKey.getKeyIdentifier());
                }
            }
        } catch (IOException | RuntimeException e) {
            throw new Refused(Reason.DAMAGED, e);
        }
        if (isOld) {
            throw new Refused(Reason.NOT_PROTECTED_AGAINST_CHANGES, null);
        }
        boolean isForUs = false;
        boolean isLocked = false;
        boolean isOpen = false;
        for (OpenPGPKey key : own) {
            for (OpenPGPKey.OpenPGPSecretKey secret : key.getSecretKeys().values()) {
                boolean isMeant = meant.stream().anyMatch(id -> id.isWildcard() || id.matches(secret.getKeyIdentifier()));
                if (!isMeant) {
                    continue;
                }
                isForUs = true;
                if (!secret.isLocked() || password != null && secret.isPassphraseCorrect(password)) {
                    isOpen = true;
                } else {
                    isLocked = true;
                }
            }
        }
        if (!isForUs) {
            throw new Refused(Reason.NOT_FOR_THESE_KEYS, null);
        }
        if (!isOpen && isLocked) {
            throw new Refused(password == null || password.length == 0 ? Reason.PASSWORD_NEEDED : Reason.WRONG_PASSWORD, null);
        }
    }

    private static byte[] whole(InputStream in) throws IOException, Refused {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] some = new byte[1 << 16];
        for (int count; (count = in.read(some)) >= 0; ) {
            if (out.size() + count > LARGEST) {
                throw new Refused(Reason.TOO_LARGE, null);
            }
            out.write(some, 0, count);
        }
        java.util.Arrays.fill(some, (byte) 0);
        return out.toByteArray();
    }

    /**
     * Checks a signature that stands beside what it signs, as in a signed letter.
     *
     * @param signed exactly the bytes that were signed
     */
    public static Signer verify(byte[] signed, byte[] signature, byte[] certificates) throws Refused {
        try {
            List<KeyIdentifier> signers = new ArrayList<>();
            BcPGPObjectFactory packets = new BcPGPObjectFactory(PGPUtil.getDecoderStream(new ByteArrayInputStream(signature)));
            for (Object one = packets.nextObject(); one != null; one = packets.nextObject()) {
                if (one instanceof PGPSignatureList list) {
                    for (PGPSignature each : list) {
                        signers.addAll(each.getKeyIdentifiers());
                    }
                }
            }
            var processor = api().verifyDetachedSignature().addSignatures(PGPUtil.getDecoderStream(new ByteArrayInputStream(signature)));
            for (OpenPGPCertificate one : certificates == null || certificates.length == 0 ? List.<OpenPGPCertificate>of() : read(certificates)) {
                processor.addVerificationCertificate(one instanceof OpenPGPKey key ? key.toCertificate() : one);
            }
            return orStranger(signer(processor.process(new ByteArrayInputStream(signed))), signers);
        } catch (IOException | RuntimeException e) {
            throw new Refused(Reason.DAMAGED, e);
        }
    }

    private static Signer orStranger(Signer found, List<KeyIdentifier> others) {
        if (found.proof() != Proof.NONE || others.isEmpty()) {
            return found;
        }
        String fingerprint = others.stream().filter(id -> id.getFingerprint() != null).map(id -> hex(id.getFingerprint())).findFirst().orElse("");
        return new Signer(Proof.UNKNOWN, fingerprint, List.of(), null);
    }

    /** One good signature is enough; a bad one beside it changes nothing about that. */
    private static Signer signer(List<OpenPGPDocumentSignature> all) {
        Signer best = Signer.NOBODY;
        for (OpenPGPDocumentSignature one : all) {
            Instant when = one.getCreationTime() == null ? null : one.getCreationTime().toInstant();
            OpenPGPCertificate issuer = one.getIssuerCertificate();
            if (issuer == null) {
                if (best.proof() == Proof.NONE) {
                    KeyIdentifier id = one.getKeyIdentifier();
                    best = new Signer(Proof.UNKNOWN, id == null || id.getFingerprint() == null ? "" : hex(id.getFingerprint()), List.of(), when);
                }
                continue;
            }
            boolean isGood;
            try {
                isGood = one.isValid();
            } catch (PGPException | RuntimeException e) {
                isGood = false;
            }
            if (isGood) {
                return new Signer(Proof.GOOD, hex(issuer.getFingerprint()), users(issuer), when);
            }
            best = new Signer(Proof.BAD, hex(issuer.getFingerprint()), users(issuer), when);
        }
        return best;
    }
}
