---
type: Review
title: "REVIEW — Praos chain selection (rule 11 reconciliation)"
---

# REVIEW — Praos chain selection (rule 11 reconciliation)

Two independent passes over `IntersectMBO/ouroboros-consensus` **`main`**
(`raw.githubusercontent.com`, 2026-06-14). Pass 1 produced the full
[chain-selection.md](chain-selection.md); pass 2 independently re-fetched source to
confirm/refute the four safety-critical claims that gate the comparator (the #1 plan
risk: a wrong tiebreak silently follows minority forks). **All four CONFIRMED verbatim,
no refutations.**

| # | Claim | Verdict | Evidence |
|---|-------|---------|----------|
| 1 | Tiebreak value = the **raw VRF output** (`certifiedOutput . hbVrfRes`), NOT a hash, NOT the leader value `Blake2b256("L"‖output)`, NOT the 80-byte proof | **CONFIRMED** | `pTieBreakVRFValue = certifiedOutput . hbVrfRes . headerBody`, with the source comment "the 'unified' VRF value, **prior to range extension**" (Shelley/Protocol/Praos.hs); field type `ptvTieBreakVRF :: VRF.OutputVRF` (Common.hs) |
| 2 | **Lower** VRF output preferred | **CONFIRMED** | `(compare \`on\` Down . ptvTieBreakVRF) ours cand`; the `GT` case is annotated `-- ours has better VRF`. `Down x \`compare\` Down y == GT` iff `x < y`, so a smaller output wins (Common.hs `comparePraos`) |
| 3 | opcert (`issueNo`) tiebreak armed iff **slot AND issuer equal** | **CONFIRMED** | `issueNoArmed v1 v2 = ptvSlotNo v1 == ptvSlotNo v2 && ptvIssuer v1 == ptvIssuer v2`, comment "Only compare the issue numbers when the issuers and slots are identical" (Common.hs) |
| 4 | Conway → `RestrictedVRFTiebreaker 5`; pre-Conway → `UnrestrictedVRFTiebreaker` | **CONFIRMED** | `shelleyVRFTiebreakerFlavor \| isBeforeConway = UnrestrictedVRFTiebreaker \| otherwise = RestrictedVRFTiebreaker 5` (Shelley/Ledger/Config.hs) |
| + | block number compared **before** the tiebreaker | **CONFIRMED** | `Ord (SelectView p)`: `compare = mconcat [compare \`on\` svBlockNo, compare \`on\` svTiebreakerView]` — left-biased (Abstract.hs) |

## Reconciled implementation flags (carried into A2/A3)

1. **The `Down` inversion is load-bearing and counterintuitive.** The numerically
   *smaller* raw VRF output wins. The Java comparator MUST invert the natural
   byte/integer comparison. Getting the sign wrong silently flips selection on every
   tie — a fork-causing bug most unit tests miss. Pinned by F2 (differential vs
   cardano-node) and explicit per-clause unit tests in A3.
2. **Two different "slot" conditions — do not conflate.**
   - opcert arming requires **exact slot equality** (and equal issuer).
   - the VRF tiebreak fires across **different but close** slots: `|slotₒᵤᵣₛ − slot_cand|
     ≤ 5` (unsigned-safe). The VRF tiebreak is NOT restricted to identical slots.
3. **Tiebreak value ≠ bean's documented leader/nonce VRF derivations.** bean's
   CLAUDE.md describes `leaderValue = bytesToNatural(Blake2b256("L"‖output))` and the
   nonce double-hash — those are for *leadership/nonce*, not chain selection. Chain
   selection uses the **raw** `certifiedOutput`. If a comparator fed the leader value
   or a hash into the tiebreak it would diverge from upstream — A2 extracts the raw
   output (header_body field 5) specifically for this.
4. **Block-number precedence is absolute.** The VRF/opcert tiebreaker is consulted
   only at equal block number; the `SelectView` comparator compares block number first
   and short-circuits.

## Residual caveats (flagged, not blocking)

- Line numbers are `main`-tip as of 2026-06-14, not pinned to a SHA. If a frozen
  citation is needed, record `git log -1` of the cited files.
- The 64-byte-output / 80-byte-proof byte widths are bean's own verified-against-live
  facts (CLAUDE.md), consistent with the `OutputVRF` type; the *derivation path*
  (`certifiedOutput . hbVrfRes`, no extra hashing) is sourced verbatim.
- The Peras `weightedSelectView` path was not characterised in detail — it is
  irrelevant on current Cardano (empty weight snapshot) and explicitly out of scope;
  bean implements the empty-Peras (block-number → Praos tiebreaker) path.
