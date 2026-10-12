---
type: Plan
title: "Re-enabling the follow-path leader-stake check (#156) — monitor-then-enforce"
---

<!--
Copyright 2026 zw3rk pte. ltd.
Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
SPDX-License-Identifier: Apache-2.0
-->

# Re-enabling the follow-path leader-stake check (#156)

`PeerHeaderValidator`'s leader-stake threshold on **followed** headers is disabled in production on
two networks:

| network | flag | since | preceded by |
|---|---|---|---|
| mainnet (node-1) | `-Dcardano.bean.peer.leadership.off=true` | 2026-08-02T10:00:50Z | 9.5 d frozen at tip 193280643, rejecting slot 193280677 |
| preprod (darwin-2) | same | 2026-08-03T02:26:09Z | 8.9 d frozen at tip 129267184, rejecting slot 129267197 |

A consensus safety control is therefore off on two live networks, indefinitely. This plan is how it
goes back on. **Do not flip the default in code**: the flip is a deploy-time `-D` change, per
network, gated on evidence.

## ⚠ Standing risk: node-1's kill-switch does not survive a reboot

node-1 carries the flag in a **runtime-only** systemd drop-in:

```
/run/systemd/system/zw3rk-bean.service.d/10-unwedge-156.conf
[Service]
Environment="JAVA_TOOL_OPTIONS=-Dcardano.bean.peer.leadership.off=true -Dcardano.bean.header.diag=true"
```

`/run` is a tmpfs. **A reboot silently removes it and mainnet comes back up in ENFORCE**, with the
same σ pipeline that wedged it for 9.5 days. That is not a rollback path — it is the default
outcome of any power event, kernel update or host maintenance. Until Gate 3 completes, either

- persist the same setting under `/etc/systemd/system/zw3rk-bean.service.d/` (survives a reboot,
  and is removed deliberately when Gate 3 says so), **or**
- accept that any reboot re-arms the wedge, and treat "did node-1 reboot?" as a monitored condition.

The first is strictly better. It is an owner action; nothing here is authorised to change node-1.

## Gate 0 — offline, met

- `Regression_156_poolreap_orphaned_delegation_sigma_total` (σ-6) red → green.
- `:ledger-conway:test :consensus:test :node-app:test` green, no existing assertion weakened.

## Gate 1 — the wedge header, replayed offline — DONE, and it corrects this plan

`Regression_156_mainnet_wedge_header_leadership` (`:node-app:test`, evidence-gated on
`-Dbean.evidence.dir`) replays mainnet slot 193280677 against a copy of node-1's own immutable
segments plus the cardano-node ledger snapshot bean bootstrapped from. Three results:

1. **The failing sub-check was the leader-stake threshold.** The op-cert / KES / VRF-certificate
   chain verifies against the epoch-645 η node-1 logged itself
   (`d11338ca62d2ca9720bbe7277b75fcb40eb9ff0015b44170e637642dcef7614f`), for the wedged header
   **and** for the last header it accepted. η, the KES key, the op-cert and the VRF proof are all
   exonerated. Previously this was inferred from "the same pool was accepted 405 slots earlier"; it
   is now shown from the bytes.
2. **σ\* = 0.002554142138** — the exact relative stake at which this header flips from reject to
   admit. Pinned as an equality, so it doubles as a real-data regression on the leader-value and
   `NonIntegral`/`FixedPoint` threshold arithmetic.
3. **The wedge is a marginal-win false-reject, decided by the denominator.** The issuer
   (`d679d78bbfefe7e03e05e7a42f9088075af0f15f501a631c67e64037`) holds
   `54 629 264 107 418` lovelace of active stake in **both** epoch-643 snapshots — an identical
   numerator — while the totals differ: σ(nesPd) = 0.002551034, σ(mark) = 0.002553241. Both sit a
   few parts in 10 000 *below* σ\*. The network admitted the block, so the true total active stake
   at the 644 boundary must have fallen just far enough for σ to cross σ\*. What decides this
   header is `ssTotalActiveStake` **to its fourth significant digit**.

