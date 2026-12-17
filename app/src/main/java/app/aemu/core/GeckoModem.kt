/* Added for AEmulator Plus, 2026-12-16: the radio of Firefox OS (Gonk): SIM status, incoming calls and messages, registration, signal. GPL-3.0; see LICENSE and NOTICE.md. */
package app.aemu.core

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Calendar
import java.util.TimeZone
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/**
 * `ro.moz.ril.*` switches of a Firefox OS build: Gecko's RIL worker (ril_worker.js) is written for AOSP's rild, and the vendor
 * RILs of the phones it shipped on deviate from it in small ways, which the build declares in build.prop. The worker takes the
 * parcel layouts from these, so the modem has to speak them: it is, in effect, the vendor RIL of the emulated phone.
 */
data class GeckoQuirks(
    /** `ro.moz.ril.simstate_extra_field`: four more ints after every application of the card status (Qualcomm; ZTE Open) */
    val simAppStateExtraFields: Boolean = false,
    /** `ro.moz.ril.callstate_extra_int`: one more int in every call of the call list, after the voice privacy flag */
    val callstateExtraInt: Boolean = false,
    /** `ro.moz.ril.extra_int_2nd_call`: one more int in front of every call but the first */
    val extraIntSecondCall: Boolean = false,
    /** `ro.moz.ril.numclients`: how many RIL clients (SIM slots) Gecko starts; the modem serves one */
    val numClients: Int = 1,
) {
    companion object {
        private val PROP_FILES = listOf("system/build.prop", "default.prop", "system/default.prop", "system/vendor/build.prop")

        fun fromProps(p: Map<String, String>): GeckoQuirks {
            fun on(k: String) = p[k]?.trim()?.let { it.equals("true", true) || it == "1" } == true
            return GeckoQuirks(
                simAppStateExtraFields = on("ro.moz.ril.simstate_extra_field"),
                callstateExtraInt = on("ro.moz.ril.callstate_extra_int"),
                extraIntSecondCall = on("ro.moz.ril.extra_int_2nd_call"),
                numClients = p["ro.moz.ril.numclients"]?.trim()?.toIntOrNull()?.coerceAtLeast(1) ?: 1,
            )
        }

        /** the quirks a firmware tree declares (the later file of [PROP_FILES] wins, as the property service loads them) */
        fun fromTree(root: File): GeckoQuirks {
            val p = LinkedHashMap<String, String>()
            for (f in PROP_FILES) {
                val file = File(root, f)
                if (!file.isFile) continue
                runCatching {
                    file.readLines().forEach { l ->
                        val t = l.trim()
                        if (t.startsWith("ro.moz.ril.") && t.contains('=')) p[t.substringBefore('=').trim()] = t.substringAfter('=').trim()
                    }
                }
            }
            return fromProps(p)
        }
    }
}

/**
 * The modem behind Gecko's `/dev/socket/rilproxy` (what rild plus rilproxy are on a phone): a fake GSM/UMTS radio with one SIM slot.
 * It speaks the RIL socket protocol of Android 4.x that Gecko's RIL worker was written against: a frame is a big-endian length and
 * a little-endian parcel; requests are (request, serial, data), solicited responses (0, serial, error, data), unsolicited ones (1, code, data).
 *
 * What the guest sees: a radio that stays off until Gecko turns it on, a SIM card that is ready, absent, asking for its PIN or its PUK
 * (changeable while the VM runs: [setSimState]), registration on the SIM's operator with a signal level and a radio technology that
 * the host can change, calls (outgoing ones ring through to "answered" by themselves; incoming ones come from [ring]), call waiting,
 * short messages in both directions ([deliverSms]; what the guest sends is reported to [onSmsSent]), a data connection and a USSD stand-in.
 *
 * No Android classes here on purpose: the file compiles and runs on a plain JVM, so the tests (and a harness that connects it to
 * Gecko's own ril_worker.js) exercise the code the VM runs.
 */
