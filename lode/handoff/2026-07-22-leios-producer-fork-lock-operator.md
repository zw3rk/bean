---
type: Report
title: Leios producer fork-lock — operator handoff (resync now + veto deploy)
date: 2026-07-22
---

# Leios producer is fork-locked — operator recovery handoff

**For the node operator.** The **leios** block producer on **darwin-2** (`~/bean/leios/`, port
reverse-tunnelled to `65.108.201.157` = `x86_64-linux-1.zw3rk.com`) is stuck on a **private fork** and
cannot rejoin the Musashi network on its own. This is the **leios-512 fork pathology recurring**
(see `lode/research/consensus/2026-07-21-leios-512-block-fork-rca.md`, memory
[[leios-512-block-fork-rca-framing-ruled-out]]). It needs a manual resync (§ Procedure 1). A durable
prevention deploy is § Procedure 2.

## What is happening (evidence, 2026-07-22 ~02:45 UTC)

Probed live with the new fork tools (`make am-i-forked` / `make net-fork-scan`) + a read-only look at
`~/bean/leios/node.log`:

- **Producer tip is frozen** at **block 69221, slot 1820677** (hash `19ff8c5a…`), unchanged across
  repeated probes over minutes.
- **The network moved on:** the Musashi node `leios-node.play.dev.cardano.org:3001` is at block ~69199
  / **slot ~1824296** — a *later* slot but *fewer* blocks.
- `make am-i-forked --producer leios:65.108.201.157:3003:164 leios:leios-node.play.dev.cardano.org:3001:164`
  → **`VERDICT: AHEAD — producer 69221 vs network 69198 · ⚠ possible private fork`**.
- The producer's **relay** (`149.248.207.219:3003`, the `:4003` upstream it dials) is **on canonical**
  (matches the Musashi node block-for-block) — so *diffusion is fine*; only the producer's own chain has
  diverged.
- `node.log` is **live** (growing, CPU ~11%) — the process is **not** crashed or wedged. It logs, every
  slot: `⚒️ not leading slot N: bean tip 1820677 behind network 1824296 (net signal fresh) — catching up
  before forging`. Leios side is also stalled: `votes cast=0`, `expired-backlog=13666`.

## Diagnosis — a fork-choice adoption deadlock (NOT a crash, NOT active over-forging)