### What Gate 1 did NOT establish — read this before flipping anything

This plan previously assumed σ-6 was the cause. **On mainnet it cannot have been**, and the reason
is timing, not magnitude:

- Leadership in epoch E uses the snapshot frozen at the boundary **into E−1**. Epoch 645's σ is
  therefore the mark bean froze at slot 192844800, the 644 boundary.
- bean bootstrapped from the cardano-node snapshot at slot **192842902** — 1898 slots *before* that
  boundary — so the 644 boundary was the **first** epoch tick bean ever executed on mainnet.
- `LedgerState.tickEpoch` runs `recordedRotate(freezeLiveSnapshot())` **before**
  `reapRetiredPools(...)` (`LedgerState.java:1456,1458`), matching the EPOCH rule's
  SNAP-before-POOLREAP order. σ-6 is orphaned delegations left behind by a **previous** reap.
- The live delegation map is seeded from the snapshot's DState `poolDelegation`
  (`LedgerState.seedDelegations` ← `SnapshotLoader.loadAccounts`), which upstream has already
  cleared for reaped pools — so the bootstrap imports no orphans either.

⇒ **zero σ-6 orphans existed when the σ governing epoch 645 was frozen.** σ-6 is real, is fixed, and
*does* contaminate every mark frozen from the 645 boundary onward (so it matters for epochs ≥ 646)
— but it is **not** the cause of the mainnet #156 wedge, and the "pre-fix σ rejects, post-fix σ
admits" criterion this plan set for σ-6 is not met.

**The cause of bean's under-computed epoch-645 denominator is not yet identified.** Candidates, all
in `freezeLiveSnapshot`'s inputs, none ruled in or out: the reward half (the σ-3/σ-4/σ-5 family,
including the still-open *enacted* gov-action deposit return), the UTxO half, or the bootstrap
seeding of `IncrementalStake`. The measurement that settles it is small — bootstrap at 192842902,
fold the ~90 blocks to 192844800, tick the boundary, read the frozen `totalActiveStake` — because
the verdict reduces to one inequality against `54629264107418 / totalActiveStake`.

**Preprod is unchecked.** Its wedge (epoch 303, tip 129267184) may or may not share the timing
exemption; darwin-2's bootstrap point was not read. Do not assume it mirrors mainnet.

## Gate 2 — shadow enforce (monitor mode) — ready

`-Dcardano.bean.peer.leadership=off|monitor|enforce` (default `enforce`; the legacy
`peer.leadership.off=true` remains the alias for `off` and is still checked first, so today's
deployed flags behave exactly as they do now). MONITOR evaluates the threshold through the same
`HeaderCrypto` chain ENFORCE uses — bit-identical by construction — logs a would-be reject, and
admits the header anyway.

The line is now self-contained enough to *attribute* without a debugger or a re-run:

```
[peer-leadership monitor] WOULD-REJECT #<n> slot <s> issuer <poolIdHex>
  | σ=Ratio[numerator=…, denominator=…] f=Ratio[…]
    leaderValue=<hex> pos=<leaderValue/2^256> threshold=<1−(1−f)^σ> excess=<pos−threshold>
  | η=<64 hex> snapshot=set|mark|none headerEpoch=<e> ledgerEpoch=<e> settledFrontier=<e>
    suppressed=<n> verdict=WOULD-REJECT (admitting anyway — Gate 2, #156)
```

