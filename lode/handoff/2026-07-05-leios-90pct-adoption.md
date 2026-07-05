---
type: Report
title: Leios 90%-adoption goal — lever stack landed, multi-writer blocker fixed, win-rate measurement pending
date: 2026-07-05
---

# Leios 90%+ block-adoption — landing state & pickup

Goal (armed via `/goal`): drive bean to 90%+ KleioScan-verified block adoption on preview/preprod/leios
by landing the forge-latency + tip-currency lever stack, each with +/− + regression tests.

## Landing state
- **master `42ad32206`** (linear ff). Producer leios bundle deployed = `cardano-bean-f7ee355ad`
  (the lever stack); the db-lock bundle (`42ad32206`) is **built into master but NOT yet deployed**.
- Not pushed to origin. preview/preprod producers unaffected + landing normally.

**2026-07-05 current-state addendum:** this handoff's landing state is historical. Current local
`master` has advanced to `59ab02f23`, and the darwin-2 lockstep bundle is
`cardano-bean-5252b24d3`. Later source/test-backed landings now include #110 upstream diversity
floor (`d5df8e24c`), #141 announce-first (`48091f381`), #142 monitor guard preservation
(`9b37fff0d`), #143 VRF-aware forge gate (`21f0803f0`), #144 slow churn (`bbafdaa17`), #147 wider
relay fan-out (`3c5a913b2`), #146 body-fetch latency (`5252b24d3`), and #148 sub-ms forge metrics
(`53552c6f7`). Treat any older #110 pickup wording below as superseded by this addendum. This
does **not** close σ-credit-all-20 (#167/#126), EB-body persistence/follow, or a measured 90%+
adoption claim.

## Accepted (artifact-backed) state
All landed RED→GREEN with +/− + regression, integrated by ff, and (except the db lock) deployed:
- **L1 #129** skip `isLeader` on VRF-cache hit · **L2 #133** single tip read · **L5 #136** parallel
  schedule build (2.5× measured) — forge-speed levers.
- **#137** from-genesis η/σ: `no_eta` **75%→0 verified live** (η-freeze fix); σ-credit fix present but
  see blocker below.
- **#138** relay-egress re-anchor stability: **verified live** — forged 133831 got **np=2792 pulls,
  rp=1** (diffusion emphatically works; was 0).
- **#139** multi-writer db corruption **permanently closed**: db `FileLock` (`LsmUtxoStore.acquireDirLock`,
  2nd writer fails fast before any delete) + supervisor/bean-node `pkill -f "$MARK"` before every launch.

## The real blocker that was hiding as "catch-up thrashing" (RCA a09faa6f)
The leios "from-genesis catch-up thrashing / stale-intersect" was a **measurement artifact**. Actual
cause: **orphaned old-bundle leios JVMs (PIDs 8187=`64d6cf9e2`, 66487=`edd56bb09`) never killed on
redeploy** + the UTxO LSM had **no exclusivity lock** → 3 processes wrote one `db/leios` →
`deleteRunFilesNotIn(dir, Set.of())` unlinked each other's runs → 190× `NoSuchFileException` crash-loop;
the intended `f7ee355ad` node could never own `:3003`. The "tip bounce 3030844↔3033345↔1312005" was 3
processes interleaving one `node.log`. **Fixed** (P0 ops: killed orphans via the `:164` marker,
preview/preprod untouched, wiped the corrupted db, clean single-writer restart). The from-genesis path
itself is healthy: bean caught up 2.57M→3.21M and **now holds the live tip** (~1 slot/s Musashi),
single writer, `NoSuchFile=0`.

