# Increment 6 (live pparams via governance) — session handoff & continuation

> **One-line state:** the **pure governance enactment engine is complete**, and **live-wiring
> steps 1–3 + 5 + the step-4 snapshot decoder are done and (where it counts) verified against the
> real PreProd e293 snapshot**. What remains is the last two snapshot decodes (DRep stake,
> committee cold→hot), wiring the epoch trigger, and a rebuild+soak on darwin-1.
>
> Read this with [conway-governance-pparam-enactment.md](conway-governance-pparam-enactment.md)
> (the milestone plan) and [../runbooks/preprod-vanrossem-fork-soak.md](../runbooks/preprod-vanrossem-fork-soak.md)
> (the soak). Memory: `preprod-vanrossem-soak-findings`, `darwin-1-soak-deployment`,
> `conway-decode-leniency`.

## 0. The goal & definition of done

Make bean's **served protocol parameters follow the chain** (Conway governance enactment) so that
across the van Rossem hard fork (PreProd epoch 293→294, PV10→PV11) bean's `query
protocol-parameters` stays **byte-for-byte with a stock cardano-node**. Today bean serves the
*static* bootstrap-snapshot pparams forever, so it goes stale the moment anything is enacted.

**Definition of done (the gate):** rebuild bean with all of increment 6, run the van Rossem
cross-fork soak on darwin-1 (start from the e293 PV10 snapshot, follow across 293→294), and the
soak's **pparams cross-check is zero-divergence** — `protocolVersion [10,0]→[11,0]` **and** any
enacted cost-model/`ParameterChange` — not just tip+utxo. The stock node is the oracle.

## 1. Where the work lives (git)

- Branch **`worktree-greedy-enchanting-shamir`** (this worktree), HEAD `4cee064`.
- It is **7 commits ahead** of `master` and **diverged** from it at `30a2679` (the earlier
  ff-merge point). `master` (`e6e980f`) has since gained 4 *plutus-uplc* commits from another
  worktree. The file sets are disjoint (my work: network-protocols / node-app / ledger-conway
  governance; theirs: plutus-uplc), so a future merge is: **`git rebase master` then ff-merge**
  (same clean procedure as before; backup branch `backup/greedy-pre-ff-merge` exists).
- Do **not** force-push. Commit on this branch; merge to master only when asked.

## 2. What is DONE (and how it's verified)

All committed on `worktree-greedy-enchanting-shamir`; `:ledger-conway:test` = 219/0,
`:cbor:test` = 35/0, node-app governance tests green.

**The complete pure engine** (milestone increments 1–5; verbatim from upstream `Conway/{Governance/Internal, Rules/Ratify, PParams, Governance/DRepPulser}.hs` + the CDDL):
- `Governance` (decode proposals/votes), `DelegationCerts` (DRep deleg certs), `GovState`,
  `VoteDelegationState`, `DRepStakeDistribution` (per `computeDRepDistr`).
- `VoteTally` (DRep/SPO/committee accepted-ratios), `PParamGroups` (pparam→group), `RatifyThresholds`
  (per-action threshold selection + `accepts` + `decode` of pool/drep thresholds from served idx 22/23),
  `Ratify.acceptedByEveryone`, `RatifyRules` (delaying/expiry/prevActionAsExpected + `GovRelation`),
  `Enact` (apply ParameterChange/HardFork to the served PParams array; `protocolVersionOf`),
  `RatifyLoop` (epoch fold), `GovVotes` (project votes per body), `GovernanceEnactment` (the
  orchestrator: `enactForEpoch(GovState, pparams, GovRelation, epoch, Inputs)` → `RatifyLoop.Outcome`).

**The CBOR fix that unblocked the soak** (`6049652`, regression `7ec56fe`): `CborReader.readArgument`
now decodes **non-canonical integers** (the chain produces them; the stock node accepts them). This
got the running bean *across the real fork* (it had wedged 1386× on PreProd block 125238426). See
[../research/cbor/non-canonical-integer-leniency.md](../research/cbor/non-canonical-integer-leniency.md).

**Increment 6 live-wiring:**
- **Step 1** (`934231b`) `BlockHeader.protocolMajor/Minor` (header_body idx 9).
- **Step 2** (`374d68a`) `SnapshotNodeQueryState.rawPParams` is `volatile` + `enact(byte[])`.
- **Step 3** (`374d68a`) `ProtocolVersionEnactor` (a `BlockSink` in `FullNodeMain`'s follow sink):
  when a followed Conway header's PV differs from the served one, `Enact.applyHardFork` into the
  served pparams. **This alone makes the soak's `protocolVersion` cross-check pass across the fork,
  exactly, with no vote tally.**
- **6a** (`2b108b2`) `GovernanceTracker` folds each followed block's valid txs into the live
  `GovState` + `VoteDelegationState` (idempotent per point, synchronized, defensive).
- **Step 5** (`2bec344`) the orchestrator (above), end-to-end tested.
- **Step 4 seed decoder** (`cc5f7f0`) `SnapshotGovStateLoader.decode(SnapshotLoader.rawConwayGovState(state))`
  → tabled proposals + accumulated cc/drep/pool votes (`GovState.seeded`), committee (cold-cred
  members → term + quorum), per-proposal expiry, 4 `GovRelation` roots. **VERIFIED against the real
  e293 snapshot** vs `cardano-cli query gov-state`: 14 script-cred committee members, threshold 2/3,
  the van Rossem `HardForkInitiation`→PV11 among the 2 tabled proposals (`GovStateProbeTest`,
  data-gated — skips without `/tmp/e293-state`).

## 3. Current real-world state (darwin-1)

- `ssh root@aarch64-darwin-1.lan` works; **no passwordless `sudo`** — use `root@` directly. Local
  ssh-agent is occasionally flaky (retry).
- **bean is running in `tmux` session `bean`** from `/var/root/cardano-bean` (a separate checkout on
  branch `worktree-greedy-enchanting-shamir`, `origin = /tmp/cardano-bean.bundle`, far behind). It is
  the **CBOR-fix-only** build — it **crossed the fork** (last seen ~slot 125343403, PV11 chain) but
  **serves stale PV10 pparams** (no increment-6 code). Logs: `/tmp/preprod-bean.log`.
- **Oracle**: stock `cardano-node 11.0.1` on the live PreProd tip, socket `/tmp/oracle.socket`,
  cli `/tmp/cardano-tools/cardano-cli` (use `conway query …`). Ground truth at the tip: 14 committee
  members, threshold 2/3, 4 proposals, curPV [11,0], `drep-stake-distribution` has
  `drep-alwaysAbstain`/`drep-alwaysNoConfidence` + per-keyHash amounts.
- **The e293 snapshot** (PV10, the bean bootstrap): `/var/root/keep/preprod-e293-pv10/db/ledger/125082980/`
  = `meta` + `state` (28 MB) + `tables` (888 MB UTxO). The `state` file is copied locally to
  **`/tmp/e293-state`** (used by `GovStateProbeTest`; re-copy with
  `ssh root@… 'cat …/125082980/state' > /tmp/e293-state`).

## 4. Where to pick up — ordered remaining work

Each piece uses the same loop that worked for the seed decoder: **probe the real bytes → ground the
field order upstream → decode → verify against the oracle.** All injected inputs already exist; the
work is sourcing them.

1. **DRep stake distribution** → fills `GovernanceEnactment.Inputs.dRepDistribution`.
   - **Path A (recommended):** decode `psDRepDistr` from `cgsDRepPulsingState` (ConwayGovState idx 6).
     Probed shape: idx 6 = `[2: PulsingSnapshot, RatifyState]`; `PulsingSnapshot = [4: proposals,
     psDRepDistr, psDRepState, psPoolDistr]` (confirm this field order in upstream
     `Conway/Governance/DRepPulser.hs`). `psDRepDistr = {drep => coin}` with
     `drep = [0,keyhash]/[1,scripthash]/[2]/[3]` → build `DRepStakeDistribution` (Map<DRep,Long>).
     The maps are **indefinite-length** in the snapshot. Verify vs `query drep-stake-distribution`
     (alwaysAbstain/alwaysNoConfidence present; per-drep amounts; note e293 ≠ live tip, so compare
     structure + a re-snapshot at the same point, or sanity-check totals).
   - **Path B (fallback):** derive via `DRepStakeDistribution.from(VoteDelegationState, stakeOf)` from
     the `CertState` `DState` stake→DRep delegations + the existing stake snapshot.
   - **DRep expiry** (`Inputs.dRepExpired`): `psDRepState` (idx-6 PulsingSnapshot field 2) or `VState`
     gives each DRep's expiry; `currentEpoch > drepExpiry` ⇒ expired.
2. **Committee cold→hot** → `GovernanceEnactment.CommitteeState`. The seed gives cold-cred members +
   terms; the **hot-credential authorizations + resignations** (needed because votes are keyed by hot
   cred) are in the `CertState` `VState`/`CommitteeState` (snapshot LedgerState[0]; `CertState =
   [VState, PState, DState]`). Verify vs `query committee-state`. `active = term-not-expired ∧ has hot
   cred ∧ not resigned`.
3. **SPO stake** → `Inputs.spoStakes` + `totalActiveStake`. bean already loads `PoolDistribution`
   (`SnapshotLoader`); each pool's `defaultVote` needs its reward-account DRep delegation
   (`defaultStakePoolVote`: always-no-confidence ⇒ NO_CONFIDENCE, always-abstain ⇒ ABSTAIN, else NO).
4. **Roots → purpose order**: map the 4 decoded `SnapshotGovState.roots` to
   `RatifyRules.GovRelation` (committee/constitution/hardfork/pparams) per the upstream `GovRelation`
   field order, for `prevActionAsExpected`.
5. **Epoch trigger** (wire it together, in `FullNodeMain`/a new component):
   - At bootstrap, seed `GovernanceTracker` from `SnapshotGovStateLoader` (so pre-snapshot proposals +
     votes + committee + roots are present); the follow path folds later votes on top (6a).
   - Detect an **epoch boundary** from the followed headers' slot→epoch. **Caveat:** bean's N2C
     era-history is hard-coded to Preview (`LocalStateQueryDispatcher.java:~308`, `epochSize 86400`) —
     a known preprod gap; for the trigger use the per-network epoch length / the snapshot era-history,
     not the N2C hardcode.
   - On the boundary: build `GovernanceEnactment.Inputs` (steps 1–4 above), call
     `GovernanceEnactment.enactForEpoch(govState, servedPParams, govRelation, epoch, inputs)`, then
     `SnapshotNodeQueryState.enact(outcome.pparams())`, and advance the `GovState`/`GovRelation`
     (drop `outcome.enactedIds()` + `outcome.expiredIds()`). `ProtocolVersionEnactor` (step 3)
     continues to handle the PV independently/redundantly — keep both (defensive).
   - **Rollback:** `GovernanceTracker`/`ProtocolVersionEnactor` have **no precise undo** yet — a deep
     reorg past the volatile fragment needs re-derivation from a checkpoint. Address before trusting
     enacted pparams under reorgs (the soak's forward catch-up doesn't exercise it).
6. **Redeploy + soak** (definition of done): rebuild bean on darwin-1 with all of increment 6 (stop
   the tmux bean first — never rebuild while running; restart detached in tmux; resume from ChainDb).
   `make node NETWORK=preprod SNAPSHOT=/var/root/keep/preprod-e293-pv10/db/ledger/125082980`. Then the
   soak (`scripts/soak-crosscheck.sh`, `NET=preprod MAGIC=1 STOP_ON_DIVERGENCE=0`) cross-checks the
   served pparams vs the oracle across the fork. **Pass = pparams zero-divergence.**

## 5. Quality / check gates (must pass before "done")

- **TDD (rule 0):** failing test first, then code. Regression test per bug in
  `…/test/.../regression/Regression_<slug>.java` (failing commit precedes the fix commit).
- **Pure engine = unit-tested; snapshot decoders = REAL-DATA verified.** A snapshot/ledger-state
  decoder (CBOR over upstream `EncCBOR` of `OMap`/`GovRelation`/`StrictMaybe`/`PulsingSnapshot`/
  `CertState`) is **not** trustworthy on synthetic CBOR alone — it must be cross-checked against the
  **real e293 snapshot + the stock-node oracle** (the pattern in `GovStateProbeTest`). Do **not** ship
  a snapshot decoder that's only synthetic-tested.
- **Ground in upstream GitHub** (raw.githubusercontent.com master), never the stale local
  `iohk/` checkouts. Cite the upstream file in the commit/Javadoc.
- **Crypto rule 10, copyright (zw3rk pte. ltd. / moritz@zw3rk.com), Apache-2.0 headers,
  no banned commit trailers** (`commit-msg` hook), **never `--force` push**.
- **Defensive wiring:** anything in the follow path must never throw out and stall the follower
  (`GovernanceTracker`/`ProtocolVersionEnactor` catch+skip). A wrong/failed enactment must degrade to
  the current static pparams, never serve *wrong* pparams.
- **Build/format/commit:** `nix develop -c gradle …` only (never bare gradle); format only your
  changed files with `google-java-format` (never bare `make format` — it rewrites ~198 files);
  `nix develop -c make verify-rules` green; frequent scoped commits.
- **End-to-end gate:** the van Rossem soak's pparams cross-check is zero-divergence across 293→294.

## 6. Verified CBOR layouts (reference — no re-fetch needed)

- **Served PParams** = Conway `ConwayPParams` positional **array** (idx 0 minFeeA … 11 tau, **12
  protocolVersion `[major,minor]`**, 13 minPoolCost, 14 coinsPerUTxOByte, 15 costModels, 18 prices,
  20 collateralPercentage, **22 pool_voting_thresholds (5×unit_interval)**, **23
  drep_voting_thresholds (10×unit_interval)**, 30 minFeeRefScriptCostPerByte).
- **protocol_param_update** map keys 0–11, 16–33 (no 12–15; no protocolVersion). Update-key→array-idx:
  `key ≤ 11 → key`, `key 16–33 → key − 3` (`Enact.arrayIndexForUpdateKey`).
- **`drep_voting_thresholds`** order: motionNoConf, committeeNormal, committeeNoConf,
  updateConstitution, hardFork, ppNetwork, ppEconomic, ppTechnical, ppGov, treasuryWithdrawal.
  **`pool_voting_thresholds`**: motionNoConf, committeeNormal, committeeNoConf, hardFork, ppSecurity.
- **`ConwayGovState`** = 7-array: 0 proposals, 1 committee (`StrictMaybe`), 2 constitution, 3
  curPParams (= served), 4 prevPParams, 5 futurePParams, 6 dRepPulsingState.
- **`Proposals`** = `[roots, omap]`: roots = `[4× StrictMaybe GovActionId]`; omap = `[GovActionState…]`.
- **`GovActionState`** = `[gasId, gasCommitteeVotes{cred=>vote}, gasDRepVotes{cred=>vote},
  gasStakePoolVotes{keyhash=>vote}, gasProposalProcedure, gasProposedIn, gasExpiresAfter]`.
- **`StrictMaybe`** = CBOR array: `[]` absent, `[x]` present. **`GovActionId`** = `[txid(b32),
  index(uint)]`. **`credential`** = `[type, hash]` (0 key / 1 script). **`unit_interval`** =
  `#6.30([num,den])`. **`Committee`** = `[{cred=>epoch}, threshold]`.
