---
type: Report
title: "HE-A4 header-enforce catch-up — from-genesis VRF + nonce-chain over the local preprod ImmutableDB"
---

# HE-A4 header-enforce catch-up (from-genesis VRF + nonce chain)

The [enforce-flip runbook](../runbooks/enforcement-flips.md) §2.1 gates the header
monitor→enforce flip (HE-A4 → HE-A5) on an **accept-side soak**: follow in
`--enforce-validation` across **≥3 epoch boundaries**, **0 false-rejects**. The live
form needs a multi-day testnet follow (owner/infra-gated). This report records the
**offline catch-up** form, which replays the *settled* chain (canonical by definition,
so 0 rejects is the gate) at disk speed over the local ImmutableDB — no network, no
wall-clock days.

## What this validates

The boundary-sensitive half of Praos header validation: the **epoch-nonce reconstruction
from genesis** (the G1 long pole — [oracle-match report](2026-06-16-oracle-match-validation.md)
§2) and **every block's VRF certificate** against it, across **every** epoch boundary and
the **TPraos→Praos era transition**. This is driven by the already-built
[`GenesisVrfReplay`](../../consensus/src/main/java/com/zw3rk/bean/consensus/GenesisVrfReplay.java)
(seeded at η₀ = `Blake2b256(raw preprod shelley-genesis bytes)` via `TPraosVrf.initialNonce`),
exercised by `PreprodGenesisVrfIT` over the local cardano-node ImmutableDB:

```
nix develop -c gradle --no-daemon :node-app:integrationTest \
  --tests "com.zw3rk.bean.node.replay.PreprodGenesisVrfIT" \
  -Dcardano.bean.preprod.immutable=$(pwd)/db/preprod/db/immutable \
  -Dcardano.bean.preprod.vrf.chunks=<N> --offline --console=plain --rerun-tasks
```

Each block: tick any crossed epoch boundaries (`epochNonce = candidate ⭒ lastEpochBlock`),
verify the VRF against the current epoch nonce, then fold the block's contribution into the
evolving nonce and freeze the candidate a stability window before the epoch ends (3k/f for
TPraos+Babbage per erratum 17.3, 4k/f for Conway). A wrong nonce reconstruction or a
forged/invalid certificate makes `verifyAndAdvance` return `false` → the per-block assertion
fails. **Passing across the full chain ⇒ the η fold is correct across every boundary.**

## Results

**Bounded smoke (chunks = 80) — VERIFIED, 0 failures.** From the preprod Shelley η₀, every
non-Byron block's VRF verified through **epoch 7** (≫ the ≥3-boundary bar), crossing the
Byron→Shelley TPraos transition:

| Era (block arm) | Blocks verified |
|---|---|
| Shelley (2) | 21 599 |
| Allegra (3) | 21 598 |
| Mary (4) | 21 660 |
| Alonzo+ (other) | 17 156 |

`tests=1 skipped=0 failures=0 errors=0`.

**Full chain (all 5853 local chunks → epoch 296) — VERIFIED, 0 failures.** From the same
preprod Shelley η₀, **4 849 664 blocks** verified across **~296 epoch boundaries** — Byron→Shelley
→Allegra→Mary→Alonzo→Babbage→Conway to the local tip — including the **TPraos→Praos (Babbage)**
transition and the **Babbage→Conway** freeze-window change (3k/f → 4k/f):

| Era (block arm) | Blocks verified |
|---|---|
| Shelley (2) | 21 599 |
| Allegra (3) | 21 598 |
| Mary (4) | 21 660 |
| Alonzo→Babbage→Conway (other) | 4 784 807 |
| **Total** | **4 849 664** |

