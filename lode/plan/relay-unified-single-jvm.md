---
type: Plan
title: "#101 — One relay JVM serving preview+preprod+leios, with per-network fault isolation"
date: 2026-07-15
status: DONE — Phase A (A1–A6) + B1–B4 on master; unified relay deployed + live-verified + tagged
  (deploy/relay-fly/20260715T060926Z on a5173397b, image
  registry.fly.io/bean-relays:deployment-01KXJ2GZRSGX1Y5FFAWGQGXBJV). 6 machines (12→6), ALL THREE nets in
  one JVM carrying (-Xmx48m confirmed via /proc; preview blk≈4468918, preprod≈4937889, leios≈52035), leios
  producer dial-in authenticated, JVM RSS 100.9 MiB (<120), 45-min zero-restart watch CLEAN (all 6 machines
  updated_at unchanged, no exit-137/OOM). Preview was PARKED ~20 min post-deploy while its producer
  re-established its follow after the rolling restart (preprod+leios recovered faster) then SELF-HEALED — a
  producer-side transient, not a relay regression. Rollback: git revert the B2 commit → deploy+scale.
---

# One relay JVM for all three networks (#101) — implementation handoff

**Objective.** Collapse the `bean-relays` fly app from 2 process groups × 6 regions (12 machines)
to ONE process group × 6 regions (6 machines): a single `node-app --relay-mode` JVM per machine
serving **preview + preprod + leios** via three `--net` specs. Hard requirement from the owner:
**one network stalling/failing must never take down the other networks in the same JVM.**

This plan is written for hand-off: every task has files, steps, a failing-first test, acceptance
criteria, and explicit dependencies. Two source audits ground it (2026-07-15, master @ `1234ca9d6`):
the multi-net fault-isolation audit and the sentry-vs-relay merge audit; their key citations are
inlined. Do not re-derive them — verify a citation only if the file has changed since `1234ca9d6`.

**Prerequisite state (already true, do not redo):**
- The relay OOM root cause is FIXED and verified: `fly.toml [env] JVM_XMX="48m"` (the `[env]` value
  OVERRIDES the entrypoint's `: "${JVM_XMX:=…}"` default — that override once pinned 160m and made
  four -Xmx "fixes" inert; always verify the LIVE `/proc/<pid>/cmdline`, never the intended config).
- `RelayMain` is already multi-network: repeatable `--net <net>:<k=v,…>` specs, one full
  `RelayService` per net (`RelayMain.java:396-509`, `MultiNetworkRelay.java:72-88`).
- The parser already accepts every key leios needs: `magic=`, `pool-cold-vkey=`, `bootstrap=`,
  `advertise=`, `swarm`, `body-store=disk`, `body-dir=`, `tx-buffer-max-bytes=`, `proxy-proto`
  (`RelayMain.java:439-454`). fly.toml already defines all `LEIOS_*` env (`cloud/relay-fly/fly.toml:85-103`).
- Per-net isolation that ALREADY exists (don't re-add): every watchdog (#90 keepalive prober, #155
  carry watchdog, SW-1 stall guard/backhaul watchdog, RELAY-2 guarded reanchor, RELAY-7 newest-wins)
  holds a reference only to its OWN net's mux/window and cannot touch a sibling net's
  (`RelayUpstreamListener.java:496-573`, `RelaySwarm.java:129-295`). All follow loops self-reconnect
  with catch-alls (`RelayFollower.java:81-108`, `RelaySwarm.java:406-424`,
  `RelayBootstrapDialer.java:369-397`). No `System.exit`/`Runtime.halt` is reachable in relay-mode,
  startup or mid-run (grep-verified; the hits are separate CLIs + producer-side `RelayClientWiring`).

**Discipline (non-negotiable, same as every bean change):** work in a fresh worktree
(`git worktree add ../bean-relay-unify -b relay-unify master`); TDD failing-first per task;
`nix develop -c make verify-rules` green before integrating; Apache-2.0 headers on new files;
single-purpose commits; rebase → ff to master (never a merge commit); annotated
`deploy/relay-fly/<UTC>` tag on the exact deployed commit; after any deploy run
`make relay-fly-scale` (DEPLOY ≠ SCALE); never trust intended config — verify the live cmdline.

---

## Phase A — per-network fault isolation (code, TDD) — MUST land before Phase B

The audit found the JVM is already well-isolated mid-run **except** four specific gaps. Close them
first: co-locating a third, spec-unstable network (leios chases an unfrozen Dijkstra CDDL) is only
safe once these are shut.

