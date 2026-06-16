# Oracle-match validation — phase-1, phase-2, and G1 cross-boundary

**Date:** 2026-06-16
**Master at writing:** `2113784c`
**Scope:** Drive bean's block validation (phase-1 + phase-2 Plutus) and Praos header
validation (G1) to *exact agreement* with the cardano-node oracle on the live public
networks, so a bean false-reject can never self-inflict a chain split. The governing
goal: "continue until all remaining items are resolved, and we achieve exact match with
the oracle."

---

## TL;DR — status

| Class | Result | Evidence |
|---|---|---|
| **phase-1 `ExtraneousScriptWitnessesUTXOW`** (reg_drep) | ✅ **Fixed + soak-verified** | `9bc1186f`; clean fresh-follow over the 19-divergence range + ~38k slots, 0 divergences |
| **G1 Praos header nonce across epoch boundaries** | ✅ **Fixed (already) + confirmed live** | code matches ouroboros-consensus; byte-identical nonce oracle-compare; **5 live Preview boundaries, 0 header divergences** |
| **nesBcur σ-drift** (leadership past a boundary) | ✅ **Fixed + cross-confirmed** | `2113784c`; header=0 across 5 Preview boundaries (σ checked) |
| **phase-2 `10010×` + tails** (V3 inline-datum, serialiseData, TxId, …) | ✅ **Fixed + soak-confirmed** | `af0a6c22`/`d6085df2`/`be19b38a`; Preprod e293→tip deep-catch-up: **phase2=0** across e293/294/295 (incl. the former 10010× range) |
| **PV10→PV11 hard-fork crossing** | ✅ **Crossed, 0 divergences** | same soak: PV11 **enacted at e294** via governance ("served protocol version now 11.0") |
| **"deep-catch-up floods false positives" (Drift B)** | ✅ **Not reproduced** | 5-boundary Preview catch-up = 0; full Preprod e293→tip catch-up = 0 |

---

## 1. Phase-1: the reg_drep certifying-script gap

**Symptom (live PV11 Preprod soak):** 19 `ExtraneousScriptWitnessesUTXOW` divergences in
slots 125833189–125842340 — bean rejected txs the node accepted.

**Root cause:** `ConwayTx.decodeCertificates` decoded the DRep *registration* certificate
(`reg_drep_cert`, cert tag 16) with **no witness need** — a stale comment claimed
"registration needs no witness." That is true only for stake registration *without* a
deposit (`ConwayRegCert _ SNothing`), **never** DRep registration. So a **script-credential
DRep registration**'s script hash never reached `requiredScriptWitnesses`, and the
extraneous check flagged that script (present in the witness set) as not-needed and
false-rejected the whole tx.

**Ground truth (upstream Conway `getScriptWitnessConwayTxCert`,
`eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs`):**
`ConwayRegDRep cred _ _ -> credScriptHash cred` (and `getVKeyWitnessConwayTxCert` →
`credKeyHashWitness cred`). I audited **all 17 cert tags** against this mapping — tag 16 was
the only gap.

**Evidence chain (no speculation):** the divergent inputs decode to native timelock
`1187b83c`; the lone witness plutusV3 script `84e9f974` has redeemer `purpose=cert`; Koios
`tx_info` showed the cert is a `drep_registration` whose `drep_hex == 84e9f974`. The same
pattern held across all 19 (e.g. `0461a86c`→`670e6a8c`, `8dd520ff`→`8a69b726`).

**Fix (`9bc1186f`):** call `addCredWitness` in case 16 — script cred → certifying-script
need, key cred → vkey need. Regression `Regression_reg_drep_script_credential_witness`
(both branches). Phase-2 already handled it (`Phase2Validator` CERT branch +
`Cert.RegDRep -> r.drep()`, indexing the full cert list by `redeemer.index()`).

**Verification:** a clean fresh-follow soak (Mithril snapshot 125820076, off-heap UTxO built
from the snapshot, chain store empty) replayed the exact 19-divergence range (125833189–
125842340) plus ~50k slots beyond (to 125892958): **0 divergences of any class, 0 exceptions,
all 19 previously-divergent slots followed cleanly.**

> **Process note:** the first verification run was contaminated by *orphaned* `FullNodeMain`
> JVMs (from prior soak task-wrappers that "fail exit 1" but leave the fork alive) writing the
> shared off-heap UTxO. Always `pkill -f FullNodeMain` and confirm exactly one node before a
> clean soak; the result above is the single-node uncontaminated re-run.

