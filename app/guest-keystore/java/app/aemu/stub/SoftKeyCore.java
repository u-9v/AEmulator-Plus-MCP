/* Added for AEmulator Plus, 2026-12-24. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.stub;

import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;

import javax.crypto.AEADBadTagException;
import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** The AES and HMAC operations of {@link SoftKeystore}, in Keymaster's numbers. No Android classes: tested on the host. */
final class SoftKeyCore {
    static final int AES = 32, HMAC = 128;
    static final int ECB = 1, CBC = 2, CTR = 3, GCM = 32;
    static final int PAD_NONE = 1, PAD_PKCS7 = 64;
    static final int ENCRYPT = 0, DECRYPT = 1, SIGN = 2, VERIFY = 3;
    static final int ERR_UNSUPPORTED = -4, ERR_INPUT_LENGTH = -21, ERR_VERIFICATION = -30;

    private static final SecureRandom RANDOM = new SecureRandom();

    static final class Failed extends Exception {
        final int code;
        Failed(int code) { super("keymaster error " + code); this.code = code; }
    }

    static byte[] random(int n) {
        byte[] b = new byte[n];
        RANDOM.nextBytes(b);
        return b;
    }

    private static String mac(int digest) throws Failed {
        switch (digest) {
            case 2: return "HmacSHA1";
            case 3: return "HmacSHA224";
            case 4: return "HmacSHA256";
            case 5: return "HmacSHA384";
            case 6: return "HmacSHA512";
            default: throw new Failed(ERR_UNSUPPORTED);
        }
    }

    /** The IV an encryption needs when the caller brought none; null for ECB. */
    static byte[] newIv(int mode) {
        return mode == ECB ? null : random(mode == GCM ? 12 : 16);
    }

    static byte[] cipher(byte[] key, int purpose, int mode, int padding, byte[] iv, int tagBits, byte[] aad, byte[] input) throws Failed {
        if (purpose != ENCRYPT && purpose != DECRYPT) throw new Failed(ERR_UNSUPPORTED);
        String name = mode == GCM ? "GCM" : mode == CBC ? "CBC" : mode == CTR ? "CTR" : mode == ECB ? "ECB" : null;
        if (name == null) throw new Failed(ERR_UNSUPPORTED);
        try {
            Cipher c = Cipher.getInstance("AES/" + name + "/" + (padding == PAD_PKCS7 ? "PKCS5Padding" : "NoPadding"));
            SecretKeySpec k = new SecretKeySpec(key, "AES");
            int op = purpose == ENCRYPT ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE;
            if (mode == ECB) c.init(op, k);
            else if (mode == GCM) c.init(op, k, new GCMParameterSpec(tagBits, iv));
            else c.init(op, k, new IvParameterSpec(iv));
            if (mode == GCM && aad.length > 0) c.updateAAD(aad);
            return c.doFinal(input);
        } catch (AEADBadTagException e) {
            throw new Failed(ERR_VERIFICATION);
        } catch (GeneralSecurityException e) {
            throw new Failed(ERR_INPUT_LENGTH);
        }
    }

    /** SIGN returns the code cut to macBits; VERIFY compares with signature and returns nothing. */
    static byte[] hmac(byte[] key, int purpose, int digest, int macBits, byte[] input, byte[] signature) throws Failed {
        try {
            Mac m = Mac.getInstance(mac(digest));
            m.init(new SecretKeySpec(key, m.getAlgorithm()));
            byte[] full = m.doFinal(input);
            int want = purpose == SIGN ? macBits / 8 : signature == null ? 0 : signature.length;
            if (want <= 0 || want > full.length) want = full.length;
            byte[] out = new byte[want];
            System.arraycopy(full, 0, out, 0, want);
            if (purpose == SIGN) return out;
            if (purpose != VERIFY) throw new Failed(ERR_UNSUPPORTED);
            if (signature == null || !MessageDigest.isEqual(out, signature)) throw new Failed(ERR_VERIFICATION);
            return new byte[0];
        } catch (GeneralSecurityException e) {
            throw new Failed(ERR_UNSUPPORTED);
        }
    }
}