class GeckoModem(
    private val id: Identity,
    private val quirks: GeckoQuirks = GeckoQuirks(),
    private val log: (String) -> Unit = {},
    initialSim: SimState = SimState.READY,
    tech: Int = TECH_EDGE,
) {
    enum class SimState { READY, ABSENT, PIN_REQUIRED, PUK_REQUIRED }

    /** [pin] / [puk]: the codes that unlock the card when [SimState.PIN_REQUIRED] / [SimState.PUK_REQUIRED] is selected */
    data class Identity(
        val imei: String,
        val imeisv: String,
        val baseband: String,
        val imsi: String,
        val iccid: String,
        val mcc: String,
        val mnc: String,
        val operator: String,
        val number: String,
        val pin: String = DEFAULT_PIN,
        val puk: String = DEFAULT_PUK,
    )

    private class Call(val index: Int, var state: Int, val number: String, val incoming: Boolean, var multiparty: Boolean = false)

    private val lock = Any()
    private val writeLock = Any()
    private val scheduler: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "gecko-modem-timer").apply { isDaemon = true }
    }
    private val simFiles: LegacySimIo.Files = LegacySimIo.Files(
        SimCards.efIccid(id.iccid), SimCards.efSpn(id.operator), SimCards.efMsisdn(id.number), SimCards.efAd(id.mnc))

    @Volatile private var out: OutputStream? = null
    private var radioOn = false
    private var sim = initialSim
    private var pinEnabled = initialSim == SimState.PIN_REQUIRED
    /** the PIN the card asks for: the identity's, until the person (or a PUK) changes it */
    private var currentPin = id.pin
    private var pinTries = MAX_PIN_TRIES
    private var pukTries = MAX_PUK_TRIES
    private var hostTech = tech
    private var preferredType = PREFERRED_GSM_WCDMA_AUTO
    private var asu = 20
    private var dataActive = false
    private val calls = ArrayList<Call>()
    private var callGen = 0
    private var smsRef = 0
    private var concatRef = (System.nanoTime() and 0xff).toInt()
    private val unsupportedSeen = HashSet<Int>()

    /** a message the guest sent: (recipient, text); the text is empty when it could not be decoded */
    @Volatile var onSmsSent: ((String, String) -> Unit)? = null

    /** how many requests the guest has made on its connections; telephony is "up" once this moves */
    @Volatile var requests = 0L
        private set

    val connected: Boolean get() = out != null
    val simState: SimState get() = synchronized(lock) { sim }
    val radioPowered: Boolean get() = synchronized(lock) { radioOn }
    val operatorNumeric: String get() = id.mcc + id.mnc

    /** radio technology the network reports (what the host chose, limited by the guest's preferred network type) */
    val technology: Int get() = synchronized(lock) { effectiveTech() }

    // --------------------------------------------------------------------------------------------------- connection

    /** Serves one connection of the guest's RIL client until it closes; Gecko reconnects when it restarts. */
    fun serve(input: InputStream, output: OutputStream) {
        synchronized(lock) {
            out = output
            calls.clear()
            callGen++
        }
        log("radio: Gecko connected to the modem" + if (quirks.numClients > 1) " (SIM slot 1 of ${quirks.numClients})" else "")
        send(output, unsol(UNSOL_RIL_CONNECTED, ints(RIL_VERSION)))
        send(output, unsol(UNSOL_RADIO_STATE_CHANGED, le(radioStateValue())))
        val din = DataInputStream(input)
        try {
            while (true) {
                val len = try { din.readInt() } catch (e: IOException) { break }
                if (len <= 0 || len > 1 shl 20) break
                val body = ByteArray(len)
                din.readFully(body)
                if (len < 8) continue
                val b = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
                val request = b.getInt()
                val serial = b.getInt()
                requests++
                synchronized(lock) {
                    val reply = runCatching { handle(request, Req(b)) }.getOrElse {
                        log("radio: request $request failed: $it")
                        Reply(E_GENERIC_FAILURE)
                    }
                    send(output, le(0) + le(serial) + le(reply.err) + reply.data)
                    reply.after?.invoke()
                }
            }
        } catch (_: IOException) {
        } finally {
            synchronized(lock) {
                if (out === output) { out = null; calls.clear(); callGen++; dataActive = false }
            }
            log("radio: Gecko disconnected from the modem")
        }
    }

    fun shutdown() {
        scheduler.shutdownNow()
    }

    // ----------------------------------------------------------------------------------------------- host controls

    /** Incoming call from [number]; false when the radio is off, the SIM cannot take calls or Gecko is not connected. */
    fun ring(number: String): Boolean = synchronized(lock) {
        val dial = number.filter { it.isDigit() || it == '+' }.ifEmpty { "0" }
        val o = out ?: return false
        if (!radioOn || sim != SimState.READY) return false
        if (calls.size >= MAX_CALLS || calls.any { it.state == CALL_INCOMING || it.state == CALL_WAITING }) return false
        // a call while another one is up is a waiting call: the guest's call-waiting UI takes it
        val state = if (calls.isEmpty()) CALL_INCOMING else CALL_WAITING
        calls += Call(nextIndex(), state, dial, incoming = true)
        log("radio: incoming call from $dial" + if (state == CALL_WAITING) " (waiting)" else "")
        send(o, unsol(UNSOL_RESPONSE_CALL_STATE_CHANGED, EMPTY))
        send(o, unsol(UNSOL_CALL_RING, EMPTY))
        true
    }

    /** The other side ends the call: a ringing call becomes a missed call, an active one ends. False when there is none. */
    fun remoteHangUp(): Boolean = synchronized(lock) {
        val o = out ?: return false
        if (calls.isEmpty()) return false
        // the call that rings, else the last one that was set up
        val c = calls.firstOrNull { it.state == CALL_INCOMING || it.state == CALL_WAITING } ?: calls.last()
        calls.remove(c)
        callGen++
        log("radio: ${c.number} ended the call")
        send(o, unsol(UNSOL_RESPONSE_CALL_STATE_CHANGED, EMPTY))
        true
    }

    val hasCall: Boolean get() = synchronized(lock) { calls.isNotEmpty() }

    /**
     * Short message from [from] (a number or a sender name): one PDU per part, a long text is sent as a concatenated message.
     * False when the radio is off, the SIM cannot receive or Gecko is not connected.
     */
    fun deliverSms(from: String, body: String, nowMillis: Long = System.currentTimeMillis()): Boolean = synchronized(lock) {
        val o = out ?: return false
        if (!radioOn || sim != SimState.READY) return false
        val pdus = SmsPdu.deliver(from, body, nowMillis, nextConcatRef()) ?: return false
        log("radio: message from ${from.trim()} (${body.length} characters, ${pdus.size} part${if (pdus.size == 1) "" else "s"})")
        for (p in pdus) send(o, unsol(UNSOL_RESPONSE_NEW_SMS, str(p)))
        true
    }

    /** Puts the card in another state, as if it had been taken out, put in or locked. Gecko is told and asks for the status again. */
    fun setSimState(next: SimState) = synchronized(lock) {
        if (sim == next) return@synchronized
        sim = next
        pinTries = MAX_PIN_TRIES
        pukTries = if (next == SimState.PUK_REQUIRED) pukTries else MAX_PUK_TRIES
        if (next == SimState.PIN_REQUIRED) pinEnabled = true
        if (next != SimState.READY) { calls.clear(); callGen++; dataActive = false }
        log("radio: SIM card " + next.name.lowercase().replace('_', ' '))
        val o = out ?: return@synchronized
        send(o, unsol(UNSOL_RESPONSE_SIM_STATUS_CHANGED, EMPTY))
        send(o, unsol(UNSOL_RESPONSE_CALL_STATE_CHANGED, EMPTY))
        send(o, unsol(UNSOL_RESPONSE_VOICE_NETWORK_STATE_CHANGED, EMPTY))
    }

    /** Signal level in ASU (0..31, 99 = unknown); Gecko gets it as an unsolicited signal strength. */
    fun setSignal(level: Int) = synchronized(lock) {
        asu = level.coerceIn(0, 31)
        val o = out ?: return@synchronized
        if (radioOn) send(o, unsol(UNSOL_SIGNAL_STRENGTH, signalParcel()))
    }

    val signal: Int get() = synchronized(lock) { asu }

    /** Radio technology of the network (TECH_*); Gecko re-reads the registration. */
    fun setTechnology(t: Int) = synchronized(lock) {
        hostTech = t
        networkChanged()
    }

    private fun networkChanged() {
        val o = out ?: return
        send(o, unsol(UNSOL_RESPONSE_VOICE_NETWORK_STATE_CHANGED, EMPTY))
    }

    // ------------------------------------------------------------------------------------------------------- state

    private fun radioStateValue() = if (radioOn) RADIO_STATE_ON else RADIO_STATE_OFF

    private fun effectiveTech(): Int = when {
        preferredType == PREFERRED_GSM_ONLY && hostTech >= TECH_UMTS -> TECH_EDGE
        preferredType == PREFERRED_WCDMA_ONLY && hostTech < TECH_UMTS -> TECH_UMTS
        else -> hostTech
    }

    /** the network is there: radio on, a card that has been unlocked */
    private val attached: Boolean get() = radioOn && sim == SimState.READY

    /** RIL_REGISTRATION_STATE: 1 home network; 10 not registered but emergency calls possible (no card, card locked); 0 not registered */
    private fun regState(): Int = when {
        !radioOn -> 0
        sim == SimState.READY -> 1
        else -> 10
    }

    private fun nextIndex(): Int {
        var i = 1
        while (calls.any { it.index == i }) i++
        return i
    }

    private fun nextConcatRef(): Int { concatRef = (concatRef + 1) and 0xff; return concatRef }

    // -------------------------------------------------------------------------------------------------- requests

    private class Reply(val err: Int, val data: ByteArray = EMPTY, val after: (() -> Unit)? = null)

    /** parcel reader for request data: ints, strings (length, UTF-16, terminator, padding to 4), lists */
    private class Req(val b: ByteBuffer) {
        fun int(): Int = b.getInt()
        fun str(): String? {
            val n = b.getInt()
            if (n < 0) return null
            val s = StringBuilder(n)
            repeat(n) { s.append(b.getChar()) }
            b.getChar()                      // terminator
            if (n % 2 == 0) b.getChar()      // padding to a multiple of 4 bytes
            return s.toString()
        }
        fun strs(): List<String?> = List(int().coerceIn(0, 64)) { str() }
        fun ints(): IntArray = IntArray(int().coerceIn(0, 64)) { int() }
    }

    private fun ok(data: ByteArray = EMPTY, after: (() -> Unit)? = null) = Reply(E_SUCCESS, data, after)

    private fun handle(request: Int, a: Req): Reply = when (request) {
        REQ_GET_SIM_STATUS -> ok(simStatus())
        REQ_ENTER_SIM_PIN -> enterPin(a)
        REQ_ENTER_SIM_PUK -> enterPuk(a)
        REQ_ENTER_SIM_PIN2, REQ_ENTER_SIM_PUK2 -> ok(ints(MAX_PIN_TRIES))
        REQ_CHANGE_SIM_PIN -> changePin(a)
        REQ_CHANGE_SIM_PIN2 -> ok(ints(MAX_PIN_TRIES))
        REQ_GET_CURRENT_CALLS -> ok(callList())
        REQ_DIAL, REQ_DIAL_EMERGENCY_CALL -> dial(a)
        REQ_GET_IMSI -> if (sim == SimState.READY) ok(str(id.imsi)) else Reply(E_GENERIC_FAILURE)
        REQ_HANGUP -> hangUp(a.int().let { a.int() })
        REQ_HANGUP_WAITING_OR_BACKGROUND -> hangUpWaitingOrBackground()
        REQ_HANGUP_FOREGROUND_RESUME_BACKGROUND -> hangUpForeground()
        REQ_SWITCH_WAITING_OR_HOLDING_AND_ACTIVE -> switchCalls()
        REQ_CONFERENCE -> conference()
        REQ_UDUB -> rejectIncoming()
        REQ_LAST_CALL_FAIL_CAUSE -> ok(ints(16))   // normal call clearing
        REQ_SIGNAL_STRENGTH -> ok(signalParcel())
        REQ_VOICE_REGISTRATION_STATE -> ok(registration(data = false))
        REQ_DATA_REGISTRATION_STATE -> ok(registration(data = true))
        REQ_OPERATOR -> ok(if (attached) strs(id.operator, id.operator.take(8), operatorNumeric) else nullStrs(3))
        REQ_RADIO_POWER -> radioPower(a)
        REQ_DTMF, REQ_DTMF_START, REQ_DTMF_STOP, REQ_SET_MUTE -> ok()
        REQ_GET_MUTE -> ok(ints(0))
        REQ_SEND_SMS, REQ_SEND_SMS_EXPECT_MORE -> sendSms(a)
        REQ_SETUP_DATA_CALL -> setupDataCall()
        REQ_DEACTIVATE_DATA_CALL -> deactivateDataCall()
        REQ_DATA_CALL_LIST -> ok(dataCallList())
        REQ_LAST_DATA_CALL_FAIL_CAUSE -> ok(ints(0))
        REQ_SIM_IO -> simIo(a)
        REQ_SEND_USSD -> sendUssd(a)
        REQ_CANCEL_USSD -> ok()
        REQ_GET_CLIR -> ok(ints(0, 4))
        REQ_SET_CLIR -> ok()
        REQ_QUERY_CALL_FORWARD_STATUS -> ok(le(0))
        REQ_SET_CALL_FORWARD -> ok()
        REQ_QUERY_CALL_WAITING -> ok(ints(1, 1))
        REQ_SET_CALL_WAITING -> ok()
        REQ_QUERY_CLIP -> ok(ints(1))
        REQ_SMS_ACKNOWLEDGE, REQ_ACKNOWLEDGE_INCOMING_GSM_SMS_WITH_PDU -> ok()
        REQ_GET_IMEI -> ok(str(id.imei))
        REQ_GET_IMEISV -> ok(str(id.imeisv))
        REQ_ANSWER -> answer()
        REQ_QUERY_FACILITY_LOCK -> queryFacilityLock(a)
        REQ_SET_FACILITY_LOCK -> setFacilityLock(a)
        REQ_CHANGE_BARRING_PASSWORD -> ok()
        REQ_QUERY_NETWORK_SELECTION_MODE -> ok(ints(0))
        REQ_SET_NETWORK_SELECTION_AUTOMATIC, REQ_SET_NETWORK_SELECTION_MANUAL -> ok()
        REQ_QUERY_AVAILABLE_NETWORKS -> ok(availableNetworks())
        REQ_BASEBAND_VERSION -> ok(str(id.baseband))
        REQ_SCREEN_STATE, REQ_SET_SUPP_SVC_NOTIFICATION, REQ_SET_LOCATION_UPDATES, REQ_SET_BAND_MODE, REQ_SET_TTY_MODE,
        REQ_REPORT_SMS_MEMORY_STATUS, REQ_REPORT_STK_SERVICE_IS_RUNNING, REQ_GSM_SET_BROADCAST_SMS_CONFIG,
        REQ_GSM_SMS_BROADCAST_ACTIVATION, REQ_SET_SMSC_ADDRESS, REQ_DELETE_SMS_ON_SIM, REQ_STK_SET_PROFILE,
        REQ_STK_SEND_TERMINAL_RESPONSE, REQ_RESET_RADIO, REQ_EXIT_EMERGENCY_CALLBACK_MODE -> ok()
        REQ_GET_SMSC_ADDRESS -> ok(str(SMSC))
        REQ_SET_PREFERRED_NETWORK_TYPE -> setPreferredNetwork(a)
        REQ_GET_PREFERRED_NETWORK_TYPE -> ok(ints(preferredType))
        REQ_GET_NEIGHBORING_CELL_IDS -> ok(le(0))
        REQ_VOICE_RADIO_TECH, REQ_VOICE_RADIO_TECH_V28 -> ok(ints(effectiveTech()))
        REQ_GET_UNLOCK_RETRY_COUNT -> unlockRetryCount(a)
        REQ_DEVICE_IDENTITY -> ok(strs(id.imei, id.imeisv, "", ""))
        REQ_QUERY_TTY_MODE -> ok(ints(0))
        else -> {
            if (unsupportedSeen.add(request)) log("radio: request $request is not supported")
            Reply(E_REQUEST_NOT_SUPPORTED)
        }
    }

    private fun radioPower(a: Req): Reply {
        val on = runCatching { a.ints().firstOrNull() ?: 1 }.getOrDefault(1) != 0
        return ok {
            val o = out
            if (on == radioOn) return@ok
            radioOn = on
            if (!on) { calls.clear(); callGen++; dataActive = false }
            if (o != null) {
                send(o, unsol(UNSOL_RADIO_STATE_CHANGED, le(radioStateValue())))
                if (on) send(o, unsol(UNSOL_RESPONSE_VOICE_NETWORK_STATE_CHANGED, EMPTY))
                else send(o, unsol(UNSOL_RESPONSE_CALL_STATE_CHANGED, EMPTY))
            }
            log("radio: power " + if (on) "on" else "off")
        }
    }

    // ---- SIM

    private fun simStatus(): ByteArray {
        val b = ByteArrayOutputStream()
        fun w(v: Int) = b.write(le(v))
        if (sim == SimState.ABSENT) {
            w(CARDSTATE_ABSENT); w(PINSTATE_UNKNOWN)
            w(-1); w(-1); w(-1)           // no GSM/UMTS, CDMA or IMS application
            w(0)                          // no applications
            return b.toByteArray()
        }
        val appState: Int
        val pinState: Int
        when (sim) {
            SimState.PIN_REQUIRED -> { appState = APPSTATE_PIN; pinState = PINSTATE_ENABLED_NOT_VERIFIED }
            SimState.PUK_REQUIRED -> { appState = APPSTATE_PUK; pinState = if (pukTries > 0) PINSTATE_ENABLED_BLOCKED else PINSTATE_ENABLED_PERM_BLOCKED }
            else -> { appState = APPSTATE_READY; pinState = if (pinEnabled) PINSTATE_ENABLED_VERIFIED else PINSTATE_DISABLED }
        }
        w(CARDSTATE_PRESENT); w(pinState)
        w(0); w(-1); w(-1)                // the USIM is the GSM/UMTS subscription
        w(1)
        w(APPTYPE_USIM); w(appState); w(0)
        b.write(str(null)); b.write(str(null))   // aid, label
        w(0); w(pinState); w(PINSTATE_UNKNOWN)   // pin1 replaced, pin1 state, pin2 state
        if (quirks.simAppStateExtraFields) repeat(4) { w(0) }
        return b.toByteArray()
    }

    /** unlocked card: PIN accepted, the lock (if it was only asked for at start) stays */
    private fun unlocked() {
        sim = SimState.READY
        pinTries = MAX_PIN_TRIES
        log("radio: SIM card unlocked")
        out?.let {
            send(it, unsol(UNSOL_RESPONSE_SIM_STATUS_CHANGED, EMPTY))
            send(it, unsol(UNSOL_RESPONSE_VOICE_NETWORK_STATE_CHANGED, EMPTY))
        }
    }

    /** a wrong PIN: the tries left go back with the error; the last one blocks the card until the PUK is entered */
    private fun wrongPin(): Reply {
        pinTries = (pinTries - 1).coerceAtLeast(0)
        val left = pinTries
        val blocked = left == 0 && sim != SimState.PUK_REQUIRED
        if (blocked) { sim = SimState.PUK_REQUIRED; log("radio: SIM card blocked, PUK required") }
        return Reply(E_PASSWORD_INCORRECT, ints(left), if (blocked) ({
            out?.let { send(it, unsol(UNSOL_RESPONSE_SIM_STATUS_CHANGED, EMPTY)) }
        }) else null)
    }

    /** REQUEST_ENTER_SIM_PIN: strings (pin, aid) */
    private fun enterPin(a: Req): Reply {
        if (sim == SimState.ABSENT) return Reply(E_GENERIC_FAILURE)
        if (sim == SimState.PUK_REQUIRED) return Reply(E_PASSWORD_INCORRECT, ints(0))
        val pin = a.strs().firstOrNull().orEmpty()
        if (sim == SimState.READY) return ok(ints(pinTries))            // not asked for: nothing to do
        if (pin != currentPin) return wrongPin()
        return ok(ints(MAX_PIN_TRIES), after = { unlocked() })
    }

    /** REQUEST_ENTER_SIM_PUK: strings (puk, new pin, aid) */
    private fun enterPuk(a: Req): Reply {
        if (sim == SimState.ABSENT) return Reply(E_GENERIC_FAILURE)
        val s = a.strs()
        val puk = s.getOrNull(0).orEmpty()
        val newPin = s.getOrNull(1).orEmpty()
        if (pukTries == 0) return Reply(E_PASSWORD_INCORRECT, ints(0))
        if (puk != id.puk) {
            pukTries--
            if (pukTries == 0) log("radio: SIM card permanently blocked")
            return Reply(E_PASSWORD_INCORRECT, ints(pukTries))
        }
        if (newPin.length !in 4..8 || !newPin.all { it.isDigit() }) return Reply(E_GENERIC_FAILURE)
        pinEnabled = true
        pukTries = MAX_PUK_TRIES
        currentPin = newPin
        return ok(ints(MAX_PUK_TRIES), after = { unlocked() })
    }

    /** REQUEST_CHANGE_SIM_PIN: strings (old pin, new pin, aid) */
    private fun changePin(a: Req): Reply {
        if (sim != SimState.READY) return Reply(E_GENERIC_FAILURE)
        val s = a.strs()
        if (s.getOrNull(0).orEmpty() != currentPin) return wrongPin()
        val newPin = s.getOrNull(1).orEmpty()
        if (newPin.length !in 4..8 || !newPin.all { it.isDigit() }) return Reply(E_GENERIC_FAILURE)
        currentPin = newPin
        pinTries = MAX_PIN_TRIES
        return ok(ints(MAX_PIN_TRIES))
    }

    /** REQUEST_GET_UNLOCK_RETRY_COUNT (Gecko 1.3 and later, `ro.moz.ril.query_icc_count`): strings (what to count: pin, pin2, puk, puk2) -> tries left */
    private fun unlockRetryCount(a: Req): Reply = ok(ints(when (a.strs().firstOrNull()?.lowercase()) {
        "pin" -> pinTries
        "puk" -> pukTries
        "pin2" -> MAX_PIN_TRIES
        else -> MAX_PUK_TRIES
    }))

    /** REQUEST_QUERY_FACILITY_LOCK: strings (facility, password, service class, aid); "SC" is the PIN lock */
    private fun queryFacilityLock(a: Req): Reply {
        val facility = a.strs().firstOrNull()
        return ok(ints(if (facility == FACILITY_SIM && pinEnabled) 1 else 0))
    }

    /** REQUEST_SET_FACILITY_LOCK: strings (facility, "1" lock / "0" unlock, password, service class, aid) */
    private fun setFacilityLock(a: Req): Reply {
        val s = a.strs()
        if (s.getOrNull(0) != FACILITY_SIM) return ok(ints(MAX_PIN_TRIES))   // call barring and the like: accepted, nothing behind it
        if (sim != SimState.READY) return Reply(E_GENERIC_FAILURE)
        if (s.getOrNull(2).orEmpty() != currentPin) return wrongPin()
        pinEnabled = s.getOrNull(1) == "1"
        pinTries = MAX_PIN_TRIES
        log("radio: SIM PIN lock " + if (pinEnabled) "on" else "off")
        return ok(ints(MAX_PIN_TRIES))
    }

    private fun simIo(a: Req): Reply {
        if (sim != SimState.READY) return Reply(E_GENERIC_FAILURE)
        val r = LegacySimIo.handle(a.b, simFiles)
        return ok(le(r.sw1) + le(r.sw2) + str(r.hex))
    }

    // ---- network

    private fun registration(data: Boolean): ByteArray {
        val rs = regState()
        val t = if (rs == 1) effectiveTech().toString() else "0"
        // state, location area, cell id, radio technology, then fields the worker ignores (the data call limit is the sixth for data)
        return if (data) strs(if (rs == 1) "1" else "0", "0001", "00000001", t, "0", "1")
        else strs(rs.toString(), "0001", "00000001", t)
    }

    /** RIL_SignalStrength: plain ints, no count in front (Gecko reads them one after the other): GSM signal and bit error rate, CDMA (2), EV-DO (3), LTE (5) */
    private fun signalParcel(): ByteArray {
        val gsm = if (attached) asu else 99
        return intArrayOf(gsm, 99, -1, -1, -1, -1, -1, 99, -1, -1, -1, -1).fold(EMPTY) { acc, x -> acc + le(x) }
    }

    private fun availableNetworks(): ByteArray {
        val other = "Other Net"
        return strs(id.operator, id.operator.take(8), operatorNumeric, "current", other, other.take(8), "00101", "available")
    }

    private fun setPreferredNetwork(a: Req): Reply {
        val type = a.ints().firstOrNull() ?: PREFERRED_GSM_WCDMA_AUTO
        return ok(after = {
            val before = effectiveTech()
            preferredType = type
            log("radio: preferred network type $type")
            if (before != effectiveTech()) networkChanged()
        })
    }

    private fun sendUssd(a: Req): Reply {
        val code = a.str().orEmpty()
        return ok(after = {
            val o = out
            if (o != null) scheduler.schedule({
                synchronized(lock) {
                    // 0: no further action required; the text a network shows
                    out?.let { send(it, unsol(UNSOL_ON_USSD, strs("0", "AEmulator: $code is not available in the emulator"))) }
                }
            }, 300, TimeUnit.MILLISECONDS)
        })
    }

    // ---- data

    private fun setupDataCall(): Reply {
        if (!attached) return Reply(E_GENERIC_FAILURE)
        dataActive = true
        return ok(dataCallStruct(), after = { out?.let { send(it, unsol(UNSOL_DATA_CALL_LIST_CHANGED, dataCallStruct())) } })
    }

    private fun deactivateDataCall(): Reply {
        dataActive = false
        return ok(after = { out?.let { send(it, unsol(UNSOL_DATA_CALL_LIST_CHANGED, dataCallList())) } })
    }

    private fun dataCallList(): ByteArray = if (dataActive) dataCallStruct() else le(RIL_VERSION) + le(0)

    private fun dataCallStruct(): ByteArray {
        val b = ByteArrayOutputStream()
        b.write(le(RIL_VERSION)); b.write(le(1))
        b.write(le(0)); b.write(le(-1))                    // status "no error", no retry
        b.write(le(1)); b.write(le(2))                     // cid, active (link up)
        b.write(str("IP")); b.write(str(DATA_IFACE)); b.write(str("10.0.2.15/24"))
        b.write(str("8.8.8.8 1.1.1.1")); b.write(str("10.0.2.2"))
        return b.toByteArray()
    }

    // ---- calls

    private fun callList(): ByteArray {
        val b = ByteArrayOutputStream()
        b.write(le(calls.size))
        for ((i, c) in calls.withIndex()) {
            if (quirks.extraIntSecondCall && i > 0) b.write(le(0))
            b.write(le(c.state)); b.write(le(c.index))
            b.write(le(if (c.number.startsWith("+")) 145 else 129))   // type of address: international / unknown
            b.write(le(if (c.multiparty) 1 else 0))
            b.write(le(if (c.incoming) 1 else 0))
            b.write(le(0))                                           // alternate line service
            b.write(le(1))                                           // voice
            b.write(le(0))                                           // no voice privacy
            if (quirks.callstateExtraInt) b.write(le(0))
            b.write(str(c.number)); b.write(le(0))                   // number, presentation allowed
            b.write(str(null)); b.write(le(2))                       // no name, presentation unknown
            b.write(le(0))                                           // no user-to-user info
        }
        return b.toByteArray()
    }

    private fun callsChanged() { out?.let { send(it, unsol(UNSOL_RESPONSE_CALL_STATE_CHANGED, EMPTY)) } }

    private fun isEmergency(n: String) = n in EMERGENCY_NUMBERS

    private fun dial(a: Req): Reply {
        val raw = a.str().orEmpty()
        val number = raw.filter { it.isDigit() || it in "+*#" }.ifEmpty { "0" }
        if (!radioOn) return Reply(E_RADIO_NOT_AVAILABLE)
        if (sim != SimState.READY && !isEmergency(number)) return Reply(E_GENERIC_FAILURE)
        if (calls.size >= MAX_CALLS || calls.any { it.state == CALL_DIALING || it.state == CALL_ALERTING }) return Reply(E_GENERIC_FAILURE)
        // dialing while another call is up puts that one on hold
        calls.filter { it.state == CALL_ACTIVE }.forEach { it.state = CALL_HOLDING }
        val c = Call(nextIndex(), CALL_DIALING, number, incoming = false)
        calls += c
        val gen = ++callGen
        log("radio: dialing $number")
        return ok(after = {
            callsChanged()
            // no network behind it: "answered" after a few seconds, like the SDK emulator's reference RIL
            for ((delay, state) in listOf(1000L to CALL_ALERTING, 3000L to CALL_ACTIVE)) {
                scheduler.schedule({
                    synchronized(lock) {
                        if (callGen == gen && calls.contains(c)) { c.state = state; callsChanged() }
                    }
                }, delay, TimeUnit.MILLISECONDS)
            }
        })
    }

    private fun answer(): Reply {
        val c = calls.firstOrNull { it.state == CALL_INCOMING } ?: return Reply(E_GENERIC_FAILURE)
        c.state = CALL_ACTIVE
        return ok(after = ::callsChanged)
    }

    private fun hangUp(index: Int): Reply {
        calls.removeAll { it.index == index }
        callGen++
        return ok(after = ::callsChanged)
    }

    private fun rejectIncoming(): Reply {
        calls.removeAll { it.state == CALL_INCOMING || it.state == CALL_WAITING }
        callGen++
        return ok(after = ::callsChanged)
    }

    private fun hangUpWaitingOrBackground(): Reply {
        val waiting = calls.filter { it.state == CALL_INCOMING || it.state == CALL_WAITING }
        if (waiting.isNotEmpty()) calls.removeAll(waiting.toSet()) else calls.removeAll { it.state == CALL_HOLDING }
        callGen++
        return ok(after = ::callsChanged)
    }

    private fun hangUpForeground(): Reply {
        calls.removeAll { it.state == CALL_ACTIVE || it.state == CALL_DIALING || it.state == CALL_ALERTING }
        callGen++
        // what is waiting or held takes its place
        (calls.firstOrNull { it.state == CALL_WAITING } ?: calls.firstOrNull { it.state == CALL_HOLDING })?.state = CALL_ACTIVE
        return ok(after = ::callsChanged)
    }

    private fun switchCalls(): Reply {
        val waiting = calls.firstOrNull { it.state == CALL_WAITING }
        val active = calls.filter { it.state == CALL_ACTIVE }
        val held = calls.filter { it.state == CALL_HOLDING }
        if (waiting != null) {
            active.forEach { it.state = CALL_HOLDING }
            waiting.state = CALL_ACTIVE
        } else {
            active.forEach { it.state = CALL_HOLDING }
            held.forEach { it.state = CALL_ACTIVE }
        }
        return ok(after = ::callsChanged)
    }

    private fun conference(): Reply {
        val joined = calls.filter { it.state == CALL_ACTIVE || it.state == CALL_HOLDING }
        if (joined.size < 2) return Reply(E_GENERIC_FAILURE)
        joined.forEach { it.state = CALL_ACTIVE; it.multiparty = true }
        return ok(after = ::callsChanged)
    }

    // ---- messages

    private fun sendSms(a: Req): Reply {
        // strings: (service centre, PDU)
        val pdu = a.strs().getOrNull(1).orEmpty()
        if (!attached) return Reply(E_SMS_SEND_FAIL_RETRY)
        val sent = SmsPdu.parseSubmit(pdu)
        val ref = smsRef++ and 0xff
        if (sent == null) log("radio: could not read the PDU of a message the guest sent: $pdu")
        log("radio: message sent to ${sent?.first ?: "?"}")
        onSmsSent?.let { cb -> runCatching { cb(sent?.first.orEmpty(), sent?.second.orEmpty()) } }
        return ok(le(ref) + str(null) + le(-1))        // message reference, no acknowledgement PDU, no error code
    }

    // -------------------------------------------------------------------------------------------------- parcels

    private fun unsol(code: Int, data: ByteArray) = le(1) + le(code) + data

    private fun send(o: OutputStream, payload: ByteArray) {
        synchronized(writeLock) {
            try {
                o.write(ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(payload.size).array())
                o.write(payload)
                o.flush()
            } catch (_: IOException) {
            }
        }
    }

    companion object {
        const val DEFAULT_PIN = "1234"
        const val DEFAULT_PUK = "12345678"
        const val MAX_PIN_TRIES = 3
        const val MAX_PUK_TRIES = 10

        /** RIL radio technologies, the values of NetworkType */
        const val TECH_GPRS = 1
        const val TECH_EDGE = 2
        const val TECH_UMTS = 3
        const val TECH_HSDPA = 9
        const val TECH_HSPA = 11

        /** what rild reports in RIL_UNSOL_RIL_CONNECTED: Gecko takes the parcel layouts of an ICS-or-later RIL from 5 on */
        private const val RIL_VERSION = 6
        private const val SMSC = "+10000000000"
        private const val DATA_IFACE = "rmnet0"
        private const val FACILITY_SIM = "SC"
        private const val MAX_CALLS = 3
        private val EMERGENCY_NUMBERS = setOf("112", "911", "000", "08", "110", "999", "118", "119", "120", "122")
        private val EMPTY = ByteArray(0)

        private const val E_SUCCESS = 0
        private const val E_RADIO_NOT_AVAILABLE = 1
        private const val E_GENERIC_FAILURE = 2
        private const val E_PASSWORD_INCORRECT = 3
        private const val E_REQUEST_NOT_SUPPORTED = 6
        private const val E_SMS_SEND_FAIL_RETRY = 10

        private const val RADIO_STATE_OFF = 0
        private const val RADIO_STATE_ON = 10

        private const val CARDSTATE_ABSENT = 0
        private const val CARDSTATE_PRESENT = 1
        private const val PINSTATE_UNKNOWN = 0
        private const val PINSTATE_ENABLED_NOT_VERIFIED = 1
        private const val PINSTATE_ENABLED_VERIFIED = 2
        private const val PINSTATE_DISABLED = 3
        private const val PINSTATE_ENABLED_BLOCKED = 4
        private const val PINSTATE_ENABLED_PERM_BLOCKED = 5
        private const val APPTYPE_USIM = 2
        private const val APPSTATE_PIN = 2
        private const val APPSTATE_PUK = 3
        private const val APPSTATE_READY = 5

        private const val PREFERRED_GSM_WCDMA_AUTO = 0
        private const val PREFERRED_GSM_ONLY = 1
        private const val PREFERRED_WCDMA_ONLY = 2

        private const val CALL_ACTIVE = 0
        private const val CALL_HOLDING = 1
        private const val CALL_DIALING = 2
        private const val CALL_ALERTING = 3
        private const val CALL_INCOMING = 4
        private const val CALL_WAITING = 5

        private const val UNSOL_RADIO_STATE_CHANGED = 1000
        private const val UNSOL_RESPONSE_CALL_STATE_CHANGED = 1001
        private const val UNSOL_RESPONSE_VOICE_NETWORK_STATE_CHANGED = 1002
        private const val UNSOL_RESPONSE_NEW_SMS = 1003
        private const val UNSOL_ON_USSD = 1006
        private const val UNSOL_SIGNAL_STRENGTH = 1009
        private const val UNSOL_DATA_CALL_LIST_CHANGED = 1010
        private const val UNSOL_CALL_RING = 1018
        private const val UNSOL_RESPONSE_SIM_STATUS_CHANGED = 1019
        private const val UNSOL_RIL_CONNECTED = 1034

        private const val REQ_GET_SIM_STATUS = 1
        private const val REQ_ENTER_SIM_PIN = 2
        private const val REQ_ENTER_SIM_PUK = 3
        private const val REQ_ENTER_SIM_PIN2 = 4
        private const val REQ_ENTER_SIM_PUK2 = 5
        private const val REQ_CHANGE_SIM_PIN = 6
        private const val REQ_CHANGE_SIM_PIN2 = 7
        private const val REQ_GET_CURRENT_CALLS = 9
        private const val REQ_DIAL = 10
        private const val REQ_GET_IMSI = 11
        private const val REQ_HANGUP = 12
        private const val REQ_HANGUP_WAITING_OR_BACKGROUND = 13
        private const val REQ_HANGUP_FOREGROUND_RESUME_BACKGROUND = 14
        private const val REQ_SWITCH_WAITING_OR_HOLDING_AND_ACTIVE = 15
        private const val REQ_CONFERENCE = 16
        private const val REQ_UDUB = 17
        private const val REQ_LAST_CALL_FAIL_CAUSE = 18
        private const val REQ_SIGNAL_STRENGTH = 19
        private const val REQ_VOICE_REGISTRATION_STATE = 20
        private const val REQ_DATA_REGISTRATION_STATE = 21
        private const val REQ_OPERATOR = 22
        private const val REQ_RADIO_POWER = 23
        private const val REQ_DTMF = 24
        private const val REQ_SEND_SMS = 25
        private const val REQ_SEND_SMS_EXPECT_MORE = 26
        private const val REQ_SETUP_DATA_CALL = 27
        private const val REQ_SIM_IO = 28
        private const val REQ_SEND_USSD = 29
        private const val REQ_CANCEL_USSD = 30
        private const val REQ_GET_CLIR = 31
        private const val REQ_SET_CLIR = 32
        private const val REQ_QUERY_CALL_FORWARD_STATUS = 33
        private const val REQ_SET_CALL_FORWARD = 34
        private const val REQ_QUERY_CALL_WAITING = 35
        private const val REQ_SET_CALL_WAITING = 36
        private const val REQ_SMS_ACKNOWLEDGE = 37
        private const val REQ_GET_IMEI = 38
        private const val REQ_GET_IMEISV = 39
        private const val REQ_ANSWER = 40
        private const val REQ_DEACTIVATE_DATA_CALL = 41
        private const val REQ_QUERY_FACILITY_LOCK = 42
        private const val REQ_SET_FACILITY_LOCK = 43
        private const val REQ_CHANGE_BARRING_PASSWORD = 44
        private const val REQ_QUERY_NETWORK_SELECTION_MODE = 45
        private const val REQ_SET_NETWORK_SELECTION_AUTOMATIC = 46
        private const val REQ_SET_NETWORK_SELECTION_MANUAL = 47
        private const val REQ_QUERY_AVAILABLE_NETWORKS = 48
        private const val REQ_DTMF_START = 49
        private const val REQ_DTMF_STOP = 50
        private const val REQ_BASEBAND_VERSION = 51
        private const val REQ_SET_MUTE = 53
        private const val REQ_GET_MUTE = 54
        private const val REQ_QUERY_CLIP = 55
        private const val REQ_LAST_DATA_CALL_FAIL_CAUSE = 56
        private const val REQ_DATA_CALL_LIST = 57
        private const val REQ_RESET_RADIO = 58
        private const val REQ_SCREEN_STATE = 61
        private const val REQ_SET_SUPP_SVC_NOTIFICATION = 62
        private const val REQ_DELETE_SMS_ON_SIM = 64
        private const val REQ_SET_BAND_MODE = 65
        private const val REQ_STK_SET_PROFILE = 68
        private const val REQ_STK_SEND_TERMINAL_RESPONSE = 70
        private const val REQ_SET_PREFERRED_NETWORK_TYPE = 73
        private const val REQ_GET_PREFERRED_NETWORK_TYPE = 74
        private const val REQ_GET_NEIGHBORING_CELL_IDS = 75
        private const val REQ_SET_LOCATION_UPDATES = 76
        private const val REQ_SET_TTY_MODE = 80
        private const val REQ_QUERY_TTY_MODE = 81
        private const val REQ_GSM_SET_BROADCAST_SMS_CONFIG = 90
        private const val REQ_GSM_SMS_BROADCAST_ACTIVATION = 91
        private const val REQ_DEVICE_IDENTITY = 98
        private const val REQ_EXIT_EMERGENCY_CALLBACK_MODE = 99
        private const val REQ_GET_SMSC_ADDRESS = 100
        private const val REQ_SET_SMSC_ADDRESS = 101
        private const val REQ_REPORT_SMS_MEMORY_STATUS = 102
        private const val REQ_REPORT_STK_SERVICE_IS_RUNNING = 103
        private const val REQ_VOICE_RADIO_TECH = 105
        private const val REQ_ACKNOWLEDGE_INCOMING_GSM_SMS_WITH_PDU = 106
        /** voice radio technology moved from 105 (Gecko 1.0-1.2, whose ril_consts still name it so) to AOSP's 108 */
        private const val REQ_VOICE_RADIO_TECH_V28 = 108
        private const val REQ_GET_UNLOCK_RETRY_COUNT = 150
        private const val REQ_DIAL_EMERGENCY_CALL = 10016

        private fun le(v: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array()
        private fun ints(vararg v: Int): ByteArray = le(v.size) + v.fold(EMPTY) { acc, x -> acc + le(x) }
        private fun strs(vararg v: String): ByteArray = le(v.size) + v.fold(EMPTY) { acc, x -> acc + str(x) }
        private fun nullStrs(n: Int): ByteArray = le(n) + (1..n).fold(EMPTY) { acc, _ -> acc + str(null) }

        /** Parcel.writeString: length (-1 for null), UTF-16 with a terminator, padded to 4 bytes */
        fun str(s: String?): ByteArray {
            if (s == null) return le(-1)
            val chars = (s.length + 1) * 2
            val b = ByteBuffer.allocate(4 + (chars + 3) / 4 * 4).order(ByteOrder.LITTLE_ENDIAN)
            b.putInt(s.length)
            s.forEach { b.putChar(it) }
            return b.array()
        }
    }
}

