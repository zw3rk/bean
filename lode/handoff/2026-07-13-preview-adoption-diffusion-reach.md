---
type: Report
title: Preview adoption is diffusion-reach bound — RCA + the relay-OOM lever (prepared, not deployed)
date: 2026-07-13
---

# Preview adoption RCA — diffusion-reach, not a code/nonce defect

Pickup note for the 2026-07-13 deep-review /goal ("verified 90%+ adoption on preview + preprod").
The deep-review **code** (RV0–RV5-safe, #194–#217) is done, integrated to master, deployed (RV0+RV1
in producer bundle `7dd711669`), and green. The **DoD metric is NOT met on preview**: measured
adoption is ~14% (post-deploy window) / ~58% (broader window). This documents why, and the one
concrete, evidence-backed lever prepared here.

## Landing state
- Branch `relay-oom-512` off master `7bc44bda7` (this worktree, `../bean-relay-oom`). **NOT merged,
  NOT deployed.** One change: `cloud/relay-fly/fly.toml` — scope the VM to per-process-group sizing,
  bump the **relays** group (preview+preprod fan-out) 256mb→**512mb** on a proven OOM; leios stays
  256mb. `fly config validate` ✓.
- Master parity: master carries the deployed RV0+RV1; this branch adds only the fly.toml bump.