- `excess` is the triage field. Gate 1 pinned #156's shape: a **marginal** miss (≈1e-6, the σ family)
  reads completely differently from a gross one (wrong pool, wrong epoch's σ, σ=0).
- `σ` prints both halves exactly. σ-6 is why: a numerator error is one pool's problem, a denominator
  error is every pool's — and #156 is a denominator case.
- `η` is printed in full, so any line can be re-decided offline from the header bytes alone.
- `snapshot` / `ledgerEpoch` / `settledFrontier` say whether the σ used was even the right one.
- Printing is de-duplicated process-wide on `(slot, issuer)` and capped per minute, with drops
  folded into the next line's `suppressed=`. Each peer owns a validator, so without this one header
  logs once per peer — the wedge showed the degenerate case, 446 769 lines for a single slot. The
  **counter is never rate-limited**, only the printing: the count is the evidence.

**Run order: preprod first, then mainnet.**

**Exit criterion:** zero would-be rejects of a header the network subsequently adopts, across ≥3
consecutive epoch boundaries per network. Boundaries, not hours — the boundary is where the σ
pipeline rotates. Attribute **every** would-be reject; one unexplained line resets the count.
Cross-check against the N2N adoption oracle: a would-be-rejected header the oracle reports as
adopted is a false-reject by definition.

## Gate 2b — identify the epoch-645 denominator error, "σ-7" (new; blocks Gate 3)

**Already narrowed, offline, from the same evidence.** `Regression_156_…` also checks bean's σ
aggregation against cardano-node's own stored `nesPd`, and it matches **bit-exactly**:

```
snapshot[0] mark: pools=2697  totalActiveStake=21396043261846696
snapshot[1] set : pools=2696  totalActiveStake=21414554420836569   ← == nesPd
snapshot[2] go  : pools=2696  totalActiveStake=21392411062586100
nesPd           : pools=2851  totalActiveStake=21414554420836569
```

So `StakeSnapshots.distributionOf` reproduces upstream's `ssTotalActiveStake` exactly from a stored
snapshot, and the rotation convention is confirmed against real data: the distribution leadership
uses in an epoch **is** `set`. (bean lists fewer pools — 2696 vs 2851 — because `distributionOf`
skips a pool with no VRF key at the freeze; that the totals match exactly proves those pools carry
zero stake, so the difference cannot move any σ.)

⇒ **σ-7 is not in the aggregation.** It is in what `freezeLiveSnapshot` aggregates *over*: the live
delegation map, the live `IncrementalStake`, or the reward balances — i.e. the σ-3/σ-4/σ-5 reward
half (including the still-open *enacted* gov-action deposit return), the UTxO half, or the
bootstrap seed. The remaining measurement is small: bootstrap at 192842902, fold the ~90 blocks to
192844800, tick the boundary and read the frozen `totalActiveStake`; the verdict is one inequality
against `54629264107418 / totalActiveStake`.

Gate 1 proved the wedge was a denominator miss but not *which* one. A MONITOR run reporting zero
would-be rejects for three epochs is consistent with the defect merely having gone quiet — σ errors
are marginal-win-only and stay invisible until a block lands in the band. So either identify the
defect (the replay above), or enter Gate 3 explicitly on statistical evidence alone, in writing.

## Gate 3 — enforce, one network at a time

For each network, in this order — **preprod, hold, then mainnet**:

1. **Pre-flight.** Confirm the *running process's* actual flags (`/proc/<pid>/cmdline` plus the
   unit's `JAVA_TOOL_OPTIONS`), never the intended config — the relay OOM saga cost four inert
   "fixes" to exactly that mistake. Confirm the tip is live and within a few slots of the network.
2. **Flip.** Replace `-Dcardano.bean.peer.leadership.off=true` with
   `-Dcardano.bean.peer.leadership=enforce`, keep `-Dcardano.bean.header.diag=true` for the first
   two epochs, restart, and tag the deploy (`deploy/<surface>/<UTC>`).
3. **Watch for the wedge signature specifically:** the tip frozen while peers stay connected and
   fetch nothing, and `[violation] … type=HEADER_CRYPTO detail=header slot <s> failed
   KES/VRF/op-cert crypto chain` repeating on **one** slot. That message does **not** distinguish a
   leadership failure from a real crypto failure — which is why `header.diag=true` stays on.
4. **Roll back on the first rejection of a header the network adopts.** Do not wait for a
   recurrence. Rollback = `-Dcardano.bean.peer.leadership=off` (or the legacy flag) and restart; it
   is read once at load, needs no rebuild, and has twice cleared a wedged follow immediately.
5. **Hold ≥2 epochs (10 days) clean on preprod before touching mainnet.**
6. Once mainnet holds, **remove the `/run` drop-in deliberately** and make the persisted unit match
   reality, so the runtime and persisted configurations agree.

Leios / magic-164 stays on `off` until its own σ is verified from genesis (#114).

## Gate 4 — the checks ENFORCE still does not perform (`Regression_202_…`)

ENFORCE buys less than it appears to, and that should be stated when the flip is approved. Against
pinned `ouroboros-consensus` `Ouroboros/Consensus/Protocol/Praos.hs:579-595`
(`doValidateVRFSignature`) and cardano-ledger `Cardano/Protocol/TPraos/Rules/Overlay.hs:209-218`
(`praosVrfChecks`), bean omits two checks:

1. **Unknown issuer.** Upstream rejects (`VRFKeyUnknown`). bean leaves `stake == null`, so
   `leadershipApplicable` is false and **even ENFORCE admits the header on the crypto chain alone**.
2. **VRF key binding.** Upstream requires `hashVerKeyVRF(header's VRF key) == the pool's registered
   VRF key hash` (`VRFKeyWrongVRFKey`). bean verifies the VRF certificate with the key carried *in
   the header* and never binds it; `PoolDistribution.PoolStake.vrfKeyHash()` is decoded and never
   read. This is the key-grinding defence.

(2) is σ-independent, immune to the drift that caused #156, and the safer of the two to close first.
(1) is a rejection-policy change carrying exactly #156's wedge risk and needs its own
`off|monitor|enforce` rollout.

### The VRF-key binding switch (`-Dcardano.bean.peer.vrfKeyBinding`)

The binding (2) above shipped as K-VRFBIND (fa5481c24) and is **enforced by default**. Because it
depends on bean's own pool distribution (a registered hash that is stale, or takes effect at the
wrong epoch after a pool re-registers a new VRF key, would make bean refuse a canonical header), it
has its own switch, independent of the leadership switch and of `peer.leadership.off`:

| Value | Effect |
|---|---|
| `enforce` (default, also unset or blank) | A header whose VRF key does not hash to the registered one is refused before the proof check, as before. |
| `monitor` | The comparison runs. A mismatch writes one `[hdr-diag] MONITOR-ONLY slot N VRF-KEY-BINDING ...` line (WARNING, written even without `header.diag`; at most 60 lines per minute), raises `bean_header_vrf_key_binding_monitor_mismatches_total`, and validation continues; the VRF proof is still verified against the key in the header. |
| `off` | The comparison does not run. |
| anything else | The boot aborts (`IllegalArgumentException`). |

The boot banner `peer-header posture: leadership=... vrfKeyBinding=...` states the active mode. A
null registered hash (issuer not in the distribution in force) still means "do not bind" in every
mode (upstream `VRFKeyUnknown` stays unimplemented). Recommended first deploy: `monitor`; if the
counter stays 0 across at least one epoch boundary with a pool re-registration window, move to the
default `enforce`.

## Non-goals

- Flipping the compiled default. The default already is enforce; the production change is removing
  a `-D`, evidence-gated per network.
- The forge-side `isLeader`. This is the **follow** path; the producer's own leadership is a
  different consumer of the same σ and is unaffected by the kill-switch.
- The #149 σ-settled frontier. It bounds *when* leadership may be asserted and is orthogonal — and
  Gate 1 confirms why it did not catch #156: the frontier proves a σ is **immutable**, never that
  it is **correct**.

## Related, found on the way

[#201](../research/consensus/leadership-schedule-unfrozen-eta.md) — the node published a next-epoch
η its own fold had not frozen, so the producer's forge-facing leadership schedule was built from a
still-evolving candidate nonce. Fixed. Independent of #156 in code, but the same epistemic error the
frontier makes: a readiness predicate that proves *availability* read as if it proved *correctness*.