/**
 * Short messages as the network delivers them (SMS-DELIVER, 3GPP TS 23.040) and as the phone submits them (SMS-SUBMIT):
 * GSM 7-bit with the national-language-free default alphabet and its extension table, UCS-2 for everything else, and
 * concatenated messages (UDH, 8-bit reference) for texts that do not fit one part.
 */
object SmsPdu {
    private const val ESC = 0x1b
    private const val GSM7_ALPHABET = "@£\$¥èéùìòÇ\nØø\rÅåΔ_ΦΓΛΩΠΨΣΘΞ\u001bÆæßÉ" +
        " !\"#¤%&'()*+,-./0123456789:;<=>?¡ABCDEFGHIJKLMNOPQRSTUVWXYZÄÖÑÜ§" +
        "¿abcdefghijklmnopqrstuvwxyzäöñüà"
    private val GSM7_EXTENSIONS = mapOf(
        '\u000c' to 0x0a, '^' to 0x14, '{' to 0x28, '}' to 0x29, '\\' to 0x2f,
        '[' to 0x3c, '~' to 0x3d, ']' to 0x3e, '|' to 0x40, '€' to 0x65,
    )
    private val GSM7_EXTENSION_BACK = GSM7_EXTENSIONS.entries.associate { it.value to it.key }