## Read-first
- Memory `deep-review-rv0-rv4-done-rv5-deferred` (the definitive RCA, condensed).
- `scripts/forge-winrate.sh` / `make forge-winrate` — the authoritative Koios/KleioScan adoption
  monitor (#150 oracle). Use `WINDOW=<n> NETS=preview` on a window that is DOMINANTLY post-deploy.
- Memories `relay-diffusion-hotpeer-gap`, `goal-forge-every-block-preview-preprod`, `A5` (task #153,
  the pre-existing "preview ~46% vs preprod ~80%" ceiling).

## Accepted state (artifact-backed)
1. **It is diffusion, not a nonce/leader-math bug.** Each recent preview forge was checked directly
   against Koios by EXACT slot-match (Koios-preview is CURRENT, tip 4466406, not lagging). The
   orphans are real height-race losses — a competitor builds the SAME height 2–66 slots LATER and the
   network adopts theirs (bean's own tracker: `our block 4466415 … ORPHANED (reorg depth 3)`).
2. **η (epoch-1357 nonce) is CORRECT.** Block 4466326 (bean's JAVA6 forge @ scheduled slot 117289688)
   LANDED on-chain slot-exact IN epoch 1357 — the network only accepts it if bean's VRF proof (over
   η=`a68ebe73…`) verifies against the network's η. Forge slots all match the emitted schedule.
3. **bean→relay egress is healthy + stable** — `relay-egress 149.248.207.219:4001 UP served=<latest>`
   with connection age climbing 24→55→85→115s (NOT flapping; the ~27k "connected to relay" log lines
   are a verbose per-serve status line, not reconnects).
4. **The RV0+RV1 deploy did NOT cause it.** The orphan streak began ~22:00Z 07-12 — ~10h BEFORE the
   07:43Z producer deploy, on the OLD bundle. (Near, but not cleanly triggered by, the epoch-1357
   boundary ~23:53Z; the decline is gradual from ~22:00Z.)
5. **The relays fly group is OOM-restart-looping.** Machine `784eddd5ad0128` (nrt, relays):
   `exit_code=137, oom_killed=false, requested_stop=false` at 13:01Z, 12:14Z (~47 min apart); all 6
   relays-group machines show LAST UPDATED within ~2h. The JVM is already tuned (`-Xmx160m`, SerialGC,
   jemalloc, `+ExitOnOutOfMemoryError`), so exit 137 is a KERNEL SIGKILL on native/RSS, not a heap OOM
   (a heap OOM would exit cleanly). Every restart drops the group's peering → forged preview blocks
   stop fanning out → orphaned. This is the prepared lever.
6. External bootstrap dials on the relays partly FAIL (`185.161.193.61:25464 dial failed — retry 15s`)
   — but those are PeerSharing-discovered ephemeral/CGNAT peers (expected per #163); the official
   `preview-node.play.dev.cardano.org:3001` bootstrap is configured.

## Blockers / do-not-claim
- **`fly ssh` to `bean-relays` returns handshake EOF** right now (even after `fly agent restart`), so
  `make relay-fly-mem` (`/mem.sh` / `jcmd VM.native_memory`) and `make relay-fly-telemetry` (empty
  tables) CANNOT run. The 512mb bump is therefore **evidence-backed but UNVERIFIED** — it is NOT
  proven to lift adoption. Do not claim it fixes preview until soaked. `fly logs` / `fly machine
  status` DO work (no ssh) — that is how the OOM was found.
- Preview may have a **structural ~50% ceiling** (A5/#153): all prior relay-reach work (#85/#89/#146/
  #147) never lifted preview past ~46–58%. 90% on preview likely needs a diffusion-reach breakthrough
  (wider set of real external SPO relays actively pulling bean's chain), not only relay stability.
- `oom_killed=false` means more memory could merely DELAY the OOM if a native buffer/connection leak
  is the true driver — confirm with `VM.native_memory` after fly access returns before treating 512mb
  as the durable fix (RV3 already closed one such leak: DIFF-7 unbounded announced-set).

## Verification already run
- `make forge-winrate` two-strike terminal scoring (post-deploy window): preview 0/8 decided orphaned,
  preprod 100% (3/3). Confirmed against Koios by independent per-block slot-match (this doc §1–2).
- `fly releases`/`machine status`/`logs -a bean-relays`: relay v30 05:51Z + v31 07:42Z (both AFTER
  the 22:00Z cliff → not the cause); relays-group restart-loop as above.
- `fly config validate` on the modified fly.toml ✓; TOML parse shows `[(relays,512mb),(leios,256mb)]`.

## RCA of the OOM + the fix (owner directive: STAY on 256mb — do NOT upgrade)
A full relay-path code audit (2026-07-14) found **no leak**: every per-peer/block/connection structure
is bounded + evicted, the path is all virtual threads, and the relay uses **no mmap**. The exit-137 is
a KERNEL SIGKILL on a page-commit fault because the **JVM ceilings are oversubscribed** — 160m heap +
96m meta + 32m code + 64m direct = ~352m of reservation whose committed SUM crosses the ~150 MiB kill
line under load (a heap-full OOM would exit cleanly via +ExitOnOutOfMemoryError; a mid-commit SIGKILL
does not). The dominant NATIVE contributor is per-virtual-thread cached **direct** socket buffers
(`StreamBearer` → `sun.nio.ch`), unbounded by `jdk.nio.maxCachedBufferSize`, scaling with the
concurrent-peer count (up to 2×MAX_CONNECTIONS serving vthreads × ≤64KB).

**Attempt 1 — config right-sizing (`entrypoint.sh`): DEPLOYED (v32, a0c42b49e) + FAILED.**
`-Djdk.nio.maxCachedBufferSize=16384` + heap 160→128m / direct 64→32m / meta 96→72m, keeping
MAX_CONNECTIONS. A 37-min live watch of all 6 relays machines saw `exit_code=137, oom_killed=true`
recur ~14min post-deploy then every ~15-20min: config alone can't fit two nets × 256 conns under the
~150 MiB line reliably (base JVM+meta+code+heap+native ≈ >150m). The config changes are KEPT (they
lower the baseline, complementing the governor) but were insufficient alone.

**Attempt 2 — the MemoryGovernor port (owner-chosen): IMPLEMENTED, TDD-green.**
The sentry only fits 256 MB via an active `MemoryGovernor` that SHEDS load. Ported to the relay's
inbound actuator (the sentry sheds outbound; the relay's driver is inbound fan-out):
- `LoadSheddable` (network-protocols) — `RelayServer implements` it: a `volatile effectiveMaxConnections`
  soft cap (accept-loop gate) + `shedExcess(target)` (closes excess live muxes NOW → frees the
  per-connection native buffers on vthread exit). Backward-compatible (defaults to the hard ceiling ⇒
  no behaviour change until the governor drives it).
- `RelayMemoryGovernor` (node-app) — reuses `ProcessMemory.residentBytes()` + the sentry's verbatim
  shed math (`targetForRss` 62%→70% linear, `next` down-fast/up-slow hysteresis), polling every 5s; on
  a spike it lowers each net's inbound cap toward a 24/net floor + sheds, restoring toward 256 once RSS
  falls under 56%. Auto-enabled in `RelayMain` only when MemTotal is readable and < 1 GiB (the fly
  256mb box); inert on big hosts / macOS. Does NOT touch the hard ceiling, so peak fan-out is unchanged
  when there's no pressure.
- Tests (TDD, all green): `RelayMemoryGovernorTest` (RSS→target mapping, hysteresis, tick actuation via
  a fake) + `RelayServerSheddingTest` (real loopback peers: `shedExcess` closes to target, effective
  cap clamps). `:network-protocols:test` + `:node-app:test` green.

## Next safe move
1. Build + deploy the governor bundle: `make relay-fly-deploy` (fly API path, no ssh needed) from this
   branch, then `make relay-fly-scale`, tag `deploy/relay-fly/<UTC>`.
2. VERIFY (no ssh needed): watch the relays-group restart cadence via `fly machine status` — the
   ~45-90min exit-137 loop should STOP. Then `make forge-winrate NETS=preview` on the following
   multi-hour window should rise. That soak IS the DoD verification — it cannot be shortcut in-session.
3. When fly-ssh returns, confirm with `make relay-fly-mem` / `jcmd VM.native_memory` that RSS now sits
   well under the kill line (NMT is already enabled).
4. If adoption stays ~50% after the relay stabilises, the residual is external-reach (get more real
   preview SPO relays to pull bean's chain) — a separate, iterative topology effort, not a bounded fix.
5. Apply the same right-sizing to the leios-relay entrypoint (`entrypoint-leios-relay.sh`) for parity
   if its group also shows the exit-137 loop (best-effort net; lower priority).