The producer **correctly declines to forge** (it knows its tip's slot is behind wall-clock). But it
**cannot adopt** the canonical chain, because canonical has **fewer blocks** (69199 < 69221) and bean's
chain-selection is **longest-chain-by-block-number** (`ChainOrder.preferCandidate`) — which refuses to
switch to a *shorter* chain even though canonical is *fresher in slot*. Bean's earlier private fork
**over-produced** blocks (20 pools forging densely with no competition), inflating its count above what
the real (sparser) network yields — so canonical will not overtake 69221 for a long time, and the node
stays locked. **Only a resync clears it.**

## Procedure 1 — IMMEDIATE recovery (resync the leios producer)

Un-sticks the node now. **Touches ONLY leios** — the unique `--target …:164` marker never matches the
co-located preview/preprod producers. On darwin-2:

```sh
ssh darwin-2
# 1. Stop ONLY the leios producer (unique marker — preview/preprod have no --target, untouched):
pkill -f 'leios-node.play.dev.cardano.org:3001:164'
sleep 5
# 2. Abandon the fork — wipe leios chain data (magic-164 is snapshot-less → clean from-genesis re-sync):
rm -rf ~/bean/leios/db/leios
# 3. Do nothing else. leios-supervisor.sh (the nohup while-loop) respawns within ~20s and re-syncs.
tail -f ~/bean/leios/node.log     # expect: "[supervisor] starting leios producer :3003" → chain-sync from origin
```

- This is exactly the supervisor's own `NETWORK RESET` recovery (`ops/darwin-2/leios-supervisor.sh:50-52`),
  run manually.
- **Expect a from-genesis re-sync of ~69k leios blocks — tens of minutes** (peer-bound; it forges
  nothing until caught up, which is correct). Do **not** restart repeatedly during the sync.
- If the node fails to take the DB lock / crash-loops, the supervisor's single-writer guard
  (`:62-72`) reaps orphans — but confirm only one `…:164` JVM exists: `pgrep -fl ':3001:164'`.

### Verify recovery
Once it has caught up, from your laptop:
```sh
make am-i-forked NET_ARGS="--producer leios:65.108.201.157:3003:164 leios:leios-node.play.dev.cardano.org:3001:164"
```
Expect **`VERDICT: AGREED`** (producer tip = network tip, same hash). `AHEAD` means still forked;
`BEHIND` means still catching up (wait). NB: `65.108.201.157` is the producer's tunnelled port —
`149.248.207.219` is its *relay* (already on canonical, not a useful producer check).

## Procedure 2 — DURABLE prevention (deploy the ahead-fork veto: monitor → enforce)

The current bundle `cardano-bean-d69480183-darwin-arm64` **predates** the `--forge-veto-ahead-fork`
fix. Shipping a current-master bundle with the veto stops the producer from building the dense private
fork in the first place (it freezes its own tip when ahead, letting canonical overtake and reclaim via
the normal reorg — no resync). **Read the caveats before enforcing.**

```sh
# 1. Build a current-master darwin-arm64 bundle (on a darwin-arm64 host, from master ≥ commit 6c1e52649):
make dist                                  # → dist/cardano-bean-<sha>-darwin-arm64  (jars + crypto libs + JDK)

# 2. Ship it to the box (bundle is shipped separately from the ops scripts):
rsync -a dist/cardano-bean-<sha>-darwin-arm64 darwin-2:bean/

# 3. Edit ops/darwin-2/leios-supervisor.sh IN GIT (never hand-edit on the box):
#    - BUNDLE=$BASE/cardano-bean-<sha>-darwin-arm64            (line ~25)
#    - add to the java args:  --forge-veto-ahead-fork monitor  (or export BEAN_FORGE_VETO_AHEAD_FORK=monitor)
#    Commit the change.

# 4. Deploy the scripts + tag (deploy.sh ships scripts only, rsync+tag; it does NOT restart the node):
bash ops/darwin-2/deploy.sh darwin-2

# 5. Restart leios to pick up the new bundle+flag (respawned by the supervisor):
ssh darwin-2 "pkill -f 'leios-node.play.dev.cardano.org:3001:164'"

# 6. MONITOR — watch for the veto's dry-run over a flood/drought window:
ssh darwin-2 "grep -a 'ahead-fork-veto MONITOR' ~/bean/leios/node.log | tail"
#    Each line is a forge the veto WOULD skip. Cross-check against real ahead-fork episodes
#    (make am-i-forked showing AHEAD). Confirm the monitor fires on real forks with NO false positives.

# 7. Only after a clean monitor window, flip to enforce: edit leios-supervisor.sh
#    --forge-veto-ahead-fork enforce, commit, deploy.sh, restart (step 5).
```

### Caveats — do NOT over-trust the veto (WARN)
- **Prevention, not a cure.** The veto stops the producer forging *ahead*; it does **not** rescue an
  already-locked fork. Procedure 1 (resync) is still required for the current incident.
- **Drought-gated.** The veto fires only when *ahead* **and** a delivery-drought is detected
  (`MultiPeerFollower.networkPartitionSuspected`). The 512/current fork's trigger is a follow-stall
  drought, so it applies — **but** the *adoption-side* deadlock (bean refusing a shorter-but-fresher
  canonical while receiving fresh signal) is a **separate gap the veto does not close**. A real fix
  (a fork-choice rule that prefers the fresher-slot chain when >k behind wall-clock, or a bound on
  private-fork depth) is a **documented follow-up, NOT shipped.**
- **`enforce` can skip a legitimate forge** on a false positive — hence the monitor gate first.
- The veto is behind an INDEPENDENT flag; it does not change the existing `forge.partitionVeto=monitor`
  already in the launch args.

## What NOT to do
- Do **not** `pkill -f FullNodeMain` — that kills all three producers. Use the `…:164` marker.
- Do **not** hand-edit scripts on darwin-2 — edit in `ops/darwin-2/`, commit, `deploy.sh` (memory
  [[darwin2-ops-git-tracked]]).
- Do **not** `enforce` the veto without a clean monitor window.
- A plain restart WITHOUT the `rm -rf db/leios` will just **resume the frozen fork** — the wipe is
  what abandons it.

## Read-first
- RCA: `lode/research/consensus/2026-07-21-leios-512-block-fork-rca.md`
- Fix plan: `lode/plan/forge-veto-ahead-on-private-fork.md`
- Ops: `ops/darwin-2/README.md`, `ops/darwin-2/leios-supervisor.sh`
- Fork tools used to detect this: `make am-i-forked` / `make net-fork-scan` / `make diverge`
  (`lode/plan/network-fork-visibility-and-adoption.md`)