---

## 2. G1: Praos header nonce across epoch boundaries

**The correction.** An earlier note claimed bean's header monitor "goes 100%-divergent past
the first epoch boundary." That was a **stale memory description** — the bug was real, was
diagnosed, and was **already fixed**. The real root cause: the last-applied-block (`lab`)
nonce was once derived from each block's *own* hash instead of its *prev-hash*
(`prevHashToNonce(hvPrevHash)`); since `lab` becomes the next boundary's
`lastEpochBlockNonce` and the epoch nonce is `candidate ⭒ lastEpochBlock`, this corrupted
every self-computed η. Fixed in **both** code paths (`0c76bfc8` HeaderMonitor, `fc8b928f`
PeerHeaderValidator), with a regression test.

**Three independent layers of confirmation:**

1. **Code vs reference (decisive).** `PraosNonces.applyBlock` and `tickEpoch` match
   ouroboros-consensus `reupdateChainDepState`/`tickChainDepState` field-for-field:
   - `evolving' = evolving ⭒ vrfNonceValue(output)`
   - `candidate' = (slot+stabWindow < firstSlotNextEpoch) ? evolving' : candidate`
   - `lab' = prevHashToNonce(prevHash)`
   - boundary: `epoch' = candidate ⭒ lastEpochBlock`, `lastEpochBlock' = lab`, evolving/candidate carry over.

2. **Byte-identical nonce oracle-compare (Preprod, within-epoch evolution).** A new gated
   diagnostic (`4360a1f2`, `-Dcardano.bean.nonce.verify.statefile=<state> -Dcardano.bean.nonce.verify.slot=<slot>`)
   bootstraps from an earlier snapshot, follows real blocks, and at the later snapshot's exact
   point compares the live evolved nonces to that node-derived snapshot's stored `PraosState`.
   Bootstrapping from Preprod 125815424 and following ~230 blocks to 125820076, **all five
   fields are byte-identical** to the node's stored nonces (epoch `1996d6d9…`,
   evolving=candidate `e540f039…`, lab `47c2e69e…`, lastEpochBlock `846eebb2…`), 0 header
   divergences. This proves the per-block evolution — the machinery the bug corrupted —
   matches the network over real blocks.

3. **Live cross-boundary soak (Preview, the end-to-end seal).** A deep catch-up from epoch
   **1325** (slot 114559151) to the tip **crossed 5 epoch boundaries (1325→1330)** with
   **header = 0, phase-1 = 0, phase-2 = 0**. Because the live per-epoch σ distribution is
   wired (G1b) with the nesBcur fix (`2113784c`) in, header=0 also confirms the
   **leadership/σ check across boundaries** — so G1 *and* the nesBcur σ-drift fix are
   validated together.

This was the last gate on the G3 header-validation enforce-flip.

> **Logistics finding:** fresh Mithril snapshots (both networks) land *within* the current
> epoch, so a catch-up from one crosses no boundary. A boundary crossing needs either a
> realtime follow to the next boundary (~19h on Preview) **or** a deliberately-preserved
> older snapshot (e.g. the e1325 snapshot reused here). Preview's 1-day epochs make the
> deep-catch-up route fast (~5 boundaries in minutes).

---

## 3. Comprehensive Preprod deep-catch-up — COMPLETE

A deep catch-up from the preserved **PV10 epoch-293 snapshot** (slot 125082980) to the live
Preprod tip (slot 125918186, ~835k slots), monitor mode, master `2113784c`, validated
everything in one pass:

- **PV10→PV11 hard fork** — bean **enacted PV11 at the e294 boundary via governance** (the M6
  HFI), correctly distinguishing header-*signalled* 11 from *enacted* 10→11:
  `⚖️ governance enactment at epoch 294: enacted 1 action(s), served protocol version now 11.0`.
- **G1 cross-boundary** — Preprod boundaries 293→294→295.
- **reg_drep phase-1** (§1) — the slot-125833k range traversed.
- **phase-2** across the PV11 range where the `10010×` / HEAD_LIST / budget divergences lived.

