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

   These poll the **same authoritative oracles** (Koios / KleioScan) as `make forge-winrate`, so they
   broadly AGREE with it — they are a fast heartbeat, not a rival truth. They are only *provisional*
   because they classify off a greppable `node.log` tail (rotatable/truncatable) with an ad-hoc
   `now`-slot and a coarser grace, and have no idempotent cache — so at the margins (fresh/rotated
   forges) they can differ from the authoritative CSV. Treat their ✅/orphan events as a live signal;
   trust `make forge-winrate` for the number.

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

<!-- SAMPLE_RUN -->

## Verification

- `:node-app:test --tests ForgeWinRateSummaryTest` — green (window slice + backward-compat).
- `shellcheck scripts/forge-winrate.sh` — clean.
- Live dry run below (real darwin-2 pull + Koios/KleioScan), first-run cache population.

Do NOT ff/deploy without owner go.