    private const val MAX_SEPTETS = 160
    private const val MAX_SEPTETS_UDH = 153
    private const val MAX_UCS2 = 70
    private const val MAX_UCS2_UDH = 67

    /** the septets of [s] in the default alphabet (escape pairs for the extension table), or null when a character is not in it */
    internal fun septets(s: String): IntArray? {
        val out = ArrayList<Int>(s.length)
        for (ch in s) {
            val i = GSM7_ALPHABET.indexOf(ch)
            val e = GSM7_EXTENSIONS[ch]
            when {
                i >= 0 && i != ESC -> out += i
                e != null -> { out += ESC; out += e }
                else -> return null
            }
        }
        return out.toIntArray()
    }

    /** one PDU (hex, with the empty service centre field the RIL expects) per part of a message from [from] */
    fun deliver(from: String, body: String, nowMillis: Long, ref: Int): List<String>? {
        val sender = address(from) ?: return null
        val text = body.ifEmpty { " " }
        val sept = septets(text)
        val parts = ArrayList<String>()
        val scts = timestamp(nowMillis)
        if (sept != null) {
            val chunks = splitSeptets(sept, if (sept.size <= MAX_SEPTETS) MAX_SEPTETS else MAX_SEPTETS_UDH)
            chunks.forEachIndexed { i, c ->
                val udh = if (chunks.size > 1) byteArrayOf(5, 0, 3, ref.toByte(), chunks.size.toByte(), (i + 1).toByte()) else null
                val ud = packSeptets(c, udh)
                val udl = (if (udh != null) 7 else 0) + c.size
                parts += pdu(sender, 0x00, scts, udl, ud, udh != null)
            }
        } else {
            val chars = codePoints(text)
            val per = if (chars.sumOf { it.length } <= MAX_UCS2) MAX_UCS2 else MAX_UCS2_UDH
            val chunks = splitUcs2(chars, per)
            chunks.forEachIndexed { i, c ->
                val data = c.toByteArray(Charsets.UTF_16BE)
                val udh = if (chunks.size > 1) byteArrayOf(5, 0, 3, ref.toByte(), chunks.size.toByte(), (i + 1).toByte()) else null
                val ud = (udh ?: ByteArray(0)) + data
                parts += pdu(sender, 0x08, scts, ud.size, ud, udh != null)
            }
        }
        return parts
    }

