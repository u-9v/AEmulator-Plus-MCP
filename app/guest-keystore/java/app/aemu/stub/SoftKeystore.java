/* Added for AEmulator Plus, 2026-12-24. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.stub;

import android.os.Binder;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import android.os.Parcelable;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.URLEncoder;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * "android.security.keystore" for an Android 10 / 11 guest that has no keymaster HAL. The stand-in of aemu-stubs.jar only let
 * system_server start: it answered every call with an empty reply, which reads as error 0, so generating a key threw
 * ProviderException ("KeyStoreException: OK") and Wi-Fi's config store took system_server down with it on user unlock.
 * Here AES and HMAC keys are real (generate, look up, delete, encrypt, decrypt, sign, verify) and are kept in plain files
 * under /data/misc/aemu-keystore: there is no secure hardware to protect them. RSA and EC are not implemented.
 *
 * Usage: app_process -Djava.class.path=/system/framework/aemu-keystore.jar /system/bin app.aemu.stub.SoftKeystore
 */
public final class SoftKeystore extends Binder {
    private static final String NAME = "android.security.keystore";
    private static final String DESCRIPTOR = "android.security.keystore.IKeystoreService";
    private static final File DIR = new File("/data/misc/aemu-keystore");
    private static final int NO_ERROR = 1, SYSTEM_ERROR = 4, KEY_NOT_FOUND = 7;

    // KeymasterDefs: tag type in the top four bits
    private static final int TAG_ALGORITHM = 0x10000002, TAG_KEY_SIZE = 0x30000003,
            TAG_BLOCK_MODE = 0x20000004, TAG_DIGEST = 0x20000005, TAG_PADDING = 0x20000006, TAG_ORIGIN = 0x100002be,
            TAG_AAD = 0x900003e8, TAG_NONCE = 0x900003e9, TAG_MAC_LENGTH = 0x300003eb;

    private static final class Op {
        int purpose, algorithm, mode, padding, digest, macBits;
        byte[] key, iv;
        final ByteArrayOutputStream aad = new ByteArrayOutputStream(), input = new ByteArrayOutputStream();
    }

    private static final class Key {
        Object args;
        byte[] material;
    }

    private final Map<Integer, String> names = new HashMap<Integer, String>();
    private final Map<String, Method> methods = new HashMap<String, Method>();
    private final Map<IBinder, Op> operations = new HashMap<IBinder, Op>();

    private SoftKeystore() throws Exception {
        for (Field f : Class.forName(DESCRIPTOR + "$Stub").getDeclaredFields()) {
            if (!f.getName().startsWith("TRANSACTION_")) continue;
            f.setAccessible(true);
            names.put(f.getInt(null), f.getName().substring("TRANSACTION_".length()));
        }
        for (Method m : Class.forName(DESCRIPTOR).getMethods()) methods.put(m.getName(), m);
    }