**Verdict: `phase1 = 0, phase2 = 0, header = 0` divergences across the entire range.** The
`10010× → 0` is confirmed (no phase-2 divergences, no tails) — the af0a6c22 / serialiseData /
TxId fixes hold over the real Preprod range, *and* the hard fork is crossed cleanly.

**On the phase-2 forensic captures.** `BEAN_PHASE2_CAPTURE` dumped two `Encountered error
term` scripts (V2-spend `da891f74…`, V3-spend `d0596d20…`, both epoch 294), each with
`resolvedHash == expectedHash` (correct script found). These are **not** divergences: the
BlockValidator counts a phase-2 divergence whenever `r.valid() != bt.valid()` in *either*
direction, and `phase2=0` means bean's verdict matched the chain's `is_valid` for every plutus
tx. So these are bean **correctly failing `is_valid=false` txs** (scripts the chain also
failed) — had either been `is_valid=true`, bean's error would have been a counted divergence.
bean's phase-2 thus matches the node in both directions: it accepts valid scripts and fails
the invalid ones. (The captures are forensic samples — the first error-term script per
language — not error signals.)

---

## 4. Methodology & tooling

- **Chain-as-oracle.** For divergence soaks no separate node is needed: the chain itself is
  the oracle (a block is on-chain ⇒ the node accepted it; bean rejecting any of its txs, or
  failing its header, is a divergence). `BlockValidator` (phase-1/phase-2) and `HeaderMonitor`
  (G1) run in **monitor mode** — they log divergences and never reject, so a soak can confirm
  agreement before any enforce-flip.
- **Deep-catch-up confound ("Drift B").** A prior concern was that deep catch-up "floods false
  positives" (off-heap UTxO drift / immutable-ahead gap). The gap-apply fix (`1b98b14d` — apply
  already-held blocks to the ledger so the overlay never lags) addressed the resume scenario,
  and a *fresh* deep catch-up applies every block in order. **Not reproduced this session:** the
  5-boundary Preview catch-up and the Preprod catch-up (to ~e294) are both flood-free.
- **nonce-verify diagnostic (`4360a1f2`).** Reusable, off-by-default: compare live evolved
  nonces to any node-derived snapshot's stored `PraosState` at its exact point.
- **Snapshot-pair evolution check.** Two node-derived snapshots straddling a range let you
  verify per-block evolution offline-of-oracle (the snapshots *are* the oracle).

---

## 5. Infrastructure (darwin-1)

The soak box (`aarch64-darwin-1.lan`, root SSH key login) was cleaned up: two **stalled**
(0% CPU, abandoned, no captured output) bean soaks on stale snapshots (PV10 e293; Preview
e1325) + their Gradle daemons were killed; the Preprod cardano-node **oracle was stopped**,
freeing **9.5 GB**. The repo was updated to master `2113784c` via git-bundle (reusing the
preserved e1325 Preview snapshot), and the **Preview cross-boundary soak** (§2.3) was launched
there. The local box runs the **Preprod comprehensive soak** (§3). Both on identical master.

---

## 6. Remaining

- **G3 enforce-flip** (header validation monitor→enforce) is now unblocked by the G1
  cross-boundary confirmation — owner/soak-gated.
- **CONS-2 enforce-flip** (block phase-1 monitor→enforce) is supported by these clean soaks
  (`BEAN_ENFORCE_VALIDATION=1`) — owner-gated.
- Phase-2 remains **monitor-only** by design until node-verified; these soaks (verdict matches
  `is_valid` in both directions across e293→tip + 5 Preview boundaries) are the evidence base.
- Longer multi-epoch / mainnet soaks remain valuable as ongoing regression coverage.

## References

- Commits: `9bc1186f` (reg_drep), `4360a1f2` (nonce-verify diagnostic), `1b98b14d` (gap-apply),
  `0c76bfc8`/`fc8b928f` (lab-nonce fix), `af0a6c22` (V3 inline-datum), `d6085df2`
  (serialiseData canonical), `be19b38a` (V1/V2 TxId), `2113784c` (nesBcur).
- Upstream: cardano-ledger Conway `TxCert.hs` (`getScriptWitnessConwayTxCert`);
  ouroboros-consensus `Ouroboros/Consensus/Protocol/Praos.hs`
  (`reupdateChainDepState`/`tickChainDepState`).
- See also: `lode/research/crypto/praos-nonce.md`, the Phase-2 divergence-forensics runbook.