    private fun pdu(sender: String, dcs: Int, scts: String, udl: Int, ud: ByteArray, udhi: Boolean): String {
        // service centre: none; first octet: SMS-DELIVER, no more messages to send, user data header when needed
        val first = 0x04 or (if (udhi) 0x40 else 0)
        return "00" + "%02X".format(first) + sender + "00" + "%02X".format(dcs) + scts + "%02X".format(udl) + hex(ud)
    }

    /** originating address: digits (international with a leading +) or an alphanumeric name of up to 11 characters */
    private fun address(from: String): String? {
        val t = from.trim()
        val digits = t.filter { it in '0'..'9' }
        val numeric = digits.isNotEmpty() && t.all { it in '0'..'9' || it in "+-() " }
        if (numeric) {
            val d = digits.take(20)
            return "%02X".format(d.length) + (if (t.startsWith("+")) "91" else "81") + bcd(d)
        }
        val name = StringBuilder()
        val sept = ArrayList<Int>()
        for (ch in t) {
            val s = septets(ch.toString()) ?: intArrayOf(GSM7_ALPHABET.indexOf('?'))
            if (sept.size + s.size > 11) break
            s.forEach { sept += it }
            name.append(ch)
        }
        if (sept.isEmpty()) return null
        val packed = packSeptets(sept.toIntArray(), null)
        return "%02X".format((sept.size * 7 + 3) / 4) + "D0" + hex(packed)
    }