### A1 — `RelayUpstreamListener.acceptLoop` must survive transient accept errors
- **Gap:** any `IOException` from `accept()` is treated as shutdown and the loop RETURNS permanently
  (`node-app/.../relay/RelayUpstreamListener.java:359-361`). A transient error — e.g. FD exhaustion
  (EMFILE) *caused by another net's churn* — permanently kills that net's producer dial-in. This is
  a real cross-net take-down vector.
- **Fix:** mirror `RelayServer.acceptLoop`'s pattern (`network-protocols/.../relay/RelayServer.java:388-397`):
  on `IOException` when the listener is NOT closed → log with the net name, sleep ~100 ms, `continue`;
  return only when the closed flag is set (check the flag the same way `RelayServer` does).
- **Failing test first:** `node-app/src/test/java/com/zw3rk/bean/node/regression/Regression_101_upstream_accept_transient_ioe.java`
  — bind a listener, force one `accept()` failure (close the underlying ServerSocket's FD via a test
  seam, or inject a throwing ServerSocket factory if one exists; if no seam exists, add a
  package-private constructor overload taking a ServerSocket supplier), then verify a subsequent
  producer dial-in still connects and authenticates.
- **Acceptance:** new test green; all existing `RelayUpstreamListener*Test` green.
- **Depends on:** nothing.

### A2 — `RelaySwarm.manage()` needs a catch-all
- **Gap:** the manager loop body has NO catch-all (`node-app/.../relay/RelaySwarm.java:318-352`).
  One RuntimeException (e.g. from a `SwarmPeers` refresh) kills that net's follower-reconciler
  silently: existing follows keep reconnecting but dead ones are never restarted and new siblings
  are never followed.
- **Fix:** wrap the loop body in `try { … } catch (RuntimeException e) { log + continue; }` —
  exactly the pattern already used by `SwarmBackhaulWatchdog.java:186-191` and
  `RelayHeartbeat.java:142-147`.
- **Failing test first:** in the existing swarm test class (or a new `RelaySwarmManageResilienceTest`),
  drive `manage()` with a `SwarmPeers` stub whose refresh throws once then succeeds; assert a
  follower is (re)started after the throwing tick.
- **Acceptance:** new test green; existing swarm tests green.
- **Depends on:** nothing.

### A3 — `RelayServer.acceptLoop` catch widened to RuntimeException
- **Gap:** the fan-out accept loop catches only `IOException` (`RelayServer.java:385-419`); a
  RuntimeException in cap bookkeeping would kill the net's public fan-out accept thread.
- **Fix:** catch `IOException | RuntimeException` in the per-iteration handler (keep the
  close-flag check for loop exit).
- **Test:** unit test that a RuntimeException thrown from the violation-log / cap path (inject via
  the existing `ProtocolViolationLog` seam — `RelayServer` takes one at construction,
  `RelayServer.java:175`) does not stop subsequent accepts.
- **Acceptance:** test green; `RelayServerSheddingTest` + existing server tests green.
- **Depends on:** nothing.

### A4 — start-what-you-can startup (the big one; startup is currently all-or-nothing)
- **Gap:** `MultiNetworkRelay`'s constructor builds services sequentially and one failure rolls back
  ALL and rethrows (`MultiNetworkRelay.java:77-87`); `start()` likewise propagates the first failure
  (`:96-100`; lazily-parsed `bootstrap=` can throw here via `RelayBootstrapDialer.parse`,
  `RelayBootstrapDialer.java:311-315`). One net's bind/config/start failure aborts the whole process
  — with leios in the mix, a leios failure would take down preview+preprod diffusion. (§4 of the audit.)
- **Fix (policy):**
  1. Keep `parseNetConfigs` failures FATAL (malformed spec / cross-net port collision is a config
     bug for the whole invocation — `RelayMain.java:360-381`).
  2. Change construct+start to per-net independent: build AND start each net inside its own
     try/catch. A net that fails is recorded as `FailedNet(name, exception)` and SKIPPED; its
     partially-constructed service is closed (reuse the existing rollback close).
  3. If ALL nets fail → rethrow (process exits — nothing to serve).
  4. Visibility (a silently-degraded relay is worse than a dead one): print one loud startup summary
     `⚠ relay: started 2/3 nets — leios FAILED: <exception message>` and start a
     `relay-net-failed-reminder` virtual thread that re-prints the failed-net line every 10 min.
     (The fleet-health tooling greps stdout; keep the `⚠ relay:` prefix.)
- **API shape:** move service construction out of the constructor into `start()` (two-phase), or
  keep the constructor but make it collect per-net outcomes instead of throwing. Prefer the smallest
  diff; `RelayMain.runMulti` (`RelayMain.java:68-106`) only needs `relay.start()` to return the
  started-count and the shutdown hook to close whatever started.
