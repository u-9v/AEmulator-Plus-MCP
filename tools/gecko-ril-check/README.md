# Gecko RIL check

Runs the **unmodified `ril_worker.js` of a Firefox OS firmware** (Gecko's own RIL code, under Node) against the app's modem
(`core/GeckoModem.kt`, under a plain JVM) and checks what Gecko makes of it: radio on/off, SIM card states (ready, absent, PIN, PUK,
wrong PIN with its retry count), ICC info (IMSI, ICCID, MSISDN, MCC/MNC), registration and operator, signal, incoming / answered / rejected /
waiting / outgoing calls, short messages in both directions (GSM 7-bit, extension table, UCS-2, concatenated, alphanumeric sender),
network selection, USSD, the preferred network type.

Needs Node 18+, a JVM and `kotlinc`. No firmware is shipped here: point it at the one you have.

```sh
# 1. Gecko's RIL code out of the firmware (system/b2g/omni.ja; unzip refuses it)
python3 unomni.py system/b2g/omni.ja /tmp/omni 'modules/(ril_|mcc_iso|cc_tz|workers/)'

# 2. the modem, with stand-ins for the three Android classes SimCard.kt names
CORE=../../app/src/main/java/app/aemu/core
kotlinc stubs/app/aemu/R.kt stubs/org/json/JSONObject.kt stubs/android/content/Context.kt \
        $CORE/GeckoModem.kt $CORE/SimCard.kt $CORE/LegacySimIo.kt Harness.kt -include-runtime -d harness.jar

# 3. the scenario: the worker's directory, then the firmware's ro.moz.ril.* properties as JSON
export HARNESS_JAR=harness.jar
node t_scenario.js /tmp/omni/modules '{"ro.moz.ril.simstate_extra_field":"true"}'                    # ZTE Open (Gecko 18.1)
OLD_GECKO=1 node t_scenario.js /tmp/omni/modules '{}'                                                # Nexus S build (Gecko 18.0a1)
GECKO28=1 node t_scenario.js /tmp/omni/modules '{"ro.moz.ril.query_icc_count":"true"}'               # Gecko 1.3 and later (28+)
```

* `t_extra.js <modules dir>` (Gecko 18 workers) prints what the worker does with the PIN lock (query, enable, disable, wrong PIN, change) and with hold,
  resume and a waiting call.
* `OLD_GECKO=1`: that Gecko has no alphanumeric sender decoding, so the sender-name case is skipped.
* `GECKO28=1`: the worker of Gecko 1.3 and later is multi-client and takes its quirks as a message, and names a few things differently
  (`setRadioEnabled`, `ussdreceived`, a missing card is `cardState: null`); the script handles both generations.
* The worker's JavaScript is run as it is, apart from rewriting SpiderMonkey's `for each (x in y)` loops and adding the old
  `Array.slice`-style generics, which V8 lacks (see `gecko.js`).
* `V=1` prints every event the worker emits, `DBG=1` turns the worker's own debug output on.
