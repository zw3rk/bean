---
type: Runbook
title: "Runbook — deploy the light fan-out relay to x (#58)"
---

# Runbook — deploy the light fan-out relay to x (#58)

Deploy `bean --relay-mode` to the public host **`x86_64-linux-1.zw3rk.com`**
(= `x.zw3rkpool.com`, `65.108.201.157`) so the NAT'd darwin-2 producers fan out
properly — replacing the per-port socat/SSH forwarder. Design is authoritative in
[../research/networking/light-relay-design.md](../research/networking/light-relay-design.md);
the action plan is [../plan/light-relay-build-handoff.md](../plan/light-relay-build-handoff.md).

> **The code is built, tested, and merged-to-this-branch. The live cutover below is
> OWNER-GATED** — it moves real public traffic off the proven socat forwarder onto the
> relay while the producers are live and forging. Do not perform it unprompted; run it with
> the owner, per-network, during a forge gap, with socat as the instant rollback.

## 0. What ships

`WindowedChainReader` (header ring ≥ k + body LRU) + `RelayFollower` (single-upstream
follow, no fork choice/ledger/validation) + `RelayServer` (the proven public fan-out
listener) + `RelayTxForwarder` (inbound-tx → upstream), wired by `RelayService` /
`RelayMain`. **No native crypto** is loaded (the relay validates nothing), so the Linux
artifact is just JARs + a JDK — no libsodium/blst/secp.

## 1. Build the artifact

The relay JARs are platform-independent (pure JVM); only a JDK 25 is platform-specific, and
x is NixOS (JDK 25 is one `nix shell` away). Three options, simplest first:

**(a) Run from the repo on x (NixOS).** Clone/pull this branch on x and:
```bash
nix develop -c make relay NETWORK=preview RELAY_UPSTREAM=10.2.0.4:3001 RELAY_LISTEN=3001
```

**(b) A small, JDK-less zip (JARs + launcher).** Build once anywhere:
```bash
nix develop -c gradle :node-app:installDist   # → node-app/build/install/node-app/ (lib/ + bin/)
# or a zip:  gradle :node-app:distZip         # → node-app/build/distributions/node-app-*.zip
```
Copy `node-app/build/install/node-app/` to x and run (x supplies JDK 25 — NO native libs):
```bash
nix shell nixpkgs#temurin-bin-25 -c \
  ./bin/node-app --relay-mode --network preview --upstream 10.2.0.4:3001 --listen 3001
```
The `bin/node-app` launcher is the `Main` dispatcher; `--relay-mode` routes to `RelayMain`
**before** any native-crypto load, so the missing native libs are never touched.

**(c) The full self-contained bundle, relay main.** `make dist` produces a bundle with a JDK;
run the relay from it with the `BEAN_MAIN` override (native libs present but unused):
```bash
BEAN_MAIN=com.zw3rk.bean.node.relay.RelayMain \
  ./bin/cardano-bean --relay-mode --network preview --upstream 10.2.0.4:3001 --listen 3001
```

Recommended: **(b)** — smallest, no bundled JDK, no native libs; x provides JDK 25.

## 2. Topology (the WG link already exists)

The relay is the **single consumer** of bean. Reuse the existing WireGuard link
`bean(10.2.0.4) ↔ x(10.2.0.1)` (iface `wg-darwin2`) as the **relay→bean upstream pull**
(one connection): the relay dials bean's WG IP, follows its chain into the window, and pushes
inbound peer txs back up the same link. The relay listens **public** on `x:3001` (preview) /
`x:3002` (preprod), **replacing** the socat forwarders (`bean-wg-fwd-3001/3002`).

```
public peers ──▶ x:3001  bean --relay-mode  ──follow(WG)──▶ bean:3001 (darwin-2, NAT'd)
 (~23, real IPs)         (window + body LRU)   ◀──txfwd──
```

`--upstream` is the bean producer's WG IP:port (e.g. `10.2.0.4:3001` preview / `…:3002`
preprod). `--network` sets the magic + k (Preview 432 / preprod 2160).

## 3. Cut over — per network, during a forge gap (OWNER-GATED)

Additive and reversible. **socat stays up as the instant rollback until the relay is proven.**

1. Start the relay on a **spare** public port (e.g. `--listen 3101`):
   ```bash
   ./bin/node-app --relay-mode --network preview --upstream 10.2.0.4:3001 --listen 3101
   ```
2. **Verify** a real public peer syncs from the spare port (§4). Watch the relay log for
   `📡 relay peer connected: <REAL-IP>` (not `127.0.0.1`).
3. Pick a **forge gap** (no imminent leader slot — grep the producer's
   `📅 epoch N: … leader slot(s)` log; never re-derive by hand).
4. Stop the spare-port relay; start it on `:3001`; stop the forwarder:
   ```bash
   systemctl stop bean-wg-fwd-3001     # the socat forwarder
   ./bin/node-app --relay-mode --network preview --upstream 10.2.0.4:3001 --listen 3001
   ```
   (Run the relay under systemd/tmux so it survives logout; SIGTERM stops it cleanly.)
5. Repeat for preprod on `:3002` (`--upstream 10.2.0.4:3002`, stop `bean-wg-fwd-3002`).

**Rollback (instant):** stop the relay, `systemctl start bean-wg-fwd-3001`. The pools'
on-chain relay address (`x.zw3rkpool.com:3001`) is unchanged either way.

## 4. Verification

- A real public peer **chain-syncs + block-fetches** from the relay; x's relay log shows
  **real source IPs** (not `10.2.0.1`/`127.0.0.1`). Quick check from another host:
  `cardano-cli ping -h x.zw3rkpool.com -p 3101 -m 2 -c 1` (or point a spare cardano-node at it).
- bean has exactly **one** inbound (the relay) instead of ~N; bean's forged block reaches the
  relay once and the relay serves it to all downstream peers.
- Producers keep forging; **measure the orphan rate before/after** (the fan-out should help the
  diffusion-bound losses — design §7.3, the honest stake-gated caveat).

## 5. Guardrails

- The two producers (preview on darwin-2, preprod on darwin-2) are **live and forging** — do
  not disturb them. The relay is **additive**; test on spare ports, cut over per-network during
  gaps, socat is the rollback.
- **#52-safe by construction:** a single **pinned** upstream (bean), no fork choice, nothing to
  fork-select — see [../postmortem/2026-06-29-preview-follows-cross-network-chain.md](../postmortem/2026-06-29-preview-follows-cross-network-chain.md).
- The relay holds **no keys, no ledger, no mempool ownership** — its attack surface is a strict
  subset of bean's. A malicious inbound tx is bean's to reject, exactly as today.
- Access: `ssh root@aarch64-darwin-2.lan` (id_rsa) for darwin-2; passwordless `sudo` on x.

## 6. Supersedes

- #62 (socat interim) and #63 (per-IP cap waiver — moot once peers terminate at the relay and
  the per-exact-IP cap sees real IPs). Tracking task: **#58**.