- **Failing tests first** (`MultiNetworkRelayStartupTest`):
  - (i) three configs where the middle one's fan-out port is pre-bound by the test (bind a
    ServerSocket on it) → the other two nets construct, start, and serve (connect to their ports);
    the summary line reports 2/3.
  - (ii) all three pre-bound → constructor/start throws; nothing left running.
  - (iii) a config whose `bootstrap=` string is malformed → that net fails at start, siblings
    unaffected (this pins the lazy-parse path).
- **Acceptance:** tests green; existing `RelayMain`/`MultiNetworkRelay` tests green;
  `make verify-rules` green.
- **Depends on:** nothing (but do it after A1–A3 so the loops it keeps alive are themselves hardened).

### A5 (optional, recommended) — escalating backoff for a poisoned-upstream churn loop
- **Context:** a per-block poison (the leios CDDL-shift class: decode throws on every block —
  `N2nFollowEngine.java:330-337` → rethrow → reconnect) is already CONTAINED to its net, but churns
  connect→throw→backoff forever at fixed 5 s ingress / 3 s swarm, burning shared CPU/log volume on
  a 1-vCPU box. (§3e.)
- **Fix:** in the reconnect loops (`RelayFollower.java:81-108`, `RelaySwarm.java:406-424`), track
  consecutive failures; after 5 consecutive same-class failures, escalate backoff ×2 per failure up
  to 60 s, reset on any success. Log the escalation once per level, not per attempt.
- **Test:** unit test on the backoff calculator (pure function preferred) + a loop test with an
  always-throwing follow stub asserting the sleep sequence caps at 60 s.
- **Depends on:** A2 (touches the same loop).

### A6 (verify, then fix only if needed) — per-net in-flight catch-up byte bound
- **Context:** the one shared resource a single net CAN still exhaust for all is the heap
  (`-XX:+ExitOnOutOfMemoryError` kills the whole JVM; the known spike class is a BlockFetch
  catch-up burst — §3d, and the 2026-07-15 RCA note in `cloud/relay-fly/fly.toml:109-118`).
- **Task:** read `N2nFollowEngine`'s catch-up batching (batch accumulation around
  `N2nFollowEngine.java:522-606`; the `606b8dfdd` response budget) and VERIFY an explicit per-net
  in-flight **byte** bound exists between fetch and window-flush. If yes: record the bound + line in
  this plan and close the task. If no: add a flush-at-4-MiB byte budget per batch, TDD-first
  (unit test: a synthetic stream of 1 MiB bodies flushes every ≤4 MiB rather than accumulating).
- **Depends on:** nothing. Must complete (either outcome) before B3 (deploy).
- **OUTCOME (concluded):** NO explicit byte bound existed — the only flush trigger was the
  `FETCH_BATCH_BLOCKS = 32` *count* (`flushHotBatchNow`, `N2nFollowEngine.java:474`), which bounds
  in-flight bytes only if every block is small (`32 × ~88 KB ≈ 2.75 MiB` on Praos). Added the byte
  budget per the plan: `FETCH_BATCH_MAX_BYTES = 4 MiB` (`N2nFollowEngine.java:71`) as a second flush
  trigger — the batch now flushes at `min(32 blocks, 4 MiB declared body bytes)`, so a large-block
  catch-up burst cannot materialise an unbounded body set on the shared `-Xmx48m` heap. Byte-aware
  overload `flushHotBatchNow(int, long, int)` (`:466`); declared-size sum via `header.bodySize()`;
  wired at the hot-window buffer flush (`:398`). Regression: `Regression_101_catchup_byte_bound`.

---

## Phase B — fold leios into the one JVM (config/ops) — GATED on A1–A4, A6

No Java changes in this phase. The anycast IP and every port stay the same, so **neither the
darwin-2 producers nor external peers need any config change**.

