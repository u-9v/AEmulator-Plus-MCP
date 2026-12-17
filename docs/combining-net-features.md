# HTTP debugger, proxy (SOCKS5 / HTTP / HTTPS) and VPN apps together

Added for AEmulator Plus (2026-12-15). The three settings used to exclude each other, because each one takes over the guest runner's
`connect()` redirect (`AEMU64_NETDBG` / `AEMU64_NETDNS`). They can now be on at the same time.

```
guest app ─► runner ─► gateway (NetGateway, phone loopback) ─► [HTTP debugger] ─► tunnel of the emulated VPN, while one is up
                                                                              ─► else the proxy (SOCKS5 / HTTP / HTTPS), if set
                                                                              ─► else directly
```

* **The gateway** (`socks/NetGateway.kt`) owns the runner's two doors (the TCP door with the 28 byte `AEHD` header, and the UDP door that carries
  DNS and the VPN hub's `AEHU` datagrams) whenever more than one feature is on, or the proxy is on alone. For each connection it picks the
  exit: **VPN tunnel up → the hub's own TCP door** (same header, so the hub sees what the runner would have sent it), **else SOCKS5 → the
  proxy**, **else direct**. It is re-checked per connection, so a tunnel coming up or going down takes effect for the next connection.
* **The HTTP debugger** sits on top (`Tap`): it gets every connection after the header, reads / changes / logs it, and dials its upstream
  connection through the gateway, so the plaintext it shows is what then goes into the tunnel or proxy. DNS rules and the DNS log still
  apply; a name it passes on is resolved through the gateway (below).
* **Names:** through a tunnel, an A query is asked of the hub's resolver (through the tunnel, never on the phone). Without a tunnel and with a
  proxy, the guest gets a stand-in address (198.18.0.0/15) and the proxy is asked for the name. A stand-in handed out before a tunnel came up
  is resolved through the tunnel when it is used. Other query types (AAAA) go to the hub while a tunnel is up, else get an empty answer.
  `AEHU` datagrams (the guest's UDP through the tunnel) are relayed to the hub unchanged; with no tunnel they are dropped (the runner only
  sends them while one is up).
* **What the proxy sees:** only the guest's own traffic while no tunnel is up. The VPN app's own (exempt, `VpnService.protect()`-style)
  sockets are never redirected, so with a tunnel up the proxy is not used. Chaining the VPN app's outer connection through the proxy
  (VPN over SOCKS5) is not done.

## What needs what

| Combination | Needs |
|---|---|
| debugger + proxy | nothing new (works with the runners as shipped) |
| proxy alone | nothing new |
| VPN + debugger, VPN + proxy, all three | guest runners that know `AEMU64_NETFRONT`: `python3 tools/port_netfront.py`, then `sh native/guest64/build-zig.sh <api>` for each API level in use |
| debugger alone, VPN alone | unchanged (no gateway; the old wiring) |

A runner that does not know `AEMU64_NETFRONT` is detected (the string is looked for in `libaemu64_<api>.so` at boot). Then the old rule stays:
the VPN hub is off while the debugger or the proxy is on, and the VM log says why and what to rebuild.

### The runner change (`tools/port_netfront.py`, four edits per `run64.c`)

With the hub configured (`AEMU64_TUNFLAG` set) the runner used to call `tun_connect()` / `tun_sendto()` only, which pass a connection
straight out while no tunnel is up, so the debugger's and proxy's doors were never reached. With `AEMU64_NETFRONT=1` it calls `nh_connect()` /
`nh_sendto()` (the front's doors) while no tunnel is up, and the same functions as before while one is up (`tunemu.h` already
calls `nh_connect()` for the redirect; its doors are now the gateway's, which hands the connection to the hub). Without the variable
nothing changes. The variable is handed on to the guest's children like the other `AEMU64_*` ones.

## Limits

* Not run on a device (neither was the VPN). Tested on a PC: the gateway's choice per connection against a fake hub and fake SOCKS5 proxies
  (tunnel up / down, stand-in resolved through the tunnel later, AEHU and AAAA relay), and the real debugger on top of the gateway through a proxy
  (`Socks5Test`, `CombinedNetTest`). The patched runners were compiled for API 21 and 37 only (with Zig); `tunemu.h` against the gateway's
  doors (as opposed to the hub's) has not been run.
* UDP other than DNS goes out directly when only the proxy is on (SOCKS5 UDP ASSOCIATE is not implemented); through a tunnel it is carried as before.
* One tunnel, as before; the gateway's door is shared by every guest process.
