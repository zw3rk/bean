---
type: Research
title: "van Rossem cross-fork soak — RESULT (2026-06-12): PASSED"
---

# van Rossem cross-fork soak — RESULT (2026-06-12): PASSED

> **Outcome.** cardano-bean, built with the full Conway-governance live-pparams machinery
> (increment 6), followed the **PreProd chain across the van Rossem hard fork (PV10→PV11, epoch
> 293→294)** and its served `query protocol-parameters` came out **byte-identical to a stock
> cardano-node oracle** — the milestone's definition of done. This is the live confirmation that
> bean's served protocol parameters now **follow the chain** instead of being frozen at the
> bootstrap snapshot.
>
> Companion docs: the procedure is [../../runbooks/preprod-vanrossem-fork-soak.md](../../runbooks/preprod-vanrossem-fork-soak.md);
> the engine/wiring is [../../plan/conway-governance-pparam-enactment.md](../../plan/conway-governance-pparam-enactment.md)
> + [../../plan/increment-6-handoff.md](../../plan/increment-6-handoff.md). Memory:
> `increment-6-code-complete`, `conway-decode-leniency`, `preprod-vanrossem-soak-findings`.

## 1. The headline result

| Check | bean | oracle (stock cardano-node) | verdict |
|---|---|---|---|
| `protocol-parameters` (full JSON, canonicalised) | 19563 bytes | 19563 bytes | **byte-identical** |
| `protocolVersion` | `{major: 11, minor: 0}` | `{major: 11, minor: 0}` | **match** |
| cost models + all 31 fields | (in the 19563 bytes) | (in the 19563 bytes) | **match** |

bean crossed the **293→294 boundary** (boundary slot `125366400`; observed first post-boundary
followed block at slot `125366475`) and from there served PV11 + the post-fork pparams. The
**old** static build (CBOR-fix-only, no increment 6) serves the bootstrap snapshot's PV10 pparams
forever, so this match is *because of* increment 6.

