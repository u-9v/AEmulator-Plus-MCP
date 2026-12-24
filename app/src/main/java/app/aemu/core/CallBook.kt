/* Added for AEmulator Plus, 2026-12-23: several calls at once (conference calls). GPL-3.0; see LICENSE. */
package app.aemu.core

/**
 * The calls of the fake GSM modem, with the rules of the AT+CHLD call services behind the RIL requests (hold, swap,
 * merge, split, hang up). A conference is two or more legs in the same state that carry [Leg.mpty]; the guest's own
 * telephony groups them from that flag. No Android classes here.
 */
class CallBook {
    /** [index] is the modem's call number (1..7), [serial] is never reused and identifies a leg for timers */
    data class Leg(val serial: Int, val index: Int, val number: String, val state: Int, val incoming: Boolean, val mpty: Boolean = false)

    private val legs = ArrayList<Leg>()
    private var serials = 0

    @Synchronized fun list(): List<Leg> = legs.sortedBy { it.index }
    @Synchronized fun find(serial: Int): Leg? = legs.firstOrNull { it.serial == serial }
    @Synchronized fun clear() = legs.clear()

    /** a new incoming call; it is "waiting" when there already is another call. A call that still rings is replaced. */
    @Synchronized fun ring(number: String): Leg? {
        legs.removeAll { ringing(it) }
        return add(number, if (legs.isEmpty()) INCOMING else WAITING, incoming = true)
    }

    /** the phone dials: whatever is active goes on hold */
    @Synchronized fun dial(number: String): Leg? {
        move(ACTIVE, HOLDING)
        return add(number, DIALING, incoming = false)
    }

    /** dialing -> alerting -> active; false when that call has ended meanwhile */
    @Synchronized fun advance(serial: Int, state: Int): Boolean {
        val i = legs.indexOfFirst { it.serial == serial && (it.state == DIALING || it.state == ALERTING) }
        if (i < 0) return false
        legs[i] = legs[i].copy(state = state)
        return true
    }

    /** the network adds one more party to the conference that [members] are in; null when it has ended or is full */
    @Synchronized fun join(members: Collection<Int>, number: String): Leg? {
        val anchor = legs.firstOrNull { it.serial in members && (it.state == ACTIVE || it.state == HOLDING) } ?: return null
        if (legs.count { it.state == anchor.state } >= MAX_CONFERENCE) return null
        val leg = add(number, anchor.state, incoming = true) ?: return null
        for (i in legs.indices) if (legs[i].serial == anchor.serial || legs[i].serial == leg.serial) legs[i] = legs[i].copy(mpty = true)
        return find(leg.serial)
    }

    @Synchronized fun answer() {
        if (legs.none { ringing(it) }) return
        move(ACTIVE, HOLDING)
        for (i in legs.indices) if (ringing(legs[i])) legs[i] = legs[i].copy(state = ACTIVE)
    }

    /** hold the active calls and take the waiting one, or else the held ones */
    @Synchronized fun switch() {
        val waiting = legs.any { ringing(it) }
        for (i in legs.indices) {
            val l = legs[i]
            legs[i] = when {
                l.state == ACTIVE -> l.copy(state = HOLDING)
                waiting && ringing(l) -> l.copy(state = ACTIVE)
                !waiting && l.state == HOLDING -> l.copy(state = ACTIVE)
                else -> l
            }
        }
    }

    /** "Merge": the active and the held calls become one conference */
    @Synchronized fun merge() {
        if (legs.none { it.state == ACTIVE } || legs.none { it.state == HOLDING }) return
        if (legs.count { it.state == ACTIVE || it.state == HOLDING } > MAX_CONFERENCE) return
        for (i in legs.indices) if (legs[i].state == ACTIVE || legs[i].state == HOLDING) legs[i] = legs[i].copy(state = ACTIVE, mpty = true)
    }

    /** "Private call": only [index] stays active, the rest of the conference goes on hold */
    @Synchronized fun separate(index: Int) {
        if (legs.any { it.state == HOLDING } || legs.none { it.index == index && it.state == ACTIVE && it.mpty }) return
        for (i in legs.indices) {
            val l = legs[i]
            if (l.index == index) legs[i] = l.copy(mpty = false)
            else if (l.state == ACTIVE) legs[i] = l.copy(state = HOLDING)
        }
        normalize()
    }

    @Synchronized fun hangUp(index: Int) {
        legs.removeAll { it.index == index }
        normalize()
    }

    /** ends the ringing / waiting call if there is one, otherwise the held calls */
    @Synchronized fun hangUpWaitingOrHeld() {
        if (!legs.removeAll { ringing(it) }) legs.removeAll { it.state == HOLDING }
        normalize()
    }

    /** ends the foreground calls and takes the waiting call, or else the held ones */
    @Synchronized fun hangUpForeground() {
        legs.removeAll { it.state == ACTIVE || it.state == DIALING || it.state == ALERTING }
        if (legs.any { ringing(it) }) answer() else move(HOLDING, ACTIVE)
        normalize()
    }

    @Synchronized fun reject() { legs.removeAll { ringing(it) } }

    private fun ringing(l: Leg) = l.state == INCOMING || l.state == WAITING

    private fun add(number: String, state: Int, incoming: Boolean): Leg? {
        val index = (1..MAX_CALLS).firstOrNull { n -> legs.none { it.index == n } } ?: return null
        return Leg(++serials, index, number, state, incoming).also { legs.add(it) }
    }

    private fun move(from: Int, to: Int) {
        for (i in legs.indices) if (legs[i].state == from) legs[i] = legs[i].copy(state = to)
    }

    /** one party left alone is an ordinary call again */
    private fun normalize() {
        for (state in intArrayOf(ACTIVE, HOLDING)) {
            if (legs.count { it.state == state && it.mpty } >= 2) continue
            for (i in legs.indices) if (legs[i].state == state) legs[i] = legs[i].copy(mpty = false)
        }
    }

    companion object {
        /** RIL_CallState */
        const val ACTIVE = 0
        const val HOLDING = 1
        const val DIALING = 2
        const val ALERTING = 3
        const val INCOMING = 4
        const val WAITING = 5
        const val MAX_CALLS = 7
        /** parties in one GSM conference, without the phone itself */
        const val MAX_CONFERENCE = 5
    }
}
