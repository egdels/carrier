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
 * @param own one's own keys, each as it was imported with its password; may be empty
 * @param others the keys of others; may be empty
 */
record Seals(List<Own> own, byte[] others) implements Envelope.Opener {
    /** @param password may be empty */
    record Own(byte[] key, char[] password) {}

    /** With each key in turn; what is said if none opens it is the most telling of what they said. */
    @Override
    public Envelope.Result open(byte[] message) {
        Envelope.Result best = closed(own.isEmpty() ? Lock.NO_KEY : Lock.NOT_FOR_US);
        for (Own one : own) {
            Envelope.Result result = open(message, one.key(), one.password());
            Lock lock = result.state().lock();
            if (lock == Lock.OPENED) {
                return result;
            }
            if (lock != Lock.NOT_FOR_US && (best.state().lock() == Lock.NOT_FOR_US || lock == Lock.PASSWORD)) {
                best = result;
            }
        }
        return best;
    }

    private Envelope.Result open(byte[] message, byte[] own, char[] password) {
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
                case DAMAGED, TOO_LARGE, NO_USABLE_KEY -> Lock.DAMAGED;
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
            java.io.ByteArrayOutputStream all = new java.io.ByteArrayOutputStream();
            for (Own one : own) {
                all.writeBytes(one.key());
                all.write('\n');
            }
            all.writeBytes(others);
            byte[] known = all.toByteArray();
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