    private fun splitSeptets(s: IntArray, max: Int): List<IntArray> {
        if (s.size <= max) return listOf(s)
        val out = ArrayList<IntArray>()
        var i = 0
        while (i < s.size) {
            var end = minOf(i + max, s.size)
            if (end < s.size && s[end - 1] == ESC) end--      // an escape pair stays together
            out += s.copyOfRange(i, end)
            i = end
        }
        return out
    }

    private fun codePoints(s: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < s.length) {
            val n = if (Character.isHighSurrogate(s[i]) && i + 1 < s.length) 2 else 1
            out += s.substring(i, i + n)
            i += n
        }
        return out
    }

    private fun splitUcs2(chars: List<String>, max: Int): List<String> {
        val out = ArrayList<String>()
        val cur = StringBuilder()
        for (c in chars) {
            if (cur.length + c.length > max) { out += cur.toString(); cur.setLength(0) }
            cur.append(c)
        }
        if (cur.isNotEmpty() || out.isEmpty()) out += cur.toString()
        return out
    }

    /** septets packed LSB first; behind a user data header they start on a septet boundary (fill bits) */
    private fun packSeptets(s: IntArray, udh: ByteArray?): ByteArray {
        val headBits = (udh?.size ?: 0) * 8
        val fill = if (udh == null) 0 else (7 - headBits % 7) % 7
        val totalBits = headBits + fill + s.size * 7
        val out = ByteArray((totalBits + 7) / 8)
        udh?.copyInto(out)
        var bit = headBits + fill
        for (v in s) {
            for (k in 0 until 7) {
                if ((v shr k) and 1 != 0) out[bit / 8] = (out[bit / 8].toInt() or (1 shl (bit % 8))).toByte()
                bit++
            }
        }
        return out
    }

    private fun timestamp(nowMillis: Long): String {
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply { timeInMillis = nowMillis }
        return bcd("%02d%02d%02d%02d%02d%02d".format(c.get(Calendar.YEAR) % 100, c.get(Calendar.MONTH) + 1,
            c.get(Calendar.DAY_OF_MONTH), c.get(Calendar.HOUR_OF_DAY), c.get(Calendar.MINUTE), c.get(Calendar.SECOND))) + "00"
    }

    /** semi-octet BCD, nibbles swapped, F padded */
    internal fun bcd(d: String): String {
        val s = if (d.length % 2 == 1) d + "F" else d
        return s.chunked(2).joinToString("") { it.reversed() }
    }

    private fun hex(b: ByteArray) = b.joinToString("") { "%02X".format(it.toInt() and 0xff) }

    private fun unhex(s: String): ByteArray? =
        if (s.length % 2 != 0 || !s.all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) null
        else ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** recipient and text of an SMS-SUBMIT TPDU (hex, no service centre field) the guest sent (text empty when it is not a single GSM 7-bit or UCS-2 part's worth), or null for garbage */
    fun parseSubmit(hexPdu: String): Pair<String, String>? = runCatching {
        val d = unhex(hexPdu) ?: return null
        var p = 0
        // (REQUEST_SEND_SMS carries the service centre as a separate string: the PDU starts at the first TPDU octet)
        val first = d[p++].toInt() and 0xff
        p++                                                       // message reference
        val daLen = d[p++].toInt() and 0xff
        val toa = d[p++].toInt() and 0xff
        val daBytes = if ((toa and 0x70) == 0x50) (daLen * 7 + 7) / 8 else (daLen + 1) / 2
        val addr = d.copyOfRange(p, p + daBytes); p += daBytes
        val to = if ((toa and 0x70) == 0x50) {
            unpackSeptets(addr, 0, daLen * 4 / 7)
        } else {
            val sb = StringBuilder(if ((toa and 0x70) == 0x10) "+" else "")
            for (b in addr) { val v = b.toInt() and 0xff; sb.append(nib(v and 0xf)); sb.append(nib(v shr 4)) }
            sb.toString().take(sb.length - (if (daLen % 2 == 1) 1 else 0))
        }
        p++                                                       // protocol identifier
        val dcs = d[p++].toInt() and 0xff
        when ((first shr 3) and 3) { 2 -> p += 1; 1, 3 -> p += 7 }  // validity period
        val udl = d[p++].toInt() and 0xff
        val udhi = first and 0x40 != 0
        val hdr = if (udhi) (d[p].toInt() and 0xff) + 1 else 0
        val text = if ((dcs and 0x0c) == 0x08) {
            val n = udl - hdr
            String(d, p + hdr, n.coerceAtLeast(0), Charsets.UTF_16BE)
        } else {
            val fill = if (hdr == 0) 0 else (7 - hdr * 8 % 7) % 7
            val skip = if (hdr == 0) 0 else (hdr * 8 + fill) / 7
            unpackSeptets(d.copyOfRange(p, d.size), hdr * 8 + fill, udl - skip)
        }
        to to text
    }.getOrNull()

    private fun nib(v: Int) = if (v < 10) ('0' + v) else if (v == 0xf) ' ' else '?'

    /** [count] septets starting at bit [startBit] (a decoded escape pair is one character) */
    private fun unpackSeptets(b: ByteArray, startBit: Int, count: Int): String {
        val sb = StringBuilder()
        var bit = startBit
        var esc = false
        for (i in 0 until count) {
            var v = 0
            for (k in 0 until 7) {
                val idx = (bit + k) / 8
                if (idx < b.size && (b[idx].toInt() shr ((bit + k) % 8)) and 1 != 0) v = v or (1 shl k)
            }
            bit += 7
            if (esc) { sb.append(GSM7_EXTENSION_BACK[v] ?: ' '); esc = false }
            else if (v == ESC) esc = true
            else sb.append(GSM7_ALPHABET[v])
        }
        return sb.toString()
    }
}
