---
type: Report
title: "Authoritative win-rate monitor (make forge-winrate) + fate-source reconciliation - 2026-07-06"
---

# Authoritative win-rate monitor + fate-source reconciliation (#161)

Branch: `forge-winrate-monitor-161` (off master `f5404a56c`). NOT ff'd / deployed.

## What landed

- `make forge-winrate` (Makefile `forge-winrate:`) → `scripts/forge-winrate.sh` — a repeatable,
  one-command AUTHORITATIVE win-rate monitor for all three producers.
- `ForgeWinRateSummary.ofWindow(verdicts, window, lossKinds)` + a `--window N` flag on
  `ForgeAdoptionAuthoritativeMain` (the A4 #152 generator) — the printed headline is narrowed to the
  most recent N forges (0 = all) while the full verdict list is still written to the cache. TDD:
  `ForgeWinRateSummaryTest.windowScoresOnlyTheMostRecentForges` +
  `windowLargerThanInputOrNonPositiveMeansAll`.

The script does NOT re-implement any verdict logic: per net it (1) `scp`s the latest
`forge-metrics-<net>.csv` from darwin-2, then (2) runs A4's generator
(`:node-app:forgeAdoptionAuthoritative`), which asks the #150 `ForgeAdoptionOracle` (Koios for
preview/preprod, KleioScan for leios) the on-chain fate of every SETTLED forged block, and prints the
rolling summary (win rate, landed/orphaned/pending, inherent-vs-fixable split). Terminal verdicts are
cached in `reports/forge-csv/forge-adoption-authoritative-<net>.csv` (the same dir
`regen-forge-pdfs.sh` maintains), so re-runs only hit the oracle for newly-settled forges.

Remote CSV layout (verified on darwin-2): preview `~/bean/forge-metrics-preview.csv`, preprod
`~/forge-metrics-preprod.csv`, leios `~/bean/leios/forge-metrics-leios.csv`.

## The three fate sources — reconciled

There are three ways bean's forge fate gets measured. They must not be confused; only ONE is
authoritative.

1. **AUTHORITATIVE — `make forge-winrate`** (this monitor). A4's #152 generator over the persistent
   `forge-metrics` CSV, joined to the #150 Koios/KleioScan oracle, with a settle window (a forge
   younger than `--settle-slots` from tip is PENDING, never a false ORPHANED) and an idempotent,
   CI-able cache. Pending is excluded from the denominator (`win = landed / (landed + orphaned)`).
   This is the number to trust and the one that matches Koios/KleioScan.

2. **PROVISIONAL — the live darwin-2 fate loops.** Two `nohup` while-loops run on the box:
   - `~/bean/watch-forge-adoption.sh` — greps `forged block …` out of the preview `node.log`, POSTs
     the hashes to `preview.koios.rest/api/v1/block_info`, classifies ADOPTED/orphaned/pending, and
     appends a tally to `~/bean/forge-adoption.log`.
   - `~/bean/leios/watch-forge-adoption-leios.sh` — reads `forge-metrics-leios.csv`, pulls the
     canonical chain from `kleioscan.com/api/leios`, compares by block_no, and writes decided verdicts
     to `forge-adoption-decided-leios.csv` (which `regen-forge-pdfs.sh` already consumes).

   Both poll the same authoritative oracles (Koios / KleioScan) as `make forge-winrate`, but they are
   only a heartbeat, NOT a rival truth -- and one is currently **broken**, which a live cross-check
   made concrete:

   - **leios watcher -- AGREES.** Its running tally (`forge-adoption-leios.log`) reads
     `ADOPTED=22 ORPHANED=294 adoption_rate=6%` over 316 forges; `make forge-winrate` independently
     scores leios at **7% (21/315)**. Same KleioScan truth, same number.
   - **preview watcher -- BROKEN, false 0%.** Its tally reads `ADOPTED=0 orphaned=98 adoption_rate=0%`
     while `make forge-winrate` scores preview at **57% (199/349)** against the same Koios. RCA: it
     greps the ~98 most-recent forge lines from a rotated `node.log` (their hashes ARE valid -- present
     in `forge-metrics-preview.csv`), then POSTs **all 98 hashes in one** `block_info` request; Koios
     rejects/truncates the oversized batch, the watcher's malformed error-guard
     (`[ -z "$resp" ] || [ "$resp" = "[]" ] && ... grep error`, wrong precedence) fails to catch it,
     and every block falls through to "orphaned" -> a false 0%.

   So the loops are provisional at best (grep off a rotatable `node.log`, ad-hoc `now`-slot, no settle
   window, no idempotent cache) and demonstrably capable of a false 0% (preview). Treat their
   check/orphan events as a live signal only; trust `make forge-winrate` for the number.

3. **BROKEN (already fixed) — the in-node follow-back ledger.** `ForgeAdoptionTracker` (the
   `📥 [adoption] … ADOPTED/ORPHANED` log) is the "follow-back" monitor that reported ~0%. This was
   the #149 RCA: the original "follow it back from the upstream by hash" design folded every canonical
   self-forge into ORPHANED (ChainSync never re-delivers a block you already hold), while Koios showed
   ~80% on preprod. #151 re-based that verdict on bean's own local-canonical chain, and #152 made the
   forge report headline the authoritative Koios/KleioScan rate. `make forge-winrate` is the operator-
   facing surface of that #152 fix.

Decision: **option (b)** — `make forge-winrate` is the single authoritative source; the on-box loops
are documented as a fast provisional signal that already reads the same oracle. No behavioral change
to the loops is needed (they do not read the disagreeing follow-back ledger — they read Koios/
KleioScan, which is what *disagreed with* the broken follow-back). The script's own footer prints this
reconciliation so an operator running it can never mistake the loops for the authority.

## Sample run

Real `make forge-winrate` run (2026-07-06, live darwin-2 pull + Koios/KleioScan, exit 0):

```
== cardano-bean AUTHORITATIVE on-chain win rate . window=all forges . settle=120 slots ==
source: #150 oracle -- Koios (preview/preprod) + KleioScan (leios)

network=preview  authoritative on-chain win rate: 57% (landed 199 / decided 349)
  landed=199  orphaned=150  pending=1  (total forged 350)
  losses: inherent(VRF slot-battle/dominant-run)=29  fixable(propagation forge-on-fork)=121  unclassified=0

network=preprod  authoritative on-chain win rate: 61% (landed 121 / decided 200)
  landed=121  orphaned=79  pending=1  (total forged 201)
  losses: inherent(VRF slot-battle/dominant-run)=29  fixable(propagation forge-on-fork)=50  unclassified=0

network=leios  authoritative on-chain win rate: 7% (landed 21 / decided 315)
  landed=21  orphaned=294  pending=1  (total forged 316)
  losses: inherent=0  fixable=0  unclassified=294   (run make forge-graphs for the leios loss split)
```

None is ~0% (the broken-follow-back symptom) and each matches the oracle. Recent-window rates
(`WINDOW=30`): preprod 62%, preview 41%, leios 18%. The task's rough estimates (preprod ~80%,
leios ~50%) predate this measurement -- the numbers above are what Koios/KleioScan say today, and the
leios 7% is confirmed by the on-box KleioScan watcher's own 6% tally.

## Verification

- `:node-app:test --tests ForgeWinRateSummaryTest` — green (window slice + backward-compat).
- `shellcheck scripts/forge-winrate.sh` — clean.
- Live dry run below (real darwin-2 pull + Koios/KleioScan), first-run cache population.

Do NOT ff/deploy without owner go.