### B1 — entrypoint: per-net tx-buffer override (closes the one non-expressible item)
- The generic `<NET>_*` loop applies ONE global `RELAY_TX_BUFFER_MAX_BYTES` to every net
  (`cloud/relay-fly/entrypoint.sh:33,101`) while the leios entrypoint reads its own
  (`entrypoint-leios-relay.sh:16`). Both are currently 8388608, so this is a nicety: extend the loop
  to prefer `<NET>_TX_BUFFER_MAX_BYTES` when set (`printenv "${up}_TX_BUFFER_MAX_BYTES"`), falling
  back to the global. Shellcheck-clean (`make shellcheck-check` — every scripts/*.sh AND cloud
  entrypoint must pass if wired into verify-rules).
- **Acceptance:** `RELAY_DRY_RUN=1` (the entrypoint's dry-run mode, `entrypoint.sh:170+`) prints a
  leios `--net` spec byte-identical in keys to what `entrypoint-leios-relay.sh:32` builds today
  (order may differ; compare key sets + values).
- **Depends on:** nothing.

### B2 — fly.toml: one process group, three nets
Edit `cloud/relay-fly/fly.toml`:
1. `RELAY_NETWORKS = "preview,preprod,leios"` (line ~52).
2. Move the two leios `[[services]]` blocks — internal_port 3003 (`:196-210`, keep its
   `handlers = ["proxy_proto"]`, RELAY-9) and 4003 (`:183-191`) — from `processes = ["leios"]` to
   `processes = ["relays"]`.
3. Delete the `leios = "/entrypoint-leios-relay.sh"` line from `[processes]` (`:26-28`); delete
   `cloud/relay-fly/entrypoint-leios-relay.sh` and its Dockerfile COPY line.
4. Keep `JVM_XMX = "48m"` initially (heap live-set at 2 nets is ~16 MiB; leios adds roughly a
   2,760-header window + 8 MiB tx buffer ≈ 12–16 MiB — fits. If a **clean** heap OOM ever appears
   (`ExitOnOutOfMemoryError`, non-137 exit), bump `[env] JVM_XMX` to 56m — REMEMBER: the `[env]`
   value is the effective -Xmx, not the entrypoint default).
5. Do NOT rename the `relays` process group: `SwarmPeers` discovery is scoped to
   `<group>.process.<app>.internal` (`SwarmPeers.java:113-135`); keeping the name preserves swarm
   membership. Post-merge every machine serves all three per-net ports, which is exactly what the
   swarm dials (`RelayService.java:326,345`) — the merged-group topology is sound.
- **Depends on:** B1.

### B3 — deploy, scale, decommission the leios group (ordered, with verification between steps)
1. Update `cloud/relay-fly/scale.sh` FIRST: it spreads per process group (`scale.sh:7-19`) — remove
   the leios group from the spread list (or it will re-clone leios machines).
2. `nix develop -c make relay-fly-deploy` (touches the primary-region machine only), then
   `make relay-fly-scale` (spreads the `relays` group 1/region across fra iad sjc sin nrt gru).
3. **Verify the merged JVM before destroying anything:** startup banner lists 3 nets; per-net
   heartbeat lines ×3; live `/proc/<javapid>/cmdline` shows `-Xmx48m`; `:3003` fan-out answers and
   `:4003` accepts the darwin-2 leios producer dial-in (watch for the carry=true heartbeat);
   preview/preprod tip-arrival lines still flowing.
4. Destroy the 6 leios-group machines: list by metadata
   (`fly machines list -a bean-relays --json | jq -r '.[] | select(.config.metadata.fly_process_group=="leios") | .id'`)
   and `fly machine destroy <id> --force` each. 12 → 6 machines.
5. 45-min restart watch (reuse the exit-event watcher pattern from the OOM fix session): ZERO
   restarts on all 6; RSS on a sampled machine < 120 MiB after an hour.
6. Tag: annotated `deploy/relay-fly/<UTC>` on the exact commit, message = deployment Version ID +
   "one JVM serves preview+preprod+leios; leios group decommissioned (#101)".
- **Rollback (keep this exact recipe in the commit message):** `git revert` the B2 commit →
  `make relay-fly-deploy && make relay-fly-scale` (recreates the leios group from the reverted
  fly.toml; entrypoint-leios-relay.sh restored by the revert). Producers need no change in either
  direction (same IP/ports).
- **Depends on:** B2, A1–A4, A6.

### B4 — docs + bookkeeping
- `cloud/relay-fly/README.md`: 12→6 machines, one process group, per-net fault-isolation summary.
- CLAUDE.md port-map row: note leios relay now shares the relays JVM (ports unchanged).
- Mark task #101 done; note the landing in `lode/plan/relay-sentry-leios-extension.md`.
- `bash scripts/lode-index.sh` + `--check`.
- **Depends on:** B3 verified.

---

## Phase C — sentry ↔ relay: verified difference analysis + merge verdict

**Verdict: do NOT merge the deployables. Unify at the library layer only.** (Full audit 2026-07-15;
summary of the load-bearing facts:)

| Dimension | bean-relays | bean-sentry | Merge consequence |
|---|---|---|---|
| Binary / main | `node-app --relay-mode` → `RelayMain` (routed BEFORE native-crypto init, `Main.java:43-46`) | `sentry-agent` installDist → `SentryMain` (`sentry-agent/build.gradle.kts:14`) | one binary = sentry ships the full node-app closure (ledger/storage/plutus), inflating metaspace exactly where 96m is load-bearing |
| Role | chain fan-out: producer dial-in (cold-vkey auth) → windowed carry → public ChainSync/BlockFetch | mempool capture: inbound TxSubmission2 + outbound peerselection → coordinator/R2/ClickHouse | different protocols dominate; only the transport stack is common |
| Ports | fan-out 3001/3002/3003, dial-in 4001/4002/4003 | inbound 3000/3001/3002/3003 | **same 300x ports by design** (canonical map) — coexist only because the apps have different anycast IPs; a merge must remap one side |
| IPs/DNS | advertises `149.248.207.219` via PeerSharing; producers dial its anycast | dedicated IPs sit in `relays.zw3rkpool.com:3000` (mainnet pool registration!) + `x.zw3rkpool.com:3002` A-records | merging = new app = new IPs = touching mainnet pool DNS + producer dial-in + PeerSharing at once |
| Secrets | none (public cold vkeys only) | coordinator/collector tokens + fleet HMAC | merge puts production pipeline secrets on the diffusion fleet for no gain |
| Memory | ~16 MiB heap live + ~90 MiB native @ 2 nets, -Xmx48m | ~120 MiB RSS @ 4 nets, -Xmx64m | both roles in one 256 MB JVM ≈ 200+ MiB vs the ~150 MiB kill line → forces 512 MB fleet-wide to LOSE isolation |
| Blast radius | forge adoption (block diffusion) | production CNT/DEX mempool feed | each has independently OOM-looped; merged, each incident takes down the other role |

**Library-layer backlog that IS worth doing** (separate from #101; file as individual tasks):
- C1 `N2nDialer` — shared dial+handshake bring-up (~15 hand-rolled sites; deep-review REUSE-7).
  Start with sentry + relay probes.
- C2 shared `procmem` utility + one governor — `ProcessMemory` (node-app) vs `MemoryWatch`'s own
  VmRSS parser (sentry-agent) are two implementations of "read my RSS"; the sentry `MemoryGovernor`
  and relay `RelayMemoryGovernor` (landed with the OOM fix) share the shed math. One low-level home
  serves both and closes SENTRY-3's inbound-shedding gap once.
- C3 shared `jvm-small-vm.sh` shell fragment — the jemalloc/MALLOC_ARENA_MAX/SerialGC blocks are
  near-verbatim in both entrypoints, and the 2026-07-15 incident (fly `[env]` overriding an
  entrypoint default, four inert "fixes") is exactly the drift class a single sourced fragment +
  one documented precedence rule prevents.
- C4 shared seed-DNS expansion/re-resolve (SENTRY-7 vs the relay bootstrap re-resolve).
- C5 do NOT force-merge the two follow cores — `N2nFollowEngine` (windowed carrier) vs
  `CaptureFollow` (tip observer, deliberately holds no chain) have different semantics; the only
  shared extraction worth doing is REUSE-1's pipeline-accounting core.
- C6 doc nit: `cloud/sentry-fly/README.md:49` still says `-Xmx96m`; the entrypoint has been
  `-Xmx64m` since 2026-06-24.

---

## Dependency graph

```
A1 ─┐
A2 ─┼─(all)→ A4 ──┐
A3 ─┘             ├─→ B2 → B3 → B4
A5 (opt, after A2)│
A6 ───────────────┘
B1 ───────────────┘
C1..C6 independent backlog (not gated, not gating)
```

## Risk register
1. **Leios instability (Dijkstra CDDL unfrozen / Musashi respins)** — the reason Phase A gates
   Phase B. Post-A, a leios codec break degrades to a contained per-net churn loop (A5 caps its
   cost). Escape hatch: set `RELAY_NETWORKS="preview,preprod"` and redeploy — leios relay off, zero
   producer-side change.
2. **Heap** — three nets share one -Xmx48m heap; A6 bounds the only known burst class. A clean
   `ExitOnOutOfMemoryError` (non-137) post-merge → bump `[env] JVM_XMX` to 56m (the override IS the
   knob).
3. **Swarm semantics change** — merged group ⇒ the shared `SwarmPeers` list serves all three nets'
   `RelaySwarm`s. Audit says this is sound (every machine serves all three ports) but B3 step 3
   must verify leios swarm follows converge (heartbeat Δ≈0 fleet-wide), not just fra.
4. **Silent degradation** — A4's start-what-you-can must stay LOUD (summary + 10-min reminder);
   fleet-health tooling greps stdout.
