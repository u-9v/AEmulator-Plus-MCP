# Emulated VPN support

Added for AEmulator Plus (2026-11-28). **Status: stage 1 of 3. A VPN app in the guest can create its tunnel. The guest's
traffic is not yet routed into it.** This page is for whoever builds the next stage.

## Idea

A VPN app inside the emulator should work without touching the phone's own VPN slot, and should stack on top of a VPN the
phone already runs (VPN-on-VPN). So the tunnel is emulated entirely inside the guest, in user space:

```
guest apps ──(sockets)──► [flow engine] ──IP packets──► tun fd ──► VPN app (Xray, WireGuard…) ──► its own sockets ──► phone's internet
                         ▲                                                                                       (any phone VPN applies here)
                         └──────────────── IP packets ◄── tun fd ◄── VPN app
```

The phone refuses an app `/dev/tun` and `CAP_NET_ADMIN`, and the emulator already fakes the kernel's side of networking
in user space (seccomp-trapped syscalls in `native/guest64/<api>/run64.c`; netd's routing socket "answers by itself"), so
nothing here needs a privilege.

## What is built

**Status: all three stages are written and tested on a PC; none of it has run on a device.** A VPN app in the guest can
create its tunnel (stage 1), the guest's TCP and DNS are turned into packets for it (stage 2), and what cannot be carried is
refused instead of leaking (stage 3).

| Piece | Where | What it does |
|---|---|---|
| Wire format | `native/tund/tunproto.h` | One `tun_req`/`tun_rep` exchange (TUNSETIFF), then one IP packet per message; a `tun_cfg` message on a connection of its own carries the interface's address and MTU. |
| Hub | `native/tund/tund.c` | Per-VM host program, started beside binderd. Names the devices (`tun0`…), validates every packet, hands them to an engine, raises the capture flag while a device has an address, writes its door ports to a file. |
| Engines | `native/tund/engine.h`, `engines.c`, `stack.c` | `null` (drops), `log`, `reflect` (debug), and **`stack`**: a small IPv4 TCP client stack. Each guest connection becomes a TCP connection in tund (SYN with MSS, data, ACKs, retransmission with go-back-N recovery, FIN/RST handling) that sends real IP packets into the tunnel; DNS queries become UDP packets to the resolver (default 1.1.1.1, `run/tun.dns`). Every checksum is computed, and the test verifies them. |
| Device hook | `native/guest64/tunemu.h`, wired into `37/run64.c` | `open("/dev/net/tun")` returns a SOCK_SEQPACKET socket to tund. `TUNSETIFF` asks the hub for a name; the `SIOC*` interface ioctls are answered for `tunN` and the address, netmask and MTU are forwarded to the hub. `read()`/`write()` need no hook, and the descriptor passes over the emulated binder. |
| Capture hook | `tunemu.h` + `common/aemu_nethook.h` (the HTTP debugger's redirect) | While the hub's flag file exists: guest TCP `connect()` and DNS go to the hub's doors with the real destination in front; **every other way out fails with ENETUNREACH**: UDP that is not DNS (so QUIC falls back to TCP), raw sockets, `sendto`/`sendmsg` with an address. IPv6 connections are refused by the hub. Loopback and unix sockets are untouched. |
| Exemption | `tunemu.h`, `run/tun.exempt` | The VPN app's own sockets must not be captured or they loop into their own tunnel. `VpnService.protect()` reaches netd's fwmarkd as an `SO_MARK` with the "protectedFromVpn" bit; the runner already forgives that failing call, and now also remembers it (as `SO_PRIORITY` 6, the highest value a process without `CAP_NET_ADMIN` may set) so `connect()` can pass the socket. Fallback: list the VPN app's guest uid in `run/tun.exempt`. |
| App side | `ImageStore.kt`, `GuestRunner.kt`, `GuestVm.kt` | Starts tund with the stack engine, exports the doors, flag and exempt list to the runner. A per-VM setting, **on by default** (Settings › OS behavior › VPN apps; `VmSettings.vpn`; native engine only; applies at the next full start). Needs `libtund64.so` from `native/tund/build.sh` or `build-zig.sh`. Shares the redirect with the HTTP debugger and the SOCKS5 proxy through the gateway (see `combining-net-features.md`); with a guest runner that predates that (no `AEMU64_NETFRONT` in it) it is still refused, with a log line, while either is on. |

Disabled, nothing changes: with the environment unset, the runner's code paths are untouched; with the hub up but no tunnel,
the flag file is absent and every connection goes out as before.

### How the VPN-on-VPN case works

The VPN app's encrypted connection is an ordinary protected socket: it is not captured and leaves through the phone's own
network, so a VPN the phone itself runs applies to it as to any app. Nothing here uses the phone's VpnService.

### Known limits

* **Not run on a device.** The runners (API 21–37) and `tund` are cross-compiled with Zig (`sh native/guest64/build-zig.sh <api>`,
  `sh native/tund/build-zig.sh`; 2026-11-29) and `tund` was run and tested as an arm64 binary under qemu-user, but no runner has been
  started in a real guest. `tunemu.h` and the redirect code of `aemu_nethook.h` are also compiled for x86-64 and driven against the
  real hub (`native/tund/tests/harness.c`). The Kotlin was not built.
* **Assumptions about the framework that the first real log must confirm:** that `Vpn.establish()` succeeds once the interface
  exists (netd's routing socket answers by itself and `NetStub`/`WifiNet` already register a fake network); that `protect()` really
  arrives as an `SO_MARK` with bit 0x20000 in a process the runner traps (if not, use `run/tun.exempt`).
* No window scaling or SACK, so throughput over one connection is limited to about 64 KB per round trip. No congestion control
  beyond a 32 KB in-flight cap. ICMP/ping is not carried (refused).
* **UDP and IPv6 (added 2026-11-29).** Any UDP (QUIC, WireGuard, STUN, NTP ...) and IPv6 TCP/UDP are carried, as far as the tunnel
  has an address of that family (an IPv4 destination on an IPv6-only tunnel, or the other way round, is refused for TCP and
  dropped for UDP; the hub logs it). The address ioctls reach the hub as `TUN_CFG_ADDR` / `TUN_CFG_ADDR6` (the framework's
  `SIOCSIFADDR` on an AF_INET6 socket, `struct in6_ifreq`); the first real IPv6 address is kept. UDP goes through the datagram
  door (the DNS door) behind a 28 byte `AEHU` header (`tunproto.h`): a connected socket registers once, an unconnected one
  carries the header on every datagram. Limits: a datagram that does not fit the tunnel's MTU (1472 bytes of payload over IPv4
  with MTU 1500, 1452 over IPv6) is dropped, nothing is fragmented or reassembled; nothing comes in unasked (a UDP flow
  starts with the guest's first datagram, so no UDP servers); a datagram's source address, as the guest sees it, is the door's,
  not the peer's (an unconnected socket talking to several peers cannot tell them apart); an unconnected socket's flow is
  forgotten after 120 s idle, a connected one's stays; `sendmmsg` and more than 8 `iovec`s in one `sendmsg` are not covered.
  IPv6 resolver for an IPv6-only tunnel: `run/tun.dns6` (default 2606:4700:4700::1111). If the tunnel has both families, DNS uses
  the IPv4 resolver.
* **Tested here:** the hub (both families, TCP and UDP, connected/unconnected, MTU, expiry, checksums) end to end, and the
  runner's UDP paths against the real hub on x86-64. **Not tested:** the runner's IPv6 paths (`tun_if6_ioctl`, IPv6 connect/sendto), because
  the machine used had no AF_INET6 sockets; `tests/harness.c` runs them wherever IPv6 exists (it says so when it skips).
  Whether the framework really sends the IPv6 address as `SIOCSIFADDR` (and not through netd) is an assumption too.
* A UDP socket the app connected *before* the tunnel came up keeps working outside it.
* DNS goes to one resolver per family (`run/tun.dns`, default 1.1.1.1; `run/tun.dns6`), not the one the VPN app configured; its address is not passed on.
* One tunnel at a time (the newest device with an address). Two VPN apps at once are not supported.
* Not done: `/dev/net/tun` is invisible to `stat()`/`access()`, `TUNGETIFF`.
* Separate problem, not touched: BlancVPN's Xray core (Go) crashes in its runtime during start-up in the guest, before any of
  this is reached. Other VPN apps are what this is for.

## Using it

1. `sh native/tund/build.sh` (needs `NDK`) or `sh native/tund/build-zig.sh` (needs `pip install ziglang`), build the app.
2. Nothing to switch on: Settings › OS behavior › VPN apps is on by default (existing VMs too). Restart the VM after changing it and look for
   "emulated VPN hub started" in the VM log; with the setting off the log says "emulated VPN is off" instead. (Off, a VPN app in the guest
   fails with "Cannot allocate TUN: Bad file descriptor": its open("/dev/tun") goes to the phone's, which has none.)
3. Start a VPN app in the guest. The hub logs `tun0: attached`, `address 10.x.x.x` and `capture ON`.
4. If the VPN app connects but nothing flows, its own sockets are probably being captured: find its uid in the log and put it in
   `run/tun.exempt` (that file is in the app's private storage, so only with root; there is no setting for it yet).

## Testing

```
sh native/tund/tests/run.sh
```

Runs three tests. `test_tund.py`: the device protocol. `test_stack.py`: the stack engine against a fake far side (a TCP echo
host and a DNS answerer behind the tunnel that checks every checksum): handshake, 300 KB in both directions, a lost segment, a
refused connection, IPv6 refused, DNS, capture flag on and off, flows reset when the tunnel closes. `harness.c`: `tunemu.h`
and the runner's real redirect code driven the way the framework would, against a live hub: the SYN a captured `connect()`
produces, fail-closed UDP, the `protect()` and uid exemptions, a missing door failing closed.

### Other API levels

The same ten edits as `37/run64.c` are in `native/guest64/21` … `36/run64.c` (2026-11-29). `tools/port_tunemu.py <api>…` applies them
by anchor lines, if a runner is ever regenerated from an older copy.