**Scope of the gate (per the milestone):** the definition of done is the **pparams** cross-check
being zero-divergence across the fork — *not* tip+utxo. See §5 for the one cross-check dimension
(`query tip`'s epoch field) that does diverge, for an unrelated, pre-existing reason.

## 2. How the served PV actually followed the fork (mechanism — important nuance)

Increment 6 has **two** paths that write the served pparams, by design (defensive "keep both"):

- **`ProtocolVersionEnactor`** (increment 6 *step 3*, header-driven): every followed Conway header
  carries the PV it was minted under; when it changes, this enacts the bump (`Enact.applyHardFork`,
  PParams idx 12) into the served pparams. **This is what carried the PV10→PV11 bump in this run.**
- **`GovernanceEnactor`** (the *tally* path — increment 6 steps 4/5 + the trigger): at the epoch
  boundary it runs the full RATIFY/ENACT vote tally over the live `GovState` and the snapshot's
  pulser distributions, and writes any enacted pparams (incl. a ratified `ParameterChange`'s cost
  model). It **armed live** with the *real* distributions — logged at bootstrap:
  `governance enactment armed for the epoch 294 boundary (committee 14 members, 168 DReps, 465 pools
  in the ratification distributions)` — confirming the `EpochSchedule` self-check
  (`epochOf(snapshotSlot)==nesEL`) passed and the pulser/committee decode worked on the real node.

**The tally did not *fire* its enactment in this run**, for two compounding reasons, neither of
which affected the result:
1. **Resume-from-old-db left the vote set short.** To reach the boundary in minutes (a clean
   catch-up from the e293 snapshot runs at ~39 slots/s ≈ many hours — see §4), the run resumed from
   the prior build's caught-up ChainDb + overlay (~slot 125294936). The `GovernanceTracker` is
   seeded from the snapshot's `ConwayGovState` (votes up to slot 125082980) and folds votes from the
   *resume* point forward — so votes cast in `(125082980, 125294936)` were not folded, and the
   HardForkInitiation's tally under-counted and did not clear its threshold.
2. **The fork carried no concurrent `ParameterChange`.** van Rossem is a pure PV bump; the full
   pparams matched the oracle via the header-driven PV bump alone, so the tally path had nothing
   extra to enact anyway.

The tally path's **correctness is established separately** by the real-data `GovStateProbeTest`,
which feeds the *real* e293 distributions + committee into `GovernanceEnactment.enactForEpoch` and
confirms the van Rossem HFI ratifies → PV11. To see the tally *fire live* would require a clean
catch-up from e293 (folding every epoch-293 vote); the enactor fires **once** (at the first boundary
the snapshot's pulser is valid for) and then disables, so it would not fire on a later epoch.

## 3. Blocker found + fixed during the soak — empty-multiasset output value

Both the prior build and this one initially **wedged at PreProd slot 125343500** (≈23k slots before
the boundary). The block carries a transaction output whose value is the `[coin, {}]` form — a
`[coin, multiasset]` pair with an **empty** multiasset map. `ConwayTx.decodeValue` threw
`"output value with an empty multiasset is malformed"`, so the follower could not decode the block
and retried + reconnected forever, frozen behind that slot. This is the `conway-decode-leniency`
class: the Haskell ledger (`cborg`) decodes `[coin, {}]` as ada, so bean must too.

- **Fix** (commit `436355c`): `decodeValue` returns `Transaction.Value.ada(coin)` for an empty outer
  multiasset (the same leniency `MemPackTxOut` already applies). An empty **inner** asset map
  (`{policy: {}}`) is still rejected — Conway requires ≥1 asset per policy.
- **Regression** (commit `d6fbb04`, failing-first per rule 9):
  `ledger-conway/.../regression/Regression_empty_multiasset_output_value`.
- **One stale unit assertion updated** (with owner approval): `ConwayTxTest` had codified the old
  reject-the-empty-outer-multiasset behaviour; updated to expect the lenient ada decode.
- **Branch-divergence note (matters for the future merge):** this exact fix already exists on
  master/another branch (regression `Regression_preview_114551628_empty_multiasset_value`, Preview
  slot 114551628), but `worktree-greedy-enchanting-shamir` diverged before it landed, so
  `decodeValue` still threw here. Rebasing this branch onto master will collide with the master-side
  fix + its regression — expect to drop one. See `conway-decode-leniency`.

## 4. Deployment methodology (reproducible)

- **Build source:** the increment-6 branch HEAD was transferred to darwin-1 as a git bundle and
  checked out into a **separate** dir `/var/root/cardano-bean-inc6` (the pre-existing
  `/var/root/cardano-bean` checkout — which carried the same fixes as *uncommitted* working-tree
  edits, verified byte-identical by `git hash-object` — was left untouched).
- **Resume to reach the boundary fast:** a clean catch-up from the e293 snapshot applies blocks at
  **~39 slots/s (~2300/min)** — each block pays full Conway phase-1 validation + off-heap UTxO
  decode-on-demand, so e293→294 (~283k slots) is *many hours*. Instead the run reused the prior
  build's caught-up db (its overlay checkpoint was ~slot 125294936; ChainDb tip 125343403), so it
  only re-followed ~70k slots (~30 min) to cross. (Resume uses the **earlier** of chain-tip and
  overlay-point — `node-resume-overlay-invariant`.) Trade-off: the short vote set in §2.
- **Oracle:** the stock `cardano-node` already running on the same host, socket `/tmp/oracle.socket`,
  CLI `/tmp/cardano-tools/cardano-cli` (use `conway query …`).
- **bean N2C socket:** `/var/root/cardano-bean-inc6/node-app/db/preprod/node.socket`.
- The increment-6 bean is **left running** on darwin-1 in tmux session `bean-inc6`.

### Turnkey reproduction (copy-paste)

> Run these in **bash** (in zsh, write the `ssh` options literally — an unquoted `$SSH` variable is
> not word-split and fails). The local ssh-agent is flaky, so use the key directly. The build **must**
> contain the empty-multiasset `[coin, {}]` decode fix (commit `436355c`, on master) or the follower
> wedges at slot 125343500.

**Prerequisites on darwin-1:** the stock-node **oracle** on `/tmp/oracle.socket` (cardano-node ≥
11.0.1, synced past the fork); the **cli** at `/tmp/cardano-tools/cardano-cli`; the preserved **e293
PV10 snapshot** at `/var/root/keep/preprod-e293-pv10/db/ledger/125082980` (`state` + `tables`).

```bash
SSH="ssh -o BatchMode=yes -o IdentitiesOnly=yes -o IdentityAgent=none -i $HOME/.ssh/id_rsa root@aarch64-darwin-1.lan"
SNAP=/var/root/keep/preprod-e293-pv10/db/ledger/125082980
DIR=/var/root/cardano-bean-inc6
CLI=/tmp/cardano-tools/cardano-cli
BEAN=$DIR/node-app/db/preprod/node.socket

# 1. Deploy this branch to a separate checkout on the host (a self-contained git bundle).
git bundle create /tmp/bean.bundle worktree-greedy-enchanting-shamir
scp -i $HOME/.ssh/id_rsa /tmp/bean.bundle root@aarch64-darwin-1.lan:/tmp/bean.bundle
$SSH "rm -rf $DIR && git clone -q --branch worktree-greedy-enchanting-shamir /tmp/bean.bundle $DIR"

# 2. (OPTIONAL fast-path) Skip the ~hours clean catch-up by reusing a prior run's caught-up db —
#    its overlay must still be in epoch 293 (before slot 125366400) so the enactor fires AT the
#    boundary. Omit this whole step for a faithful clean run from the snapshot.
$SSH 'O=/var/root/cardano-bean/node-app/db/preprod; N='"$DIR"'/node-app/db/preprod; \
      rm -rf "$N"; mkdir -p "$N"; cp "$O/immutable" "$O/utxo-overlay" "$N/"; cp -R "$O/utxo" "$N/"'

# 3. Start bean in tmux (resumes near the boundary if step 2 ran, else from e293).
$SSH "tmux new-session -d -s bean-inc6 'cd $DIR && make node NETWORK=preprod SNAPSHOT=$SNAP > /tmp/bean-inc6.log 2>&1'"
#    Boot log should show: '⚖️  governance enactment armed for the epoch 294 boundary …'
#                          '🫘 … full node: following preprod …'

# 4. Wait until bean crosses the 294 boundary (slot ≥ 125366400); repeat until it does.
$SSH 'grep "followed block" /tmp/bean-inc6.log | tail -1'
#    (Optional) the tally enactor firing — only with a complete vote set (clean catch-up):
$SSH 'grep "governance enactment at epoch 294" /tmp/bean-inc6.log'

# 5. THE GATE — cross-check bean vs the oracle.
$SSH "$CLI conway query protocol-parameters --testnet-magic 1 --socket-path $BEAN"             > pp-bean.json
$SSH "$CLI conway query protocol-parameters --testnet-magic 1 --socket-path /tmp/oracle.socket" > pp-oracle.json
python3 -c 'import json;b=json.load(open("pp-bean.json"));o=json.load(open("pp-oracle.json"));print("pparams match:",json.dumps(b,sort_keys=True)==json.dumps(o,sort_keys=True))'
$SSH "$CLI conway query tip --testnet-magic 1 --socket-path $BEAN"              # epoch must read 294
$SSH "$CLI conway query tip --testnet-magic 1 --socket-path /tmp/oracle.socket" # epoch 294

# 6. Clean shutdown (SIGTERM, never -9 — the shutdown hook persists the overlay near the tip so a
#    later restart resumes fast).
$SSH 'kill $(pgrep -f cardano.bean.node.FullNodeMain)'
```

**PASS:** step 5 prints `pparams match: True` (19563 bytes, `protocolVersion [11,0]`) **and** bean's
tip reads **epoch 294** matching the oracle (the era-history fix, commit `160876a`).

**Alternative — the continuous babysitter:** `make soak NET=preprod MAGIC=1 STOP_ON_DIVERGENCE=0`
(`scripts/soak-crosscheck.sh`) aligns tips and gates on an epoch of zero divergence; with the
era-history fix it now exercises tip **and** pparams (it requires bean caught up to the oracle's live
tip — i.e. a clean catch-up, not the step-2 shortcut).

## 5. Open follow-ups (NOT increment 6; documented for the next session)

1. **N2C era-history → wrong epoch on preprod — ✅ FIXED (commit `160876a`).** `query tip` against
   bean used to report **epoch 1451** vs the oracle's 294 (bean computed `slot / 86400` from a single
   genesis-anchored 86400-slot era — the Preview hardcode). `LocalStateQueryDispatcher.interpreter()`
   is now per-network (driven by `EpochSchedule`): PreProd/Mainnet emit a Byron `EraSummary` (21600-slot
   epochs of 20 s, from genesis) up to the Shelley boundary `[slot 86400, epoch 4]` then a
   Shelley-onward 432000-slot era, open-ended; Preview stays single-era. **Verified live:** bean's
   `query tip` now reads **epoch 294** (with correct `slotInEpoch`/`slotsToEpochEnd`/`syncProgress`),
   matching the oracle — so tip **and** pparams now agree across the fork. This was the last soak
   cross-check divergence (`preprod-vanrossem-soak-findings` gap a). Test:
   `interpreterIsATwoEraSummaryWithByronPrefixForPreprod`.
2. **SPO per-pool default vote is `NO`.** Exact for a `HardForkInitiation` (a non-voting pool always
   counts as No), conservative otherwise (it can only lower the SPO ratio, never wrongly accept).
   For full `ParameterChange` fidelity, derive each pool's default vote from its reward-account's
   DRep delegation (upstream `defaultStakePoolVote`: always-no-confidence ⇒ NO_CONFIDENCE,
   always-abstain ⇒ ABSTAIN, else NO) — needs pool→reward-account (PState/pool params) and
   reward-account→DRep (DState accounts `drep` field, currently skipped in `loadAccounts`).
3. **DRep-stake re-derivation from the UTxO.** The enactor fires **once**, at the `E→E+1` boundary
   the snapshot's pulser distributions are valid for. Boundaries past the first need bean to
   re-derive `psDRepDistr`/`psPoolDistr` from its tracked stake (Path B:
   `DRepStakeDistribution.from(VoteDelegationState, stakeOf)`), at which point the enactor can fire
   each epoch.
4. **Precise rollback undo.** `GovernanceTracker`/`GovernanceEnactor`/`ProtocolVersionEnactor` have
   no precise reorg undo; a deep reorg past the boundary needs re-derivation from a checkpoint. The
   soak's forward catch-up does not exercise it.
5. **Fire the tally live.** To demonstrate the tally enactor (not just the PV enactor) writing
   pparams on the real chain, do a clean catch-up from e293 (folds all epoch-293 votes) — slow at
   the current validation rate; or add a faster follow/validation mode for catch-up.

## 6. Real-data findings worth keeping

- **PreProd committee at e293 is barely quorate.** 14 elected members, but only **11** have
  authorised a hot credential, and their terms are staggered `[229×7, 242×4, 372×3]` — so at epoch
  294 only the **3** members with term 372 are *active* (term-not-expired ∧ hot-cred ∧ not-resigned).
  With `committee_min_size = 3` the committee is *exactly* healthy — which is precisely why the van
  Rossem fork could ratify on-chain, and the consistency that validates bean's committee decode.
- **Verified CBOR layouts** (grounded vs cardano-ledger master; corrected two earlier handoff
  errors): `GovRelation` roots encode `[grPParamUpdate, grHardFork, grCommittee, grConstitution]`;
  served PParams `prices` is idx 16 (not 18), `committee_min_size` idx 24;
  `dRepPulsingState` = `[PulsingSnapshot, RatifyState]`, `PulsingSnapshot = [psProposals,
  psDRepDistr, psDRepState, psPoolDistr]`; `VState = [vsDReps, vsCommitteeState, vsNumDormantEpochs]`,
  `CommitteeAuthorization = [0,hot] / [1,resigned]`. Full table in
  [../../plan/increment-6-handoff.md](../../plan/increment-6-handoff.md) §6.

## 7. Commits (branch `worktree-greedy-enchanting-shamir`)

`6faef01` ledger-conway pulser + committee decoders · `e2bd3aa` node-app epoch trigger ·
`bbf1847` docs + layout corrections · `d6fbb04` failing empty-multiasset regression ·
`436355c` empty-multiasset decode fix · `33c2c9f` soak-passed docs · (this note).