## UPDATE — forge-on-fork fix DEPLOYED + first post-fix win (2026-07-05)
The fork-choice fix landed: **`--abandon-equal-height-fork`** flag (master `7ae6c3c69`; ops bundle
`cardano-bean-darwin2-ops-20260705T050955Z`, deployed to darwin-2 leios, single-writer + db-locked).
RCA a9cd5e67 root cause: the #171 equal-height self-abandon was gate-disabled for a relayed producer
(`FullNodeMain.java:2269 cfg.relays().isEmpty()`); the flag re-enables it for leios only (preview/preprod
unchanged, verified). **Result:** post-fix forges **133981 ADOPTED (first post-fix win) / 134000 ORPHANED
= 50%**, up from 1.3% (3/231). INCONCLUSIVE: tiny sample (2-pool sparse forges), 134000 still forged-on-fork
(reorg depth 23 — abandon didn't catch it), abandon-firing not yet log-verified. The 50k-block reorgs at
restart were catch-up transients (settled; bean stable at tip 3,218,668). **Remaining to 90%:** σ-credit-all-20
(#167/#126 EB bodies → forge frequency + larger sample), Lever 1 `--peer-rank tip-delivery` + widen Musashi
peers (#110), verify the abandon fires, and a longer soak. See task #124.

## THE definitive 90% blocker (measured 2026-07-05, post-recovery)
bean is current + single-writer + **diffusing well** (block 133963 got **1120 pulls**), yet its 3
post-recovery forges (133948/133950/133963) **all ORPHANED — hash-proven NON-canonical** (bean's hash
≠ KleioScan canonical at each height). Smoking gun: bean **reorgs right after each forge** (rollback
depth 14/60/34) to the canonical heavier chain. **bean forges on a minority FORK** (diverged 14-60
blocks back) — "current" in slot number but on the WRONG BRANCH. Diffusion is NOT the blocker;
**chain-selection / fork-choice** is. Likely the σ-undercount (2/20 pools → wrong Praos chain-weight →
prefers a fork) or a multi-peer follow that locks onto a fork. RCA a9cd5e67 in flight; candidate fixes:
σ-credit-all-20 (EB bodies #167/#126), a chain-selection fix, or adopt-best-canonical-then-forge (#101).

## Blockers / pickup points
1. **σ credits only 2/20 bean pools** — caps how *often* bean forges (not the win *rate*). Root cause:
   the from-genesis fold lacks the **EB *bodies*** carrying the 18 EB-standalone-tx delegations (#173
   decodes the form; #167/#126 is the EB-body-persistence/follow gap). This is the next code lever for
   more forges. bean still has 83 leader slots/epoch on the 2 credited pools — enough to measure the
   win rate.
2. **Win-rate measurement pending** — post-recovery bean was current with its **next leader slot at
   ~3210822** (~19 min out at report time). The authoritative signal is `forge-adoption-decided-leios.csv`
   (KleioScan full-hash) + `forge-diffusion-leios.csv` `relay_n_pulls`, NOT the follow-back
   `ForgeAdoptionTracker`. Monitor `bizhr3k8w` was watching for that forge + verdict.
3. **Deploy the db-lock bundle** — a clean *locked* restart with `42ad32206` (adds only the lock +
   supervisor hardening; no forge/follow change) once the current soak has measured the win rate.
4. **P1 EB-body follow crash (#126)** — `IllegalStateException: no EB body for DemoPoint(slot=3106011)`
   on the follow thread; the true sustained-long-follow residual after P0.

## Verification already run
- `:consensus:test` / `:ledger-conway:test` / `:ledger-dijkstra:test` / `:node-app:test` / `:storage:test`
  all green across the levers (the 10 pre-existing #130 node-app failures are unrelated).
- Live: `no_eta` 0, `NoSuchFile` 0, single leios JVM, fold tracking the live tip, np=2792 diffusion.

## Next safe move
Read `bizhr3k8w` for the first post-recovery forge verdict. If ADOPTED → the stack works end-to-end;
then deploy the `42ad32206` db-lock bundle (clean locked restart) and start the σ-credit-all-20 work
(EB-body availability, #167/#126). Do **not** re-churn the live node; it is current and single-writer.

Read-first: `lode/research/performance/forge-cross-network-behavior.md` (tip-currency is the win-rate
driver), `lode/research/performance/forge-latency-levers.md`, tasks #124/#126/#137/#138/#139.
