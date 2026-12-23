package de.schliweb.carrier.desktop;

import de.schliweb.carrier.core.Envelope;
import de.schliweb.carrier.core.Envelope.Lock;
import de.schliweb.carrier.core.Envelope.Proof;
import de.schliweb.carrier.pgp.Pgp;
import java.util.List;

/**
 * Opens and checks letters with the keys it was given. Used in the process that reads letters: what is
 * opened is a letter from anybody again.
 *
 * @param own one's own keys, as they were imported; may be empty
 * @param password for those; may be empty
 * @param others the keys of others; may be empty
 */
record Seals(byte[] own, char[] password, byte[] others) implements Envelope.Opener {
    @Override
    public Envelope.Result open(byte[] message) {
        if (own.length == 0) {
            return closed(Lock.NO_KEY);
        }
        try {
            Pgp.Opened opened = Pgp.decrypt(message, own, password.length == 0 ? null : password, others);
            if (!opened.isEncrypted()) {
                return closed(Lock.DAMAGED); // says it is encrypted and is not: nothing that should look protected
            }
            Pgp.Signer signer = opened.signer();
            return new Envelope.Result(opened.content(), new Envelope.State(Lock.OPENED, proof(signer.proof()), signer.fingerprint(), signer.users()));
        } catch (Pgp.Refused e) {
            return closed(switch (e.reason()) {
                case NOT_FOR_THESE_KEYS -> Lock.NOT_FOR_US;
                case PASSWORD_NEEDED, WRONG_PASSWORD -> Lock.PASSWORD;
                case NOT_PROTECTED_AGAINST_CHANGES -> Lock.UNSAFE;
                case DAMAGED, TOO_LARGE -> Lock.DAMAGED;
            });
        } catch (RuntimeException | StackOverflowError e) {
            return closed(Lock.DAMAGED);
        }
    }

    private static Envelope.Result closed(Lock why) {
        return new Envelope.Result(null, new Envelope.State(why, Proof.NONE, "", List.of()));
    }

    @Override
    public Envelope.State check(byte[] signed, byte[] signature) {
        try {
            // One's own keys count as well: letters one has signed oneself.
            byte[] known = new byte[own.length + others.length];
            System.arraycopy(own, 0, known, 0, own.length);
            System.arraycopy(others, 0, known, own.length, others.length);
            Pgp.Signer signer = Pgp.verify(signed, signature, known);
            return new Envelope.State(Lock.NONE, proof(signer.proof()), signer.fingerprint(), signer.users());
        } catch (Pgp.Refused | RuntimeException | StackOverflowError e) {
            return new Envelope.State(Lock.NONE, Proof.BAD, "", List.of());
        }
    }

    private static Proof proof(Pgp.Proof proof) {
        return switch (proof) {
            case NONE -> Proof.NONE;
            case GOOD -> Proof.GOOD;
            case BAD -> Proof.BAD;
            case UNKNOWN -> Proof.UNKNOWN;
        };
    }
}
