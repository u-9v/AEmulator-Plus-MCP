# Proxy for VMs (SOCKS5, HTTP, HTTPS)

Added for AEmulator Plus. A per-VM setting that sends the guest's TCP connections through a proxy.

**VM settings › Proxy** (only shown for VMs on the native engine). Off by default. Fields: the **type**, the proxy's address, its port, and an
optional user name and password (the password field appears once a user name is entered). Applies at the next full start. Not set up:
the VM's log says why (`⚠ proxy is off: …`). When it is on, the log has `gateway: guest connections leave … through the <type> proxy host:port`,
and the first 20 failed connections are logged with the proxy's reason.

| Type | Wire | Login | Default port |
|---|---|---|---|
| **SOCKS5** | SOCKS5 CONNECT (RFC 1928) over TCP | none, or user name / password (RFC 1929) | 1080 |
| **HTTP** | `CONNECT host:port` (RFC 9110 §9.3.6) over TCP | none, or Basic (`Proxy-Authorization`) | 8080 |
| **HTTPS** | the same `CONNECT`, inside TLS to the proxy; its certificate and host name are checked against the system's trust store | the same | 443 |

The port follows the type while it is still the previous type's usual one. All three send a **host name** when the guest used one (see "no DNS
leak" below) and an address otherwise (IPv6 in `[brackets]` for HTTP/HTTPS). A refusal is reported with the proxy's reason: for an HTTP proxy
its status (407 login wanted or refused, 403 rules, 502/504 destination unreachable, 400/405/501 no CONNECT), for SOCKS5 its reply code.
Only the answer's head is read, so the destination's first bytes stay for the guest. An HTTPS proxy with a self-signed certificate is refused
(there is no "ignore certificate errors" option; put the CA into the phone's trust store). Old VMs have no type saved and are SOCKS5.

## How it works

```
guest app ──connect()──► runner (aemu_nethook.h) ──AEHD header + bytes──► NetGateway (phone loopback) ──SOCKS5 / CONNECT──► your proxy ──► internet
guest app ──DNS (UDP 53 / dnsproxyd)──► NetGateway answers with a stand-in address (198.18.0.0/15) for the name
```

* It reuses the redirect the HTTP debugger and the emulated VPN already use (`AEMU64_NETDBG` / `AEMU64_NETDNS`), so no native code
  changed and no runner has to be rebuilt.
* **No DNS leak.** The gateway never resolves the guest's names. It answers an A query with a stand-in address from 198.18.0.0/15
  and remembers the name. When a connection to a stand-in arrives, the proxy is asked for the *name* (SOCKS5 address type 3, or the host name in
  `CONNECT name:port`), so the proxy resolves it (the same as `socks5h://` / a browser's proxy). A connection to a literal IP address goes to the proxy as that address. AAAA queries get an empty answer, so guests use IPv4.
  Android 5–7's `dnsproxyd` path (`DnsProxy`) hands out the same stand-ins.
* The proxy's own connection is made by the phone, so a VPN the phone itself runs applies to it as to any app.

## Limits

* **TCP only.** SOCKS5 UDP ASSOCIATE is not implemented (an HTTP proxy cannot carry UDP at all): QUIC / HTTP/3, WireGuard, NTP, STUN and every UDP service of the guest
  other than DNS go **directly** (the runner's hook only redirects TCP and UDP port 53). ICMP is not carried. A guest app that
  needs UDP through the proxy cannot have it here.
* IPv4 destinations and names only in practice (a literal IPv6 destination is passed on as an IPv6 address, but no name resolves to one).
* The proxy accepting the connection is not the same as the destination accepting it: the guest's `connect()` succeeds at once (it
  is made to the local gateway) and a refusal by the proxy or destination shows up as the connection closing without data.
* Native engine only (API 21–37 runner). Other engines: the setting is hidden and a saved "on" is ignored (logged).
* **Combines with the HTTP debugger and the emulated VPN** (`combining-net-features.md`): the debugger sees the traffic first and its upstream
  connections go through the proxy; while a VPN tunnel is up the guest's traffic goes into the tunnel instead (the proxy is used while none is).
  The VPN part needs guest runners built with `tools/port_netfront.py`; the debugger + proxy part works with the runners as shipped.
* Authentication is user name / password (SOCKS5) or Basic (HTTP/HTTPS) or none. No GSSAPI, Digest, NTLM or Negotiate (a proxy that insists on those answers 407). No client certificates for an HTTPS proxy. No proxy chains.
* The proxy login is stored in the VM's `image.json` in the app's private storage, as the Wi-Fi password is. **It is not written into
  exported VM archives**: the `socks*` settings are removed on export (`VmArchive.withoutProxy`, the type too), so an imported VM starts with the proxy off.
* Not run on a device (see the status of `docs/emulated-vpn.md`: the same applies). The gateway and the SOCKS5 client are tested against
  fake proxies on a PC (`Socks5Test`, `HttpProxyTest` incl. a TLS proxy with a test certificate); the Kotlin of the settings sheet, `GuestVm` and `DnsProxy` was not built.

## Files

| File | |
|---|---|
| `socks/Proxy.kt` | `ProxyType`, `ProxyConfig`, `ProxyClient` (picks the client), `HttpConnectClient` (HTTP / HTTPS CONNECT with Basic login) |
| `socks/Socks5Client.kt` | RFC 1928 / 1929 client (CONNECT, name or address) |
| `socks/NetGateway.kt` | the local doors, the stand-in DNS answerer, the byte relay, the choice tunnel / proxy / direct |
| `core/GuestVm.kt` `prepareGateway()` / `startGateway()` | creates and starts it, returns the runner's `NetConfig`; stops it with the VM |
| `core/DnsProxy.kt` | `socks` hook for Android 5–7's resolver socket |
| `core/GuestImage.kt` | `VmSettings.socks` (on/off), `socksHost`, `socksPort`, `socksUser`, `socksPass`, `proxyType` (the `socks*` names are older than the type and stay, so saved VMs keep working) |
| `ui/SettingsSheet.kt` | toggle and fields |
