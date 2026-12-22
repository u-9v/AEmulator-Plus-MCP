# AIDL radio HAL (Android 14 and newer; the version it reports follows the guest: conf key aidl_version = 2 (14), 3 (15), 4 (16), 5 (17))

`radio_aidl_service.c` is the modem the guest's telephony talks to on guests whose framework no longer accepts the HIDL
`android.hardware.radio@1.0` service in `../radiohal` (Android 17 log: "IRadio <1.4 is no longer supported", "service VOICE is
missing"). It implements `android.hardware.radio.{config,modem,sim,network,data,voice,messaging}` **AIDL version 5** (the frozen
version of Android 17) for the same emulated modem: same `/vendor/etc/aemu-radio.conf`, same `/dev/socket/aemu-radio`
(`ring <number>`, `sms <hex>`, `cb <hex>`).

* Talks to binder only through libbinder_ndk's C API (no C++, no libc++), single thread, `ABinderProcess_setupPolling`.
  Registration, interface header, VINTF stability and death notices therefore follow the guest's own libbinder.
  (Hand-rolled servicemanager calls would not survive: `addService` is transaction 5 in Android 16/17, 3 before.)
* All 203 request methods are answered. `radio_aidl_gen.h` is generated from the AOSP AIDL by `gen_aidl_tables.py`
  (`aidlmodel.py` is the parser); it holds codes, response signatures and a schema that writes the default value of any
  parcelable, so unimplemented requests still get a correctly framed answer (success with empty values, or
  `REQUEST_NOT_SUPPORTED` for what the emulator cannot do: PIN entry, logical channels / APDU, NV, handover, CDMA SMS, USSD ...).
* Dual SIM: a second instance started with the argument `2` registers the `/slot2` instances (not IRadioConfig, which stays with the first),
  reads `aemu-radio2.conf` and listens on `aemu-radio2`; the first instance reports both slots and modems when its file says `slots=2`.
* Unisoc IMS (Android 15 Unisoc / Transsion firmware): `vendor.unisoc.hardware.radio.ims.IImsRadio/slot1|slot2` (AIDL version 2) stand-ins,
  registered by the first instance when TreeFixer declares them (only where the firmware has Unisoc telephony). Every request is oneway
  and dropped; `setImsResponseFunctions` and the version/hash meta calls are answered. Without them `com.spreadtrum.ims` dies in
  `ImsAdapterService.onCreate` (see the comment above `on_transact_uims`). Test: `sh tests/run_uims.sh` (gcc only).
* Not covered: IRadioIms, IRadioSap, legacy CDMA, more than one data-call interface (all calls share `rmnet0`), host-driven
  network type changes (the host only writes the config at start).

Rebuild:

    sh fetch-aidl.sh aidl-src                       # AOSP radio AIDL v5 (lineage-24.0 mirror)
    python3 gen_aidl_tables.py aidl-src > radio_aidl_gen.h
    sh build-service-zig.sh                         # needs only `python3 -m pip install ziglang`

Test on the host (gcc + python3): `sh tests/run.sh`. A fake libbinder_ndk records every transaction the service sends
(all 203 requests in two scenarios, indications, meta transactions) and `tests/verify.py` decodes each one against the AIDL:
header, descriptor, response code, serial, every argument, exact parcelable sizes, no stray bytes, plus value checks.
This proves the framing, **not** behaviour inside a real guest; it has not been run on a device.

The engine installs it from `TreeFixer.installAidlRadioHal()` (API 34+): binary to `/vendor/bin/hw/`, `.rc`, and the VINTF
fragment `/vendor/etc/vintf/manifest/aemu-radio.xml` declaring the seven AIDL instances. AOSP AIDL files: Apache-2.0.

## IHisiRadio stand-in (2026-12-20)

`hisi_ext_service.c` (build: `sh build-hisi-ext-zig.sh`) registers `vendor.huawei.hardware.hisiradio@1.0::IHisiRadio/<slot>` for the
slots the firmware declares (command line arguments), answering every request with success and no values. Huawei / HiSilicon
firmware's framework otherwise waits forever for it, because aemu-radio replaces rild. Installed by `TreeFixer.installHisiRadioExtStub`.