- **`dRepPulsingState`** (idx 6) = `[PulsingSnapshot, RatifyState]`;
  `PulsingSnapshot = [proposals, psDRepDistr{drep=>coin}, psDRepState, psPoolDistr]` (confirm order).
- **`CertState`** (snapshot LedgerState[0]) = `[VState, PState, DState]` (confirm); `DState` carries
  stake→DRep vote-delegations, `VState`/`CommitteeState` the DRep regs + committee cold→hot.

## 7. Commands

```
# unit tests
nix develop -c gradle -q :ledger-conway:test --tests '…ConwayClassTest'
# real-data verification (needs /tmp/e293-state)
nix develop -c gradle -q :ledger-conway:test --tests 'com.zw3rk.bean.ledger.conway.GovStateProbeTest'
# oracle ground truth
ssh root@aarch64-darwin-1.lan '/tmp/cardano-tools/cardano-cli conway query gov-state --testnet-magic 1 --socket-path /tmp/oracle.socket | jq …'
ssh root@aarch64-darwin-1.lan '/tmp/cardano-tools/cardano-cli conway query drep-stake-distribution --all-dreps --testnet-magic 1 --socket-path /tmp/oracle.socket'
ssh root@aarch64-darwin-1.lan '/tmp/cardano-tools/cardano-cli conway query committee-state --testnet-magic 1 --socket-path /tmp/oracle.socket'
```

## 8. Key source files

`ledger-conway/src/main/java/com/zw3rk/bean/ledger/conway/`: `SnapshotGovStateLoader` (step-4
seed, extend here), `SnapshotLoader` (`rawConwayGovState`; add `rawCertState`/pulser navigation),
`GovernanceEnactment` (orchestrator — the target), `DRepStakeDistribution`, `VoteTally`,
`RatifyThresholds`/`RatifyRules`/`RatifyLoop`/`Ratify`/`Enact`/`GovVotes`, `Governance`,
`PoolDistribution`. `node-app/…/node/`: `GovernanceTracker`, `ProtocolVersionEnactor`, `FullNodeMain`
(wire the trigger), `localclient/SnapshotNodeQueryState` (`enact`). Probe:
`ledger-conway/src/test/…/GovStateProbeTest`.