`tests=1 skipped=0 failures=0 errors=0` · `BUILD SUCCESSFUL in 21m 10s`. Every block's VRF verified
against the epoch nonce reconstructed purely from genesis — i.e. the η fold (evolve, candidate-freeze
at the era's stability window, epoch tick) is **correct across every one of the ~296 boundaries**,
the component that was the last gate on the header enforce-flip. Reproduce:

```
nix develop -c gradle --no-daemon :node-app:integrationTest \
  --tests "com.zw3rk.bean.node.replay.PreprodGenesisVrfIT" \
  -Dcardano.bean.preprod.immutable=$(pwd)/db/preprod/db/immutable \
  -Dcardano.bean.preprod.vrf.chunks=6000 --offline --console=plain --rerun-tasks
```

**Cross-network — Preview (chunks = 27000, all 26 725 local chunks → epoch 1336) — VERIFIED, 0
failures.** The runbook §2.1 requires **Preprod _and_ Preview**. Preview begins at Alonzo (no
Byron/Shelley/Allegra/Mary), so it complements preprod by exercising the **TPraos→Praos** crossing
on a second network with a different η₀: **4 406 762 blocks** verified from the preview Shelley η₀
(13 012 Alonzo TPraos + 4 393 750 Babbage→Conway Praos) through epoch 1336. `tests=1 failures=0` ·
`BUILD SUCCESSFUL in 23m 6s` (`PreviewGenesisVrfIT`). Combined with preprod: **~9.26M blocks across
every epoch boundary on both testnets, 0 VRF/nonce failures.**

## Live enforce-mode soak (the operational confirmation) — RUNNING

Launched 2026-06-23 on **aarch64-darwin-3.lan** (`~/bean-soak`, PID 13696) from the
`cardano-bean-7bf76c76-darwin-arm64` dist bundle: `BEAN_ENFORCE_VALIDATION=1 --network preview
--snapshot db/preview/db/ledger/115524604` (epoch ~1337). Boot confirmed the enforce posture —
**header: single-peer enforce (halts)**, **phase-1: follow enforce (halts)** — and it is following +
validating headers forward from the snapshot point (catching up to the Preview tip, **0 `header
rejected`**). This is HE-A4 in *true* enforce mode (the HE-A1 halt engaged), complementing the offline
from-genesis evidence above. **Acceptance (owner-monitored, ~3 days):** cross ≥3 epoch boundaries
(1337→1340) with 0 false-rejects → unblocks **HE-A5**. Monitor: `ssh aarch64-darwin-3.lan 'grep -c
"header rejected" ~/bean-soak/soak.log; tail ~/bean-soak/soak.log'`; a process exit (halt) on the
canonical chain is a false-reject to investigate.

## Scope — what this does and does not cover

- **Covered (this run):** the epoch-nonce chain from genesis + every block's VRF certificate,
  across every boundary and era transition — the boundary-sensitive component that was the
  last gate on the header enforce-flip.
- **Slot-local, covered elsewhere:** the KES signature, operational-cert authorization, and
  opcert-counter monotonicity are slot-local (not boundary-sensitive) and are validated by the
  live `HeaderMonitor` — confirmed live over 5 Preview boundaries with `header = 0` divergences
  ([oracle-match report](2026-06-16-oracle-match-validation.md) §2).
- **Leader-stake σ threshold (#57) — decision core + BOTH leadership branches validated against the
  real chain.** `GenesisLeadership.leads` composes the overlay schedule with the stake VRF lottery
  (with a per-epoch `d` overload). Validated over real settled blocks, 0 false-rejects:
  - **overlay branch** — **4 320** real Preview `d==1` blocks (`PreviewGenesisLeadershipIT`);
  - **stake-lottery branch** — **1 117** real preprod `d==0` blocks at epoch 296, σ from the
    snapshot's leadership distribution (RATIFY-cert-proven from-genesis), 0 issuers absent
    (`PreprodSnapshotLeadershipIT`).
  The `0<d<1` exact-rational overlay split is now **also done** (#62): `isOverlaySlot` ports
  cardano-ledger's `ceil(s·d)` step-up gate (exact BigInteger, per-epoch `d`) so a stake slot is
  never misclassified as overlay across the decentralisation transition — unit-tested incl. the
  asc-aligned-stake-slot bug-fix case. So #57 (the leadership-σ half) is complete end-to-end; the
  live soak below additionally validates σ-leadership in *enforce* mode for the modern `d==0` chain.
- **Remaining for a default-on flip (HE-A5):** the live enforce-mode soak (below) crossing ≥3
  boundaries, plus the operational decision to make `--enforce-validation` the default — owner-gated.

## Conclusion

HE-A4's accept-side is now evidenced on **both** halves: the slot-local checks live
(oracle-match report) and the **boundary-sensitive nonce + VRF chain from genesis** offline,
across far more than the ≥3-boundary bar. The remaining open work for the default-on flip
(HE-A5) is the from-genesis σ-threshold wiring and the owner-gated flip itself.
