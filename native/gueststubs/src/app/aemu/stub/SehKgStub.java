package app.aemu.stub;

import android.os.Binder;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;

import java.lang.reflect.Method;
import java.util.HashMap;

/**
 * "vendor.samsung.hardware.tlc.kg.ISehKg/default" (Samsung, Android 12+): the Knox Guard (KG) trustlet service.
 *
 * On a phone, the board's vendor.samsung.hardware.tlc.kg-service (rc service "kgtaserv", started on demand) is a QSEECom client
 * that asks the Knox Guard trusted application in the secure world for the lock state. There is no secure world here, so the
 * client side (aidl_comm_kg_client.so, used by system_server's KnoxGuardSeService and by com.samsung.android.kgclient) found
 * no service ("getISehKg: not declared", "TZ_KGTA_initialize: Cannot get KG AIDL Service", ret = -1006) and the state read
 * "Error". Knox Guard treats a state it cannot read as a reason to lock: KNOXGUARD security screen, "(3010) The phone cannot be
 * used without approval", on a device that was never enrolled.
 *
 * This service stands in for the missing secure world and says what an un-enrolled device says: state "Completed" (nothing
 * to enforce). Nothing is faked about a phone, there is none; and nothing in the firmware is changed: kgclient and the board's
 * programs stay as they are, the board's own service is simply not started (it would only fail in QSEECom_start_app).
 *
 * app_process /system/bin app.aemu.stub.SehKgStub
 *
 * Layout (checked against vendor.samsung.hardware.tlc.kg-V2-ndk.so of the firmware, stable AIDL, 28 methods):
 *   transaction code = 1 + index in declaration order (generateHotpDhRequest = 1 ... readSfPolicy = 28), see CALLS;
 *   getInterfaceVersion = 0x00ffffff (answers 2), getInterfaceHash = 0x00fffffe (HASH);
 *   every method returns int (the TA's result code) first, then its "out byte[]" arguments, in that order.
 * The client (TZ_KGTA_initialize) succeeds only when initiate() returns status OK and 0; getKgState() returns the state as
 * the ordinal of kgclient's state enum: Prenormal 0, Checking 1, Active 2, Locked 3, Completed 4, Error 5.
 * Every other method answers -1000, the code the board's own service returns when the trusted application cannot be reached.
 * The state can be changed without a rebuild: setprop aemu.kg.state <0..5> in the guest, read on every call.
 */
public final class SehKgStub {
    static final String DESCRIPTOR = "vendor.samsung.hardware.tlc.kg.ISehKg";
    static final String SERVICE = DESCRIPTOR + "/default";
    static final int VERSION = 2;
    static final String HASH = "5ae50847bb2fb5208074637439f73c163f3d8d5e";
    static final int GET_INTERFACE_VERSION = 0x00ffffff;
    static final int GET_INTERFACE_HASH = 0x00fffffe;
    static final int STATE_COMPLETED = 4;
    static final int TA_UNAVAILABLE = -1000;

    /** Method names by transaction code (index + 1) with the number of "out byte[]" arguments each one has. */
    private static final String[] CALLS = {
        "generateHotpDhRequest", "getClientData", "getHdmStatus", "getHotpChallengeCode", "getKgId", "getKgPolicy",
        "getKgState", "getLockActionData", "getLockActionId", "getNonce", "getTAInfo", "initiate", "lockScreen",
        "provisionCert", "resetKgInfo", "setClientData", "setUserCheckingState", "terminate", "unlockScreen",
        "verifyCompleteToken", "verifyHotpDhChallengeCode", "verifyHotpPin", "verifyHotpSecret", "verifyKgPolicy",
        "verifyKgRot", "verifyRegistrationInfo", "verifySfPolicy", "readSfPolicy" };
    private static final String[] WITH_OUT_ARRAY = {
        "generateHotpDhRequest", "getClientData", "getHdmStatus", "getHotpChallengeCode", "getKgId", "getKgPolicy",
        "getLockActionData", "getLockActionId", "getNonce", "getTAInfo", "verifyKgPolicy", "verifyKgRot",
        "verifyRegistrationInfo", "readSfPolicy" };

    public static void main(String[] args) throws Exception {
        Looper.prepare();
        final HashMap<Integer, String> byCode = new HashMap<Integer, String>();
        for (int i = 0; i < CALLS.length; i++) byCode.put(i + 1, CALLS[i]);
        final HashMap<String, Boolean> outArray = new HashMap<String, Boolean>();
        for (String n : WITH_OUT_ARRAY) outArray.put(n, Boolean.TRUE);

        Binder binder = new Binder() {
            @Override protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) {
                if (code == INTERFACE_TRANSACTION) { if (reply != null) reply.writeString(DESCRIPTOR); return true; }
                final boolean version = code == GET_INTERFACE_VERSION, hash = code == GET_INTERFACE_HASH;
                final String call = byCode.get(code);
                if (!version && !hash && call == null) return false;       // not ours: the caller gets UNKNOWN_TRANSACTION
                if (reply == null) return true;
                try {
                    data.enforceInterface(DESCRIPTOR);
                } catch (SecurityException e) {
                    reply.writeException(e);
                    return true;
                }
                reply.writeNoException();
                if (version) { reply.writeInt(VERSION); return true; }
                if (hash) { reply.writeString(HASH); return true; }
                reply.writeInt(result(call));
                if (outArray.containsKey(call)) reply.writeByteArray(new byte[0]);   // an empty array, never null: the client reads a non-null vector
                return true;
            }
        };
        // a stable (VINTF) AIDL interface: the NDK client refuses a binder that is not marked, and servicemanager wants the declaration
        // (vendor/etc/vintf/manifest/aemu-kg-trustlet.xml, written by TreeFixer) for a marked one
        try {
            Method mark = Binder.class.getMethod("markVintfStability");
            mark.invoke(binder);
        } catch (Throwable t) {
            System.out.println("aemu-kgta: markVintfStability failed: " + t);
        }
        Class<?> sm = Class.forName("android.os.ServiceManager");
        Method add = sm.getMethod("addService", String.class, IBinder.class);
        add.invoke(null, SERVICE, binder);
        System.out.println("aemu-kgta: " + SERVICE + " registered, KG state " + state());
        System.out.flush();
        Looper.loop();
    }

    private static int result(String call) {
        if ("initiate".equals(call) || "terminate".equals(call)) return 0;
        if ("getKgState".equals(call)) return state();
        return TA_UNAVAILABLE;
    }

    /** The state getKgState() reports: "aemu.kg.state" (0..5) when set, else Completed. */
    private static int state() {
        try {
            Method get = Class.forName("android.os.SystemProperties").getMethod("get", String.class, String.class);
            int s = Integer.parseInt(((String) get.invoke(null, "aemu.kg.state", "")).trim());
            if (in0to5(s)) return s;
        } catch (Throwable ignored) { /* unset or not a number */ }
        return STATE_COMPLETED;
    }

    private static boolean in0to5(int s) { return s >= 0 && s <= 5; }
}