    public static void main(String[] args) {
        try {
            Looper.prepare();
            Class<?> sm = Class.forName("android.os.ServiceManager");
            // a real keystore that is already there keeps its name
            if (sm.getMethod("checkService", String.class).invoke(null, NAME) == null) {
                sm.getMethod("addService", String.class, IBinder.class).invoke(null, NAME, new SoftKeystore());
                System.out.println("aemu-keystore: software keystore registered (AES, HMAC)");
            }
            System.out.flush();
            Looper.loop();
        } catch (Throwable t) {
            t.printStackTrace(System.out);
            System.out.flush();
        }
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws android.os.RemoteException {
        if (code == INTERFACE_TRANSACTION) {
            if (reply != null) reply.writeString(DESCRIPTOR);
            return true;
        }
        String name = names.get(code);
        if (name == null) return super.onTransact(code, data, reply, flags);
        data.enforceInterface(DESCRIPTOR);
        synchronized (this) {
            try {
                handle(name, data, reply);
            } catch (Throwable t) {
                System.out.println("aemu-keystore: " + name + " failed: " + t);
                System.out.flush();
                reply.setDataSize(0);
                reply.setDataPosition(0);
                reply.writeNoException();
                reply.writeInt(SYSTEM_ERROR);
            }
        }
        return true;
    }

    private void handle(String name, Parcel data, Parcel reply) throws Exception {
        if (name.equals("getState")) {
            answer(reply, NO_ERROR);
        } else if (name.equals("exist")) {
            answer(reply, file(data.readString(), data.readInt()).isFile() ? NO_ERROR : KEY_NOT_FOUND);
        } else if (name.equals("del")) {
            answer(reply, file(data.readString(), data.readInt()).delete() ? NO_ERROR : KEY_NOT_FOUND);
        } else if (name.equals("generateKey")) {
            IBinder cb = data.readStrongBinder();
            String alias = data.readString();
            Object args = readArgs(data);
            data.createByteArray(); // entropy
            generate(cb, file(alias, data.readInt()), args);
            answer(reply, NO_ERROR);
        } else if (name.equals("getKeyCharacteristics")) {
            IBinder cb = data.readStrongBinder();
            String alias = data.readString();
            for (int i = 0; i < 2; i++) if (data.readInt() != 0) data.createByteArray(); // two KeymasterBlobs
            Key key = load(file(alias, data.readInt()));
            characteristics(cb, key == null ? KEY_NOT_FOUND : NO_ERROR, key == null ? null : key.args);
            answer(reply, NO_ERROR);
        } else if (name.equals("begin")) {
            IBinder cb = data.readStrongBinder();
            data.readStrongBinder(); // the caller's death token
            String alias = data.readString();
            int purpose = data.readInt();
            data.readInt(); // pruneable
            Object params = readArgs(data);
            data.createByteArray();
            begin(cb, file(alias, data.readInt()), purpose, params);
            answer(reply, NO_ERROR);
        } else if (name.equals("update")) {
            IBinder cb = data.readStrongBinder();
            IBinder token = data.readStrongBinder();
            Object params = readArgs(data);
            byte[] input = data.createByteArray();
            Op op = operations.get(token);
            if (op == null) {
                result(cb, -28, token, 0, null, null);
            } else {
                byte[] aad = bytes(params, TAG_AAD);
                if (aad != null) op.aad.write(aad);
                if (input != null) op.input.write(input);
                // everything is held back until finish: the framework's streamer only needs the input consumed
                result(cb, NO_ERROR, token, input == null ? 0 : input.length, null, null);
            }
            answer(reply, NO_ERROR);
        } else if (name.equals("finish")) {
            IBinder cb = data.readStrongBinder();
            IBinder token = data.readStrongBinder();
            Object params = readArgs(data);
            byte[] signature = data.createByteArray();
            finish(cb, token, params, signature);
            answer(reply, NO_ERROR);
        } else if (name.equals("abort")) {
            IBinder cb = data.readStrongBinder();
            operations.remove(data.readStrongBinder());
            call(cb, "android.security.keystore.IKeystoreResponseCallback", response(NO_ERROR));
            answer(reply, NO_ERROR);
        } else {
            Method m = methods.get(name);
            Class<?> t = m == null ? int.class : m.getReturnType();
            reply.writeNoException();
            if (t == int.class) reply.writeInt(NO_ERROR);
            else if (t == boolean.class) reply.writeInt(name.equals("isOperationAuthorized") ? 1 : 0);
            else if (t == long.class) reply.writeLong(-1L);
            else if (t == String[].class) reply.writeStringArray(new String[0]);
            else if (t != void.class) reply.writeInt(t.isArray() ? -1 : 0);
        }
    }

    private static void answer(Parcel reply, int code) {
        reply.writeNoException();
        reply.writeInt(code);
    }

    // ------------------------------------------------------------------ keys

    private static File file(String alias, int uid) throws IOException {
        if (uid < 0) uid = Binder.getCallingUid();
        return new File(DIR, uid + "_" + URLEncoder.encode(String.valueOf(alias), "UTF-8"));
    }

    private void generate(IBinder cb, File f, Object args) throws Exception {
        int algorithm = single(args, TAG_ALGORITHM, -1);
        long bits = unsigned(args, TAG_KEY_SIZE, algorithm == SoftKeyCore.HMAC ? 256 : 128);
        if ((algorithm != SoftKeyCore.AES && algorithm != SoftKeyCore.HMAC) || bits < 64 || bits > 4096) {
            characteristics(cb, SoftKeyCore.ERR_UNSUPPORTED, null);
            return;
        }
        args.getClass().getMethod("addEnum", int.class, int.class).invoke(args, TAG_ORIGIN, 0); // generated
        Parcel p = Parcel.obtain();
        byte[] packed;
        try {
            ((Parcelable) args).writeToParcel(p, 0);
            packed = p.marshall();
        } finally {
            p.recycle();
        }
        DIR.mkdirs();
        DataOutputStream out = new DataOutputStream(new FileOutputStream(f));
        try {
            out.writeInt(packed.length);
            out.write(packed);
            byte[] material = SoftKeyCore.random((int) (bits / 8));
            out.writeInt(material.length);
            out.write(material);
        } finally {
            out.close();
        }
        characteristics(cb, NO_ERROR, args);
    }

    private static Key load(File f) throws Exception {
        if (!f.isFile()) return null;
        DataInputStream in = new DataInputStream(new FileInputStream(f));
        try {
            byte[] packed = new byte[in.readInt()];
            in.readFully(packed);
            Key k = new Key();
            k.material = new byte[in.readInt()];
            in.readFully(k.material);
            Parcel p = Parcel.obtain();
            try {
                p.unmarshall(packed, 0, packed.length);
                p.setDataPosition(0);
                k.args = creator("android.security.keymaster.KeymasterArguments").createFromParcel(p);
            } finally {
                p.recycle();
            }
            return k;
        } finally {
            in.close();
        }
    }

    // ------------------------------------------------------------------ operations

    private void begin(IBinder cb, File f, int purpose, Object params) throws Exception {
        Key key = load(f);
        if (key == null) {
            result(cb, KEY_NOT_FOUND, null, 0, null, null);
            return;
        }
        Op op = new Op();
        op.purpose = purpose;
        op.key = key.material;
        op.algorithm = single(key.args, TAG_ALGORITHM, -1);
        op.mode = first(params, TAG_BLOCK_MODE, first(key.args, TAG_BLOCK_MODE, -1));
        op.padding = first(params, TAG_PADDING, SoftKeyCore.PAD_NONE);
        op.digest = first(params, TAG_DIGEST, first(key.args, TAG_DIGEST, 4));
        op.macBits = (int) unsigned(params, TAG_MAC_LENGTH, 128);
        op.iv = bytes(params, TAG_NONCE);
        Object out = Class.forName("android.security.keymaster.KeymasterArguments").newInstance();
        if (op.algorithm == SoftKeyCore.AES && op.iv == null && purpose == SoftKeyCore.ENCRYPT) {
            op.iv = SoftKeyCore.newIv(op.mode);
            if (op.iv != null) out.getClass().getMethod("addBytes", int.class, byte[].class).invoke(out, TAG_NONCE, op.iv);
        }
        IBinder token = new Binder();
        // a caller that never finishes must not grow this for ever
        if (operations.size() > 64) operations.clear();
        operations.put(token, op);
        result(cb, NO_ERROR, token, 0, null, out);
    }

    private void finish(IBinder cb, IBinder token, Object params, byte[] signature) throws Exception {
        Op op = operations.remove(token);
        if (op == null) {
            result(cb, -28, token, 0, null, null);
            return;
        }
        byte[] aad = bytes(params, TAG_AAD);
        if (aad != null) op.aad.write(aad);
        try {
            byte[] out = op.algorithm == SoftKeyCore.HMAC
                    ? SoftKeyCore.hmac(op.key, op.purpose, op.digest, op.macBits, op.input.toByteArray(), signature)
                    : SoftKeyCore.cipher(op.key, op.purpose, op.mode, op.padding, op.iv, op.macBits, op.aad.toByteArray(), op.input.toByteArray());
            result(cb, NO_ERROR, token, 0, out, null);
        } catch (SoftKeyCore.Failed e) {
            result(cb, e.code, token, 0, null, null);
        }
    }

    // ------------------------------------------------------------------ the framework's parcelables, by reflection

    private static Parcelable.Creator<?> creator(String cls) throws Exception {
        return (Parcelable.Creator<?>) Class.forName(cls).getField("CREATOR").get(null);
    }

    private static Object readArgs(Parcel data) throws Exception {
        if (data.readInt() == 0) return Class.forName("android.security.keymaster.KeymasterArguments").newInstance();
        return creator("android.security.keymaster.KeymasterArguments").createFromParcel(data);
    }

    /** A tag that occurs once (KM_ENUM). */
    private static int single(Object args, int tag, int fallback) throws Exception {
        return (Integer) args.getClass().getMethod("getEnum", int.class, int.class).invoke(args, tag, fallback);
    }

    /** The first value of a repeatable tag (KM_ENUM_REP): getEnum() refuses these. */
    private static int first(Object args, int tag, int fallback) throws Exception {
        List<?> all = (List<?>) args.getClass().getMethod("getEnums", int.class).invoke(args, tag);
        return all.isEmpty() ? fallback : (Integer) all.get(0);
    }

    private static long unsigned(Object args, int tag, long fallback) throws Exception {
        return (Long) args.getClass().getMethod("getUnsignedInt", int.class, long.class).invoke(args, tag, fallback);
    }

    private static byte[] bytes(Object args, int tag) throws Exception {
        return (byte[]) args.getClass().getMethod("getBytes", int.class, byte[].class).invoke(args, tag, null);
    }

    private static Object response(int code) throws Exception {
        Parcel p = Parcel.obtain();
        try {
            p.writeInt(code);
            p.writeString(null);
            p.setDataPosition(0);
            return creator("android.security.keystore.KeystoreResponse").createFromParcel(p);
        } finally {
            p.recycle();
        }
    }

    private static void call(IBinder cb, String callback, Object... args) throws Exception {
        if (cb == null) return;
        Object target = Class.forName(callback + "$Stub").getMethod("asInterface", IBinder.class).invoke(null, cb);
        for (Method m : Class.forName(callback).getMethods()) {
            if (m.getName().equals("onFinished")) {
                m.invoke(target, args);
                return;
            }
        }
        throw new NoSuchMethodException(callback + ".onFinished");
    }

    private static void characteristics(IBinder cb, int code, Object args) throws Exception {
        Object kc = Class.forName("android.security.keymaster.KeyCharacteristics").newInstance();
        Class<?> ka = Class.forName("android.security.keymaster.KeymasterArguments");
        kc.getClass().getField("swEnforced").set(kc, args != null ? args : ka.newInstance());
        kc.getClass().getField("hwEnforced").set(kc, ka.newInstance());
        call(cb, "android.security.keystore.IKeystoreKeyCharacteristicsCallback", response(code), kc);
    }

    /** An OperationResult, built through its parcel form (the constructors differ between releases). */
    private static void result(IBinder cb, int code, IBinder token, int consumed, byte[] output, Object outParams) throws Exception {
        Object args = outParams != null ? outParams : Class.forName("android.security.keymaster.KeymasterArguments").newInstance();
        Parcel p = Parcel.obtain();
        Object r;
        try {
            p.writeInt(code);
            p.writeStrongBinder(token);
            p.writeLong(token == null ? 0L : (long) System.identityHashCode(token));
            p.writeInt(consumed);
            p.writeByteArray(output);
            ((Parcelable) args).writeToParcel(p, 0);
            p.setDataPosition(0);
            r = creator("android.security.keymaster.OperationResult").createFromParcel(p);
        } finally {
            p.recycle();
        }
        call(cb, "android.security.keystore.IKeystoreOperationResultCallback", r);
    }
}
