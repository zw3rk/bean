/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.crypto.BytesKey;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * The live <b>certificate / stake / pool state</b> maintained from the followed chain — the part of
 * the ledger beyond the UTxO that Praos leader election and epoch transitions need (plan 1b/1c,
 * {@code lode/plan/block-producer-readiness.md}). Today only the UTxO is tracked live ({@link
 * LedgerDb}); this is the sibling subsystem that tracks who is registered, who delegates to which
 * pool, and which pools exist — so the per-epoch stake-pool distribution {@link PoolDistribution}
 * can be derived from the chain instead of frozen at the bootstrap snapshot.
 *
 * <p><b>Scope landed.</b> The certificate effects on the delegation map, the
 * registered-stake-credential set, and the registered-pool set ({@code poolId → VRF key hash}); the
 * live <b>incremental stake</b> ({@link IncrementalStake}) — each staking credential's
 * UTxO-controlled lovelace, maintained as outputs are produced/consumed (staking part via {@link
 * Addresses}); and the <b>mark/set/go snapshot rotation</b> ({@link StakeSnapshots}) that derives
 * the per-epoch {@link PoolDistribution} from the {@code set} snapshot — so {@link
 * #poolDistributionForEpoch} returns real data once seeded. What is <em>not</em> yet here:
 *
 * <ul>
 *   <li><b>Boundary reward wiring + verification</b> — all the reward inputs are now maintained
 *       live: pots ({@link #accrueFees}), per-credential reward balances, full pool parameters, and
 *       per-pool block counts ({@link #recordBlock} → {@code nesBcur}, rolled to {@code nesBprev}
 *       at the boundary), so {@link #computeRewardUpdate} computes purely from live state and
 *       {@link #tickEpoch} applies it. What remains is wiring the live follow path to call
 *       compute-then-tick at each boundary (with the network reward constants) and seeding the
 *       bootstrap state from the snapshot, then confirming cross-epoch bit-exactness against the
 *       node (the live cross-check, §4.3). (1c.)
 *   <li><b>is_valid=false collateral</b> — resolved (#159). A phase-2-failed transaction consumes
 *       its collateral (not its inputs) and produces its collateral-return output; {@link
 *       #applyTransaction} folds the valid-transaction flow and {@link
 *       #applyInvalidTransactionCollateral} folds the invalid-transaction collateral, so the
 *       incremental stake mirrors the off-heap UTxO exactly (closing the σ-exactness drift the
 *       StakeConsistencyCheck caught).
 * </ul>
 *
 * <p><b>Mutable state behind a synchronization contract.</b> Unlike the small immutable governance
 * accumulators, the cert/stake maps are large (≈1M stake credentials on mainnet) so copy-on-write
 * per block is impractical; this mirrors {@link LedgerDb}'s in-place mutation. The single writer is
 * the follow loop; this class itself is <em>not</em> synchronized — confinement and locking are the
 * caller's responsibility (the {@code LedgerStateTracker} holds it under its monitor).
 *
 * <p><b>Rollback.</b> A reorg within {@code k} can change which certificates are in effect, which
 * changes leadership — so unlike the forward-only governance accumulators, the cert/stake state has
 * <em>precise</em> undo: a bounded per-block log of inverse closures ({@link #enableJournal}/{@link
 * #beginBlock}/{@link #commitBlock}/{@link #rollbackTo}), as {@link LedgerDb} keeps a diff history
 * for the UTxO. A reorg restores the state bit-for-bit before the new chain re-applies forward.
 */
public final class LedgerState implements RewardAccountView {

  private static final System.Logger LOG = System.getLogger(LedgerState.class.getName());

  private static final HexFormat HEX = HexFormat.of();

  /** staking credential → pool id it delegates to (28-byte cold-key hash). */
  private Map<Credential, byte[]> delegations = new HashMap<>();

  /** the set of currently-registered staking credentials. */
  private Set<Credential> registeredStake = new HashSet<>();

  /**
   * Each registered stake credential → the <b>actual deposit it paid</b> at registration (the
   * explicit {@code coin} carried by its Conway {@code reg_cert}/{@code reg_deleg_cert}, or, X38,
   * the {@link #keyDeposit} in force at a deprecated tag-0 registration). This is the byte-exact
   * source for the N2C {@code GetStakeDelegDeposits} (22) reply: cardano-ledger's {@code
   * lookupDepositDState} returns the deposit recorded at registration, which can differ from the
   * current {@code keyDeposit} pparam after a governance change. A credential absent here (a tag-0
   * registration folded while {@link #keyDeposit} was unknown, or one seeded from the bootstrap
   * snapshot whose cert bean never folded) falls back, at query time, to the current {@code
   * keyDeposit} (exact while unchanged since registration). De-registration removes the entry; the
   * per-block undo restores it on a reorg.
   */
  private Map<Credential, Long> stakeDeposits = new HashMap<>();

  /**
   * Each pre-snapshot stake credential → the <b>actual deposit it paid</b> at registration, decoded
   * from the bootstrap snapshot's {@code DState} accounts ({@link
   * SnapshotLoader#loadAccountDeposits}). Distinct from {@link #stakeDeposits} (the folded
   * post-snapshot certs) so a credential registered <em>before</em> the snapshot point — whose reg
   * cert bean never folded — still serves its byte-exact deposit over N2C {@code
   * GetStakeDelegDeposits} rather than the current {@code keyDeposit} pparam (which is stale after
   * a governance change). Looked up only when {@link #stakeDeposits} has no folded value (a
   * followed re-registration's explicit deposit takes precedence). A de-registration drops the
   * entry (the deposit was refunded); the per-block undo restores it on a reorg. Seeded once via
   * {@link #seedStakeDeposits}; not otherwise grown.
   */
  private Map<Credential, Long> bootstrapStakeDeposits = new HashMap<>();

  /**
   * L-REFUND-DREPSEED: each registered DRep credential → the deposit its registration recorded
   * (upstream's {@code DRepState.drepDeposit}). Seeded from the bootstrap snapshot's {@code VState}
   * ({@link #seedDRepDeposits}), then folded from every followed {@code reg_drep_cert} (16) and
   * {@code unreg_drep_cert} (17) — the only certificates that change it. Journaled (inverse +
   * first-touch prior per block) so a reorg and a historical {@link #certStateAt} read are exact. A
   * DRep absent here has no KNOWN deposit (e.g. restored from a pre-v9 checkpoint), which the
   * refund rule treats as "fall back to the parameter bound", never as "reject".
   */
  private Map<Credential, Long> drepDeposits = new HashMap<>();

  /**
   * DEBUG-EPOCHSTATE gate 1: each registered DRep credential → its verbatim anchor item bytes
   * (upstream's {@code DRepState.drepAnchor}, {@code [url, hash]}), or absent for {@code SNothing}.
   * Folded from every followed {@code reg_drep_cert} (16) and {@code update_drep} (18); an explicit
   * {@code null} clears a previously stored anchor; {@code unreg_drep_cert} (17) drops the entry
   * with the deposit. Seeded from the bootstrap snapshot's {@code VState} ({@link
   * #seedDRepAnchors}). Journaled like {@link #drepDeposits} so a reorg and a restart are exact. A
   * DRep absent here has an unknown anchor; the DebugEpochState encoder must treat that as
   * unavailable, never as {@code SNothing}.
   */
  private Map<Credential, byte[]> drepAnchors = new HashMap<>();

  /**
   * registered pools: pool id (hex) → VRF key hash. Its key set is upstream's {@code psStakePools}
   * membership, which decides a new registration from a re-registration ({@link #applyStakeCerts}).
   */
  private Map<String, byte[]> registeredPools = new HashMap<>();

  /**
   * X52: the pool ids of the snapshot's {@code psStakePools}, once {@link #seedPoolVrfKeys} has
   * seeded them, else {@code null}. The other pool seeds ({@link #seedPoolVrf}, {@link
   * #seedPoolParams}) drop a pool outside it, in whatever order they run. Used only by those seeds,
   * before the first block, so it is neither journalled nor checkpointed.
   */
  private Set<String> seededStakePoolIds;

  /**
   * Registered pools' reward-relevant parameters: pool id (hex) → {@link PoolParameters}. Seeded
   * from the bootstrap snapshot's frozen {@code go} reward-state row ({@link
   * SnapshotLoader#loadPoolParameters}) and then kept current by every followed (re-)registration,
   * so it is a LIVE map, not a frozen one.
   *
   * <p><b>Not the reward calculation's parameter source.</b> That is {@link
   * StakeSnapshot#poolParams()} on the {@code go} snapshot — the parameters frozen with the stake
   * (L-PPFREEZE). This map is the fallback for a legacy snapshot that carries none, and the source
   * for the non-reward lookups that genuinely want "some registered pool's parameters" ({@link
   * #poolRewardAccount}, {@link #poolParams(String)}).
   */
  private Map<String, PoolParameters> poolParams = new HashMap<>();

  /**
   * Registered pools' <b>current</b> registration parameters (pool id hex → {@link
   * PoolParameters}), the byte-exact source for the N2C {@code GetStakePoolParams} (17) / {@code
   * GetPoolState} (19) replies — cardano-ledger serves these from the current {@code
   * psStakePoolParams}, NOT a snapshot. Seeded from {@code PState.psStakePools} ({@link
   * SnapshotLoader#loadCurrentPoolParameters}) and kept current by each followed (re-)registration
   * ({@link #putPoolParams} updates this and {@link #poolParams} in lock-step). Without this, a
   * pool that changed its owners/pledge/metadata after the last boundary serves stale params (#98
   * owners divergence).
   *
   * <p>This is also what SNAP freezes into each new {@code mark} ({@link
   * StakeSnapshot#poolParams()}, upstream's {@code ssPoolParams}) — the snapshot of the current
   * registration state at the freeze instant. The ~2-epoch-stale parameters the reward calculation
   * must use are read back off the {@code go} snapshot, NOT from a second live map: an earlier
   * revision of this comment claimed {@link #poolParams} held them, and it did not (L-PPFREEZE).
   */
  private Map<String, PoolParameters> currentPoolParams = new HashMap<>();

  /**
   * Registered pools' <b>Leios voting keys</b>: pool id (hex) → the key most recently registered by
   * a {@code bls_key_registration_cert} (Dijkstra certificate tag 19, cardano-ledger <a
   * href="https://github.com/IntersectMBO/cardano-ledger/pull/6048">#6048</a>). Upstream's home for
   * this is {@code spsBlsKey :: StrictMaybe BlsKeyState} on the pool's state, set by the CERT rule
   * as {@code spsBlsKeyL .~ SJust (BlsKeyState blsKey currentEpoch)}.
   *
   * <p>Three properties this map must reproduce, all from the #6048 diff:
   *
   * <ul>
   *   <li><b>Re-registration renews.</b> Registering again overwrites the key and re-stamps the
   *       epoch — rotation is re-registration, there is no separate rotation certificate.
   *   <li><b>A pool re-registration does NOT clobber it.</b> Upstream's POOL rule preserves {@code
   *       spsBlsKey} across a pool re-registration, so {@link #putPoolParams} deliberately leaves
   *       this map alone.
   *   <li><b>Reap clears it.</b> A reaped pool's whole state goes, this included.
   * </ul>
   *
   * <p>The recorded epoch is not decoration: activation is judged from it (a key enters the mark
   * snapshot at the next boundary and the active committee at the one after) and so is expiry
   * ({@code maxKeyAgeEpochs}). Every mutation records its inverse in the per-block undo journal, so
   * a reorg restores the map bit-for-bit — the same discipline {@link #putPool}/{@link
   * #putPoolParams} follow.
   */
  private Map<String, LeiosKeyState> poolLeiosKeys = new HashMap<>();

  /**
   * L-CERTFOLLOW C2: per pool, the epochs its registrations took effect in, upstream's {@code
   * bksRegisteredIn}. {@code mkStakePoolState} stamps a pool's {@code leios_key} with the epoch its
   * parameters take effect: the current epoch for a new registration ({@code Pool.hs}), the next
   * one for a re-registration, which POOLREAP activates at that boundary ({@code PoolReap.hs}).
   * Expiry is judged from that stamp, and the key frozen into a snapshot carries the stamp of the
   * registration it came from: the latest stamp at or before the freeze.
   *
   * <p>Checkpointed since format v10 ({@link Snapshot#poolRegistrationEpochs()}). A v2–v9
   * checkpoint restores it empty, and {@link #leiosKeyStampFor} then answers "unknown"; callers
   * treat unknown as "not expired". Journalled like the rest of the fold, so a reorg restores it.
   *
   * <p>Under W42 the set is still the snapshot-relative lookup ({@link #leiosKeyStampFor} returns
   * the latest stamp at or before the freeze). A same-key re-registration does not add an entry, so
   * the original epoch stays the one expiry reads. The live pair is {@link #w42BlsStamps}.
   */
  private Map<String, java.util.TreeSet<Long>> poolRegistrationEpochs = new HashMap<>();

  /**
   * W42 live {@code BlsKeyState}: pool id hex → {@code (key, bksRegisteredIn)}. Written when a pool
   * registration's voting key is adopted, and kept when POOLREAP adopts the same key again ({@code
   * registerBlsKey} at cardano-ledger {@code 9df9f98c} {@code StakePool.hs}). Empty below W42.
   * Checkpointed since format v14. A v2–v13 restore leaves it empty and the v10 epoch set keeps the
   * pre-W42 stamps.
   */
  private Map<String, W42BlsStamp> w42BlsStamps = new HashMap<>();

  /**
   * WS11: credentialed DRep → the stake credentials in its {@code drepDelegs}. Checkpointed since
   * format v10 ({@link Snapshot#drepDelegators()}). A v2–v9 checkpoint restores it empty. An empty
   * map is unknown, not "nobody delegates": {@link #drepDelegationCleared} is the only negative
   * answer, and that set is not checkpointed, so a withdrawal is never rejected merely because the
   * delegators were absent.
   */
  private Map<Credential, Set<Credential>> drepDelegators = new HashMap<>();

  /**
   * Stake credential → the credentialed DRep its account points at, so a move or a stake
   * deregistration is O(1). Not always the reverse of {@link #drepDelegators}: in the bootstrap
   * phase an account may point at a DRep that was not registered when it delegated, and is then in
   * no set ({@link #moveDRepDelegator}). Checkpointed independently since v16. Older
   * checkpoints fall back to rebuilding it from the sets.
   */
  private Map<Credential, Credential> stakeDRep = new HashMap<>();

  /**
   * Major used for {@code delegVote}. Below 10 a re-delegation inserts into the new set and leaves
   * the old one ({@code Deleg.hs:350-375}). Nothing known starts at Conway genesis major 9. A
   * from-genesis boot with a positive genesis protocol major calls {@link
   * #seedDRepDelegationProtocolMajor} before any certificate. That seed does not migrate. Major 9
   * remains only when genesis is absent or the major is not positive.
   */
  private int drepDelegationMajor = VoteDelegationState.CONWAY_GENESIS_MAJOR;

  /**
   * Stake credentials whose DRep delegation was cleared by {@code unreg_drep} or stake
   * deregistration. Not inferred from an absent {@link #drepDelegators} entry.
   */
  private Set<Credential> clearedDrepDelegation = new HashSet<>();

  /**
   * Pools scheduled to retire: pool id (hex) → the epoch the retirement takes effect. A
   * pool-retirement certificate records its target here; {@link #reapRetiredPools} drops the pool
   * when the chain crosses into that epoch (cardano-ledger's POOLREAP at the EPOCH rule). A
   * re-registration before then cancels the entry (the pool is removed from {@code psRetiring}).
   */
  private Map<String, Long> pendingRetirements = new HashMap<>();

  /**
   * The pools the most recent Dijkstra-rule boundary's POOLREAP retired (pool id hexes), recorded
   * by {@link #reapRetiredPools} under the Dijkstra epoch rule and restored by its undo record on
   * rollback across that boundary. The governance fold reads it after the tick — the boundary's
   * other half lives outside this state — to drop the retired pools' stake-pool votes (#6379, see
   * {@link LeiosPrototype#cleansRetiredStakePoolVotesAtBoundary()}). Empty before the first such
   * boundary and untouched by a Conway-rule boundary.
   */
  private java.util.Set<String> lastReapedPools = java.util.Set.of();

  /**
   * Re-registrations not yet activated: pool id (hex) → the parameters POOLREAP copies onto the
   * live pool (upstream {@code psFutureStakePoolParams}). Seeded from the snapshot's {@code
   * PState}, and written by every followed re-registration of an already-registered pool, the
   * newest row winning ({@code Pool.hs:303-304}). Emptied at each boundary by {@link
   * #activateFutureStakePools}. Never applied earlier — SNAP must still freeze the pre-activation
   * parameters on the Conway order, and under W49 on Dijkstra's too (POOLUPDATE, after SNAP).
   */
  private Map<String, FutureStakePool> futureStakePools = new HashMap<>();

  /**
   * Registered pools' relays: pool id (hex) → {@link Relay}s, for P2P ledger-peer discovery (NOT
   * reward-relevant — kept separate from {@link #poolParams}, which holds the frozen reward set).
   * Best-effort: not rolled back (a stale relay just yields an unreachable peer that is dropped).
   */
  private Map<String, List<Relay>> poolRelays = new HashMap<>();

  /**
   * each staking credential's UTxO-controlled lovelace, maintained per produced/consumed output.
   */
  private IncrementalStake stake = new IncrementalStake();

  /**
   * CKD-cred: the live tracker's state whose credential-keyed entries this one reuses when it folds
   * the same block (the settled checkpointer's tracker at boot). {@code null} (the default) folds
   * every entry afresh. The other state must already hold this one's seed point ({@link
   * #shareCredentialMapsFrom}, called before either tracker folds): only instance identity changes,
   * since a reused entry is {@code equals} to the one it replaces.
   */
  private volatile LedgerState canonical;

  /**
   * LED13-2: the pre-Conway certificate registration pointers: {@code Ptr(slot, txIx, certIx) →
   * credential} named by stake registrations, with the inverse {@link #pointerByCredential}.
   * Pointer-address UTxO coin ({@code IncrementalStake.byPointer}) resolves to its credential
   * through this map at snapshot time ({@code resolveShelleyInstantStake}, {@code Stake.hs:158}).
   * Empty (and ignored) unless {@link #pointerStakeActive}.
   */
  private Map<Addresses.StakePointer, Credential> stakePointers = new HashMap<>();

  /** LED13-2: the inverse of {@link #stakePointers}: credential → its registration pointer. */
  private Map<Credential, Addresses.StakePointer> pointerByCredential = new HashMap<>();

  /**
   * LED13-2: whether pointer-address UTxO coin counts toward frozen stake snapshots. True while
   * folding pre-Conway eras (Shelley–Babbage), false from the Conway transition on ({@code
   * SnapShots.hs:649} stops resolving pointer stake in Conway). Journaled so a rollback across the
   * transition boundary restores it.
   */
  private boolean pointerStakeActive = false;

  /**
   * the rotating mark/set/go snapshots; {@code null} until {@link #seedSnapshots} from bootstrap.
   */
  private StakeSnapshots snapshots;

  private record CachedDistribution(
      StakeSnapshot snapshot, long poolsVersion, PoolDistribution distribution) {}

  /**
   * A cached Leios committee candidate distribution. Keyed additionally on {@code fromPoolDistr}
   * ({@link LeiosPrototype#selectsLeiosCommitteeFromPoolDistr()}): the candidate set differs by
   * generation (every registered pool under {@code W51A}, the {@code PoolDistr} alone under {@code
   * V12_0}), and the generation can change under a live cache — an explicit {@link
   * #setLeiosPrototype(LeiosPrototype)} switch, or the process-wide {@link LeiosPrototype#arm}
   * landing after a first lookup resolved the unarmed {@code NONE}. A hit on snapshot/version
   * alone would serve the wrong generation's seats.
   */
  private record CachedLeiosDistribution(
      StakeSnapshot snapshot,
      long poolsVersion,
      boolean fromPoolDistr,
      PoolDistribution distribution) {}

  private long registeredPoolsVersion;
  private volatile CachedDistribution cachedGoDistribution;
  private volatile CachedDistribution cachedSetDistribution;
  private volatile CachedDistribution cachedMarkDistribution;
  private volatile CachedLeiosDistribution cachedLeiosSetDistribution;
  private volatile CachedLeiosDistribution cachedLeiosMarkDistribution;

  /** the pots (treasury, reserves, fees); {@code null} until {@link #seedPots} from bootstrap. */
  private Pots pots;

  /**
   * The {@code treasury_donation} (tx body key 22) accrued by the valid transactions folded since
   * the last epoch boundary — upstream's {@code UTxOState.utxosDonation}.
   *
   * <p>cardano-ledger's Conway UTXO rule accrues a <em>valid</em> transaction's donation here
   * ({@code updateTreasuryDonation}: {@code utxosDonationL <>~ treasuryDonation}) and the EPOCH
   * rule moves the accumulated total into the treasury and clears it ({@code
   * Conway/Rules/Epoch.hs}: {@code casTreasuryL <>~ (utxosDonationL <> fold unclaimed)}, then
   * {@code utxosDonationL .~ zero}) — a donation therefore reaches the treasury at the
   * <b>boundary</b>, never at the transaction. The live fold used to drop the field entirely, so
   * its treasury drifted permanently low by Σ donations while {@code requireValueConservation}
   * still charged it (A-MED-17a); {@code api/LedgerAccountingProvider} has always done it correctly
   * with the same pending accumulator.
   *
   * <p>Fed by {@link #accrueTreasuryDonation} — a caller-wired accrual, like {@link #accrueFees} —
   * and drained by {@link #tickEpoch}. Journaled like every other pot mutation, so a reorg that
   * drops the donating transaction (or the boundary itself) unwinds it. Carried by {@link Snapshot}
   * and {@code LedgerStateCheckpointCodec} since checkpoint format v6: a resume mid-epoch used to
   * forget the donations accrued so far in that epoch, leaving the treasury short by exactly that
   * sum at the next boundary. A v2–v5 checkpoint restores it as zero, the pre-bump behaviour.
   */
  private long pendingTreasuryDonation;

  /**
   * The {@code poolDeposit} protocol parameter (deployed pparams idx 6). A pool registered after
   * bootstrap locks this amount. {@code -1} until {@link #seedPoolDeposit}; a retirement of a pool
   * with no stored deposit then refunds nothing. The reap itself refunds {@link #poolDeposits} when
   * the snapshot (or that registration) recorded one — upstream's {@code spsDeposit}
   * (cardano-ledger {@code a8202cd7f3}, {@code PoolReap.hs}).
   *
   * <p><b>BEAN-AR-20260818-25 proposed reading {@link CertState#poolDeposits()} here instead. Do
   * not — it would refund ZERO.</b> That map exists, but nothing populates it with real deposits:
   * the projection at {@code #validationCertState} fills it with {@code 0L} markers (see the {@code
   * poolDepositsAtPoint.put(poolId, 0L)} below). The stored amount is {@code StakePoolState} field
   * 8 on the mainnet snapshot, seeded by {@link #seedPoolDeposits}, not that projection.
   */
  private long poolDeposit = -1;

  /**
   * X38: the {@code keyDeposit} protocol parameter in force (Conway update key 5), the amount a
   * stake registration stores in its account. Upstream stores {@code ppKeyDeposit} at every
   * registration, whether or not the certificate carries a coin (cardano-ledger {@code a8202cd7f3},
   * {@code Conway/Rules/Deleg.hs:236-242, :296-304}; {@code Shelley/Rules/Deleg.hs:305-308}), and a
   * later deregistration refunds what was stored ({@code Shelley/TxCert.hs:633-660}). A deprecated
   * tag-0 registration carries no coin, so {@link #applyStakeCerts} records this value for it.
   *
   * <p>{@code -1} until {@link #seedKeyDeposit}. While it is not positive σ records nothing at a
   * tag-0 registration, and the refund falls back to the parameter of the day, as before X38 (the
   * {@link #rememberPoolDeposit} posture: an unset parameter on a tool or test path is no evidence
   * of what an account deposited). An enacted change is followed at its boundary ({@link
   * #applyEnactedParameterUpdates}), and the value travels in the {@link Snapshot} (checkpoint
   * v13), so a resumed σ records what the live one does.
   */
  private long keyDeposit = -1;

  /**
   * Per-pool registration deposit (pool id hex → lovelace). Seeded from {@code spsDeposit} when the
   * snapshot's {@code StakePoolState} carries it, and recorded at the first registration of a pool
   * that has none. Absent at reap time, the refund is {@link #poolDeposit}. A re-registration does
   * not replace it: upstream's {@code mkStakePoolState} keeps the current deposit.
   */
  private Map<String, Long> poolDeposits = new HashMap<>();

  /**
   * the reward formula params (ρ, τ, a0, nOpt, d) in force for every epoch before the first key of
   * {@link #stagedRewardParams}; {@code null} until {@link #seedRewardParams}.
   */
  private RewardParams rewardParams;

  /**
   * L-RWPP: reward-formula params enacted by governance, keyed by the first epoch they are IN FORCE
   * for. Upstream's reward update reads {@code prevPParams} ({@code PulsingReward.startStep}), i.e.
   * the parameters in force during the epoch being rewarded, so an enactment entering {@code E}
   * must not reach the update computed at the {@code E -> E+1} boundary (which rewards {@code E -
   * 1}) and must reach the one at {@code E+1 -> E+2}. {@link #rewardParamsInForce} resolves an
   * epoch against this map; {@link #tickEpoch} folds every entry no later update can need back into
   * {@link #rewardParams}. Empty unless a {@code ParameterChange} actually changed one of the five.
   */
  private java.util.TreeMap<Long, RewardParams> stagedRewardParams = new java.util.TreeMap<>();

  /** each staking credential's reward balance (the non-UTxO half of its active stake). */
  private Map<Credential, Long> rewardBalances = new HashMap<>();

  /**
   * The Leios prototype generation this fold speaks, or {@code null} for the process-wide
   * {@linkplain LeiosPrototype#active() armed} one (the normal case — {@code node-app} arms it from
   * the network's own genesis at boot, and nothing armed means {@link LeiosPrototype#NONE}, today's
   * deployed generation). Set explicitly only by a test that wants one state to fold differently
   * from the process.
   *
   * <p>ONE field, not one per rule: a single fold cannot speak two generations at once. It decides
   * both the withdrawal arithmetic ({@link #applyTransaction}) and the epoch-boundary order ({@link
   * #tickEpoch}).
   *
   * <p>Resolved lazily rather than captured at construction, mirroring {@code
   * LedgerStateTracker.txLevels}, so a state built before the boot sequence arms still folds with
   * the armed generation.
   */
  private LeiosPrototype leiosPrototype;

  /**
   * Whether an enacted treasury withdrawal that would drive the treasury below zero fails the fold
   * ({@link #applyEnactedWithdrawals}) instead of flooring it at 0 and logging the drift. Upstream
   * never floors: RATIFY bounds the withdrawals by the treasury, so a negative result is a state
   * divergence. A live node keeps the default (floor and log: a follow must not wedge on a drift it
   * can only report); an accounting indexer sets it. Configuration, not state: it is neither
   * journalled nor checkpointed.
   */
  private boolean strictTreasury;

  /** See {@link #strictTreasury}. */
  public void setStrictTreasury(boolean strict) {
    this.strictTreasury = strict;
  }

  /**
   * Withdrawals this fold saw declare MORE than the account held — see {@link #applyTransaction}.
   * Zero on a healthy node: the network validated everything this fold folds, so a positive count
   * means bean's own reward balance for that credential has drifted below the chain's.
   */
  private long withdrawalOverdrawals;

  /**
   * Withdrawals this fold saw declare an amount OTHER than the balance the account held, on the
   * drain-the-account path (every generation below W42). The chain's rule requires the two to be
   * equal (pre-Conway {@code WithdrawalsNotInRewardsDELEGS}, Conway {@code
   * ConwayWdrlNotDelegatedToDRep}/{@code WithdrawalsNotInRewardsCERTS}: the withdrawal must drain
   * the account exactly), so on a fold of a validated chain each withdrawal is an exact reading of
   * the chain's reward balance for that credential, and a positive count means this fold's balance
   * differs from the chain's. Not journalled (a diagnostic counter, as {@link
   * #withdrawalOverdrawals}).
   */
  private long withdrawalMismatches;

  /**
   * The signed sum of (declared - held) over the mismatched withdrawals of {@link
   * #withdrawalMismatches}.
   */
  private long withdrawalMismatchDelta;

  /**
   * Fold this state with {@code prototype}'s generation instead of the process-wide armed one —
   * both the withdrawal arithmetic and the epoch-boundary order. {@code null} restores the armed
   * one. Tests only; production arms once, at boot.
   */
  public void setLeiosPrototype(LeiosPrototype prototype) {
    this.leiosPrototype = prototype;
    // The Leios candidate cache is generation-keyed (CachedLeiosDistribution.fromPoolDistr), and
    // the next lookup re-keys it anyway; clearing here keeps no stale-generation distribution
    // reachable through any other reader between the switch and that lookup.
    this.cachedLeiosSetDistribution = null;
    this.cachedLeiosMarkDistribution = null;
  }

  /**
   * Finding-2 spelling of {@link #setLeiosPrototype(LeiosPrototype)}, kept so the withdrawal tests
   * that named it compile and pass untouched. The generation is one per fold, not one per rule.
   */
  public void setWithdrawalPrototype(LeiosPrototype prototype) {
    setLeiosPrototype(prototype);
  }

  /**
   * The generation in force for this fold — the explicit one, else the process's.
   *
   * <p>Public because the boundary order is decided in two places that MUST agree: this class
   * ({@link #tickEpoch}) and the one caller that supplies it the enacted gov-action ids ({@code
   * LedgerStateTracker.advanceEpochTo}). A caller reading {@link LeiosPrototype#active()} directly
   * would disagree with a state a test has overridden, and would then return enacted deposits on
   * the far side of the freeze from every other boundary effect.
   */
  public LeiosPrototype leiosPrototype() {
    LeiosPrototype explicit = leiosPrototype;
    return explicit != null ? explicit : LeiosPrototype.active();
  }

  /**
   * See {@link #withdrawalOverdrawals} — the clamped-withdrawal count over this fold's lifetime.
   */
  public long withdrawalOverdrawals() {
    return withdrawalOverdrawals;
  }

  /**
   * See {@link #withdrawalMismatches}: drained withdrawals whose declared amount was not the held
   * balance.
   */
  public long withdrawalMismatches() {
    return withdrawalMismatches;
  }

  /** See {@link #withdrawalMismatchDelta}. */
  public long withdrawalMismatchDelta() {
    return withdrawalMismatchDelta;
  }

  /** The sum of every reward balance this ledger holds. */
  public long rewardBalanceTotal() {
    long total = 0L;
    for (long balance : rewardBalances.values()) {
      total = Math.addExact(total, balance);
    }
    return total;
  }

  /**
   * A read-only view of every reward balance (credential to lovelace); do not retain across folds.
   */
  public Map<Credential, Long> rewardBalancesView() {
    return java.util.Collections.unmodifiableMap(rewardBalances);
  }

  /**
   * DEBUG-EPOCHSTATE live assembly: a read-only view of every stake delegation (staking credential
   * to the 28-byte pool-id hash it delegates to); do not retain across folds. A credential with no
   * entry delegates to no pool (its {@code ConwayAccountState} carries {@code null}).
   */
  public Map<Credential, byte[]> delegationsView() {
    return java.util.Collections.unmodifiableMap(delegations);
  }

  /**
   * Monotone version of the reward/registration state — see {@link #bumpAccountsVersion()}. Stamped
   * onto every {@link Accounts} snapshot so a recorded verdict names the ledger instant it was
   * computed at.
   *
   * <p>It is <b>not</b> a gate on revalidation, and using it as one was a defect: the held set is
   * itself account state, so a held transaction that registers or drains an account can be dropped
   * (expiry, a spent input, eviction) while this version never moves — leaving a dependent held
   * transaction judged against an overlay that no longer reflects reality. Withdrawal-bearing
   * transactions are therefore re-checked unconditionally (#204).
   */
  private long accountsVersion;

  /** blocks each pool made in the current epoch ({@code nesBcur}); pool id (hex) → count. */
  private Map<String, Long> blocksThisEpoch = new HashMap<>();

  /**
   * Bounded cache of 28-byte pool-id hashes to their lowercase hex string for {@link
   * #recordBlock(byte[])}.
   */
  private Map<BytesKey, String> poolIdHexCache = new HashMap<>();

  /** blocks each pool made in the previous epoch ({@code nesBprev}) — the reward calc input. */
  private Map<String, Long> blocksPrevEpoch = new HashMap<>();

  /**
   * #158 — tracked governance-action deposits awaiting return. When a gov action is removed at an
   * epoch boundary, its {@code govActionDeposit} is returned to its return account's reward balance
   * — raising that credential's active stake (the σ <em>reward</em> half). cardano-ledger does this
   * in the EPOCH rule <em>after</em> SNAP ({@code Epoch.hs}: SNAP precedes {@code
   * returnProposalDeposits}), so a return processed entering epoch {@code E} is reflected in the
   * <em>next</em> frozen mark, not the one frozen at the same boundary. Keyed by {@link
   * Governance.GovActionId}; seeded from the bootstrap gov state ({@link #seedProposalDeposits})
   * and extended as the followed chain tables proposals ({@link #applyTransaction}). Only the
   * <b>expiry</b> removal is implemented — the dominant case on a low-governance chain; an
   * enacted/pruned action is currently returned at its expiry epoch (a few epochs late) until
   * recurring RATIFY enact is wired (see {@link #refundExpiredProposalDeposits}).
   *
   * <p>Public because it is part of the {@link Snapshot} checkpoint value ({@link
   * #proposalDeposits()}) the {@link LedgerStateCheckpointCodec} serializes — this accumulator
   * evolves between boundaries (proposals tabled / returned) so it cannot be re-seeded and must be
   * captured verbatim.
   */
  public record ProposalDeposit(long deposit, Credential returnCredential, long expiresAfter) {}

  private Map<Governance.GovActionId, ProposalDeposit> proposalDeposits = new HashMap<>();

  /**
   * {@code govActionLifetime} (deployed pparam idx 26): a tabled gov action expires after {@code
   * proposedEpoch + govActionLifetime}. {@code -1} = unseeded — a proposal tabled live is then not
   * tracked for a deposit return (the seeded ones, which carry their own {@code expiresAfter},
   * still are). Seeded from the bootstrap pparams via {@link #seedGovActionLifetime}.
   */
  private long govActionLifetime = -1;

  /**
   * The bounded per-block undo log (plan item 4): {@code 0} disables journaling (seeding / fresh
   * chain / unit tests); a positive {@code k} keeps the last {@code k} blocks' inverse closures so
   * a reorg within {@code k} undoes precisely. Mirrors {@link LedgerDb}'s bounded diff history.
   */
  private int journalK = 0;

  private Deque<BlockUndo> history = new ArrayDeque<>();
  private BlockUndo current;

  /** Exact state reached by undoing every retained frame: seed, then newest evicted point. */
  private LedgerPoint historyFloor;

  /** HC21: the point just below the oldest retained frame (the journal's anchor), if known. */
  private LedgerPoint journalAnchor;

  private boolean journalAnchorKnown;

  /** HC21: the live past-point pins; every one is consulted on rollback and on eviction. */
  private final List<Pin> pins = new ArrayList<>();

  /**
   * HC21 F6: the entries of the merged prior overlays the pins' views read (each built from the
   * priors above its base, {@link Pin#combined}), beyond the journal itself. Written under the
   * writer monitor, read lock-free by a metrics gauge ({@link #pinOverlayEntries}).
   */
  private volatile long pinOverlayEntries;

  /** HC21: rollbacks that undid at least one frame; a pin view cache revalidates on change. */
  private long rollbacks;

  /**
   * Slot of the oldest frame still in {@link #history}, or {@link Long#MAX_VALUE} while nothing is
   * retained yet (before the first commit, or with journaling off — {@link #journalK} {@code <= 0},
   * under which {@link #history} never gains a frame at all). {@code volatile}: {@link
   * #journalRetains} is read from the async MONITOR worker thread (K-KPARAM / WS33 stale-pin
   * review, reward/cert-history class), well after the fold thread that owns {@link #history} has
   * moved on, mirroring {@code SnapshotUtxoLsm}'s {@code volatile settledPoint}. {@code MAX_VALUE}
   * as the "nothing retained" value means every real point reads as not-yet-retained rather than
   * falsely "found" — the same direction {@link #lookupAt} itself fails in when {@link #history} is
   * empty.
   */
  /** Inclusive lower slot bound, published for the cheap asynchronous retention pre-check. */
  private volatile long oldestRetainedSlot = Long.MAX_VALUE;

  /**
   * The σ-fold census (see {@link #sigmaFoldCensus()}): monotonic, never journaled — a reorg must
   * not decrement the count of transactions the fold failed to apply.
   */
  private final SigmaFoldCensus sigmaFoldCensus = new SigmaFoldCensus();

  /**
   * One block's inverse closures, applied LIFO so a key touched repeatedly restores its pre-block
   * value.
   */
  private static final class BlockUndo {
    final LedgerPoint point;
    final List<Runnable> undos = new ArrayList<>();
    final Map<Credential, AccountPrior> priorAccounts = new HashMap<>();
    final Map<String, Boolean> priorRegisteredPools = new HashMap<>();

    /** First-touch DRep deposit before this block; {@link OptionalLong#empty()} = not recorded. */
    final Map<Credential, OptionalLong> priorDRepDeposits = new HashMap<>();

    /** First-touch effective stake deposit, including bootstrap deposits; empty means unknown. */
    final Map<Credential, Optional<Long>> priorStakeDeposits = new HashMap<>();

    /**
     * HC21: whether this frame records typed priors ({@link #recordTypedPriors}); a past-point view
     * can be taken only above frames that do.
     */
    boolean typed;

    /**
     * HC21: the typed first-touch prior of every journaled field this block changed, keyed by the
     * field and then by the map key ({@link JournalOverlay#ABSENT} = the key did not exist). A
     * past-point view reads these; rollback still runs {@link #undos}. {@link #NO_PRIORS} (never
     * written: an untyped frame takes no notes) when the frame is untyped.
     */
    java.util.EnumMap<JField, Map<Object, Object>> priors;

    /** HC21: whole-field priors, for the mutators that replace a whole field. */
    java.util.EnumMap<JField, Map<Object, Object>> wholes;

    /** HC21: how many typed priors this frame holds; a view cache revalidates on change. */
    int notes;

    /** HC21: the point this block was applied on, or {@code null} when not known. */
    LedgerPoint parent;

    /** HC21 self-check only: the undo sites recorded on this frame, until a pin verified them. */
    List<String> sites;

    BlockUndo(LedgerPoint point, boolean typed) {
      this.point = point;
      this.typed = typed;
      this.priors = typed ? new java.util.EnumMap<>(JField.class) : NO_PRIORS;
      this.wholes = typed ? new java.util.EnumMap<>(JField.class) : NO_PRIORS;
    }

    /** HC21: forget this frame's typed priors (recording was switched off). */
    void dropPriors() {
      typed = false;
      priors = NO_PRIORS;
      wholes = NO_PRIORS;
      notes = 0;
    }
  }

  /**
   * HC21: the priors of an untyped frame. Shared and never written: {@link #noteInto} and {@link
   * #noteWholeInto} return before writing to an untyped frame.
   */
  private static final java.util.EnumMap<JField, Map<Object, Object>> NO_PRIORS =
      new java.util.EnumMap<>(JField.class);

  /**
   * HC21: whether frames record typed priors. On by default (every journaled test and tool); the
   * node switches it off, before following, when LocalStateQuery past points are neither served nor
   * shadowed, so a default node pays nothing for them ({@link #recordTypedPriors}).
   */
  private volatile boolean typedPriors = true;

  private record AccountPrior(boolean registered, long balance) {}

  /** Start from empty state (a fresh chain). A snapshot-seeded constructor follows in 1b step 2. */
  public LedgerState() {}

  /**
   * LED13-2: whether pointer-address UTxO coin counts toward frozen stake snapshots (see {@link
   * #pointerStakeActive}). Journaled: a rollback across the Conway transition boundary restores the
   * pre-Conway posture.
   */
  public void setPointerStakeActive(boolean active) {
    if (pointerStakeActive == active) {
      return;
    }
    boolean prior = pointerStakeActive;
    noteScalar(Scalar.POINTER_STAKE_ACTIVE);
    recordUndo(() -> pointerStakeActive = prior);
    pointerStakeActive = active;
  }

  /** LED13-2: whether pointer-address UTxO coin counts toward frozen stake snapshots. */
  public boolean pointerStakeActive() {
    return pointerStakeActive;
  }

  /**
   * LED13-2: record {@code cred}'s certificate registration pointer (journaled on both maps, so a
   * rollback drops it).
   */
  private void putStakePointer(Credential cred, Addresses.StakePointer ptr) {
    Addresses.StakePointer priorPtr = pointerByCredential.get(cred);
    Credential priorCred = stakePointers.get(ptr);
    noteKey(JField.POINTER_BY_CREDENTIAL, cred);
    noteKey(JField.STAKE_POINTERS, ptr);
    recordUndo(
        () -> {
          if (priorPtr == null) {
            pointerByCredential.remove(cred);
          } else {
            pointerByCredential.put(cred, priorPtr);
          }
          if (priorCred == null) {
            stakePointers.remove(ptr);
          } else {
            stakePointers.put(ptr, priorCred);
          }
        });
    pointerByCredential.put(cred, ptr);
    stakePointers.put(ptr, cred);
  }

  /** LED13-2: drop {@code cred}'s certificate registration pointer (journaled). */
  private void removeStakePointer(Credential cred) {
    noteKey(JField.POINTER_BY_CREDENTIAL, cred);
    Addresses.StakePointer priorPtr = pointerByCredential.remove(cred);
    if (priorPtr == null) {
      return;
    }
    noteKey(JField.STAKE_POINTERS, priorPtr);
    Credential priorCred = stakePointers.get(priorPtr);
    if (priorCred != null && priorCred.equals(cred)) {
      stakePointers.remove(priorPtr);
    }
    recordUndo(
        () -> {
          pointerByCredential.put(cred, priorPtr);
          if (priorCred != null && priorCred.equals(cred)) {
            stakePointers.put(priorPtr, cred);
          }
        });
  }

  /**
   * Fold one transaction's stake-side certificates into the running state in <b>transaction (wire)
   * order</b> — the order {@link StakeDelegationCerts.TxStakeCerts#ordered()} preserves, matching
   * cardano-ledger's strict left-to-right {@code CERTS} fold (LED-2). The earlier grouped-by-kind
   * fold (all registrations, then delegations, …, de-registrations last) diverged on valid intra-tx
   * orderings and under-counted leadership σ:
   *
   * <ul>
   *   <li>{@code [dereg C, reg C]} — grouped ran the (no-op) registration first and the
   *       de-registration last, leaving C unregistered; the chain ends with C registered.
   *   <li>{@code [pool_retirement P, pool_registration P]} — grouped cancelled the
   *       (not-yet-present) retirement first and scheduled it afterwards, so P was reaped; the
   *       chain keeps P.
   * </ul>
   *
   * <p>Each per-certificate effect is unchanged from before — only the order is now honoured.
   * Registrations record the explicit Conway deposit (X38: a tag-0 registration carries none and
   * records the {@link #keyDeposit} in force, or nothing while that is unknown, when the query
   * falls back to {@code keyDeposit}); a (re-)registration cancels any pending pool retirement; a
   * de-registration drops the credential's delegation and refunded deposit. Pool retirements are
   * recorded by id and take effect only at the epoch boundary ({@link #reapRetiredPools}). MIR is a
   * pre-Conway effect (tag 6), always empty on the live Conway path.
   */
  public void applyStakeCerts(StakeDelegationCerts.TxStakeCerts certs) {
    applyStakeCerts(certs, -1L, -1);
  }

  /**
   * LED13-2: fold one transaction's certificates in wire order, additionally recording the
   * certificate registration pointers ({@code Ptr(slot, txIx, certIx)}) that pre-Conway
   * pointer-address UTxO resolves through. {@code slot}/{@code txIx} are the transaction's chain
   * position; negative values (or a negative {@code certIndex} on a registration, e.g. a
   * programmatically built one) record no pointer.
   */
  public void applyStakeCerts(StakeDelegationCerts.TxStakeCerts certs, long slot, int txIx) {
    // N4: taken before the deposit record below folds this transaction's reg_drep / unreg_drep.
    Map<Credential, Boolean> drepRegistered = drepRegistrationsBefore(certs);
    for (StakeDelegationCerts.StakeCert cert : certs.ordered()) {
      switch (cert) {
        case StakeDelegationCerts.StakeRegistration reg -> {
          addRegistered(reg.cred());
          if (slot >= 0 && txIx >= 0 && reg.certIndex() >= 0) {
            putStakePointer(reg.cred(), mkPtrNormalized(slot, txIx, reg.certIndex()));
          }
          // The deposit the account stores. A Conway reg cert carries it (DELEG requires it to be
          // ppKeyDeposit); X38: a tag-0 registration carries none, and upstream stores
          // ppKeyDeposit for it too (a8202cd7f3 Conway/Rules/Deleg.hs:236-242), so the parameter
          // in force is recorded. With that parameter unknown nothing is recorded, and the refund
          // falls back to the parameter of the day.
          OptionalLong deposit = reg.deposit().isPresent() ? reg.deposit() : keyDepositInForce();
          deposit.ifPresent(d -> putStakeDeposit(reg.cred(), d));
        }
        case StakeDelegationCerts.PoolDelegation d -> putDelegation(d.staker(), d.poolId());
        case StakeDelegationCerts.PoolRegistration p -> {
          String poolIdHex = HEX.formatHex(p.poolId());
          boolean reRegistration = registeredPools.containsKey(poolIdHex);
          // C2: a new registration takes effect now, a re-registration at the next boundary.
          // W42 stamps the voting key at adoption (POOLREAP), not at certificate time, and only
          // when the adopted key differs from the active one. Below W42 every registration still
          // adds its effective epoch here.
          if (w42BlsStampRule()) {
            if (!reRegistration) {
              adoptW42BlsKey(poolIdHex, Optional.empty(), p.params().rawLeiosKey(), currentEpoch());
            }
          } else {
            stampPoolRegistration(poolIdHex, reRegistration ? currentEpoch() + 1 : currentEpoch());
          }
          if (reRegistration) {
            // WS40 (WS37 H2+H3): cardano-ledger a8202cd7f3 Shelley/Rules/Pool.hs:277-306, the POOL
            // rule of every era. A re-registration writes only psFutureStakePoolParams (Map.insert:
            // the newest wins, also over a snapshot-seeded row) and leaves psStakePools alone.
            // POOLREAP activates it (activateFutureStakePools), after SNAP on the pre-W42 arm and
            // before it on the W42 arm, so the frozen parameters and the leader VRF follow the
            // upstream timing of each EPOCH rule.
            putFutureStakePool(poolIdHex, new FutureStakePool(p.vrfKeyHash(), p.params()));
          } else {
            putPool(poolIdHex, p.vrfKeyHash());
            putPoolParams(poolIdHex, p.params());
          }
          cancelRetirement(poolIdHex); // a (re-)registration cancels any pending retirement
        }
        case StakeDelegationCerts.PoolRetirement p ->
            scheduleRetirement(HEX.formatHex(p.poolId()), p.epoch());
        case StakeDelegationCerts.StakeDeregistration dereg -> {
          removeRegistered(dereg.cred());
          removeDelegation(dereg.cred()); // a deregistered credential no longer delegates
          removeStakeDeposit(dereg.cred()); // the deposit was refunded — no longer owed
          removeStakePointer(dereg.cred()); // LED13-2: its pointer resolves no more
        }
        case StakeDelegationCerts.LeiosKeyRegistration k ->
            putPoolLeiosKey(HEX.formatHex(k.poolId()), k.blsPubKey(), k.blsPop());
        case StakeDelegationCerts.DRepRegistration r -> putDRepDeposit(r.drep(), r.deposit());
        case StakeDelegationCerts.DRepDeregistration u -> removeDRepDeposit(u.drep());
        case StakeDelegationCerts.MirMove mir -> applyMir(mir);
        // DEBUG-EPOCHSTATE gate 1: anchor updates travel in `drepCerts`, never in `ordered`
        // (the decoder only adds stake/pool/MIR certs there) — the drepCerts loop below applies
        // them in wire order.
        case StakeDelegationCerts.DRepAnchorUpdate ignored -> {}
      }
    }
    // L-REFUND-DREPSEED: the DRep deposit record, in wire order among themselves (see
    // TxStakeCerts#drepCerts for why after `ordered` is equivalent).
    for (StakeDelegationCerts.StakeCert cert : certs.drepCerts()) {
      switch (cert) {
        case StakeDelegationCerts.DRepRegistration r -> putDRepDeposit(r.drep(), r.deposit());
        case StakeDelegationCerts.DRepDeregistration u -> {
          removeDRepDeposit(u.drep());
          removeDRepAnchor(u.drep());
        }
        // DEBUG-EPOCHSTATE gate 1: reg (16) and update (18) anchors, in wire order.
        case StakeDelegationCerts.DRepAnchorUpdate a -> putDRepAnchor(a.drep(), a.anchorCbor());
        default -> throw new IllegalArgumentException("not a DRep certificate: " + cert);
      }
    }
    // WS11: drepDelegs, in wire order. Upstream clearDRepDelegations (GovCert.hs:246-254) drops the
    // set on unreg_drep; a vote-delegation moves one stake credential; a stake deregistration
    // removes it. Folded from delegatorChanges rather than `ordered` so the relative order of a
    // vote-deleg and an unreg_drep is the certificate order. N4: a reg_drep is in that order too,
    // so a vote-deleg sees its target registered exactly when an earlier certificate, or an
    // earlier transaction, registered it. The deposit record above cannot answer that: it already
    // holds the whole transaction.
    for (StakeDelegationCerts.DRepDelegatorChange change : certs.delegatorChanges()) {
      switch (change) {
        case StakeDelegationCerts.DRepDelegatorChange.Move m ->
            moveDRepDelegator(
                m.staker(),
                m.drep(),
                m.drep() != null
                    && drepRegistered.getOrDefault(m.drep(), drepDeposits.containsKey(m.drep())));
        case StakeDelegationCerts.DRepDelegatorChange.RegisterDRep r ->
            drepRegistered.put(r.drep(), true);
        case StakeDelegationCerts.DRepDelegatorChange.DropDRep d -> {
          dropDRepDelegators(d.drep());
          drepRegistered.put(d.drep(), false);
        }
        case StakeDelegationCerts.DRepDelegatorChange.DropStake d -> dropStakeDelegator(d.staker());
      }
    }
  }

  /**
   * For each DRep this transaction registers or unregisters: whether it was registered before the
   * transaction. The deposit record ({@link #drepDeposits}) is membership of upstream's {@code
   * vsDReps}: only {@code reg_drep} inserts a key ({@code Conway/Rules/GovCert.hs:233}) and only
   * {@code unreg_drep} deletes one ({@code :245}). A DRep the transaction does not touch is read
   * from the record directly.
   */
  private Map<Credential, Boolean> drepRegistrationsBefore(
      StakeDelegationCerts.TxStakeCerts certs) {
    Map<Credential, Boolean> before = new HashMap<>();
    for (StakeDelegationCerts.DRepDelegatorChange change : certs.delegatorChanges()) {
      Credential drep =
          switch (change) {
            case StakeDelegationCerts.DRepDelegatorChange.RegisterDRep r -> r.drep();
            case StakeDelegationCerts.DRepDelegatorChange.DropDRep d -> d.drep();
            default -> null;
          };
      if (drep != null) {
        before.putIfAbsent(drep, drepDeposits.containsKey(drep));
      }
    }
    return before;
  }

  /**
   * The stake credentials currently in {@code drep}'s {@code drepDelegs}. Empty when this DRep has
   * none <em>or</em> when the set is unknown (a checkpoint older than v10, or a v10 stream that
   * carried no delegators). Callers must not treat empty as "nobody delegates".
   */
  public Set<Credential> delegatorsOf(Credential drep) {
    Set<Credential> members = drepDelegators.get(drep);
    return members == null || members.isEmpty() ? Set.of() : Set.copyOf(members);
  }

  /**
   * Whether {@code staker}'s DRep delegation was cleared by an {@code unreg_drep} or a stake
   * deregistration folded into this state. False after {@link #restore}: the cleared set is not
   * checkpointed, and guessing "not delegated" would reject withdrawals the network accepts.
   */
  public boolean drepDelegationCleared(Credential staker) {
    return clearedDrepDelegation.contains(staker);
  }

  /**
   * Seed {@code drepDelegs} from a snapshot {@code VState}. Not journaled. Does not mark anyone
   * cleared.
   */
  public void seedDRepDelegators(Map<Credential, Set<Credential>> byDrep) {
    if (byDrep == null) {
      return;
    }
    for (Map.Entry<Credential, Set<Credential>> e : byDrep.entrySet()) {
      if (e.getKey() == null || e.getValue() == null) {
        continue;
      }
      Set<Credential> members = new HashSet<>(e.getValue());
      members.remove(null);
      if (members.isEmpty()) {
        continue;
      }
      drepDelegators.put(e.getKey(), members);
      for (Credential staker : members) {
        stakeDRep.put(staker, e.getKey());
      }
    }
  }

  /**
   * The major {@link #moveDRepDelegator} is using. Conway genesis major 9 until a seed replaces it.
   */
  public int drepDelegationProtocolMajor() {
    return drepDelegationMajor;
  }

  /**
   * Install the major already in force. Does not run the major-10 migration. A from-genesis boot
   * calls this before the first certificate. The listener that follows the governance tracker's
   * seed is attached later, so that seed alone leaves this index at 9.
   */
  public void seedDRepDelegationProtocolMajor(int major) {
    this.drepDelegationMajor = major;
  }

  /**
   * Enacted major for this state's DRep-delegation index. Crossing into 10 rebuilds {@code
   * drepDelegs} from the account pointers and drops a pointer at an unregistered DRep. {@code
   * registeredDReps} is the post-unreg registered set (deposits still recorded, or any other
   * registration source the caller has).
   *
   * <p>WS37 L1: the listener delivers this after the boundary block is committed, with no frame
   * open. Upstream runs HARDFORK inside that block's EPOCH transition ({@code
   * Conway/Rules/Epoch.hs:371-375}), so the migration and the prior major are journaled on that
   * block's frame ({@link #recordUndoOnNewestFrame}); a rollback below it restores both.
   */
  public void setDRepDelegationProtocolMajor(int major, Set<Credential> registeredDReps) {
    if (drepDelegationMajor < VoteDelegationState.POST_BOOTSTRAP_MAJOR
        && major >= VoteDelegationState.POST_BOOTSTRAP_MAJOR) {
      migrateDRepDelegations(registeredDReps == null ? Set.of() : registeredDReps);
    }
    int priorMajor = drepDelegationMajor;
    if (priorMajor != major) {
      noteScalarOnNewestFrame(Scalar.DREP_DELEGATION_MAJOR);
      recordUndoOnNewestFrame(() -> drepDelegationMajor = priorMajor);
    }
    drepDelegationMajor = major;
  }

  private void migrateDRepDelegations(Set<Credential> registeredDReps) {
    noteWholeOnNewestFrame(JField.STAKE_DREP);
    noteWholeOnNewestFrame(JField.DREP_DELEGATORS);
    noteWholeOnNewestFrame(JField.CLEARED_DREP_DELEGATION);
    Map<Credential, Credential> prior = new HashMap<>(stakeDRep);
    Map<Credential, Set<Credential>> priorSets = new HashMap<>();
    drepDelegators.forEach((drep, members) -> priorSets.put(drep, new HashSet<>(members)));
    Set<Credential> priorCleared = new HashSet<>(clearedDrepDelegation);
    recordUndoOnNewestFrame(
        () -> {
          stakeDRep.clear();
          stakeDRep.putAll(prior);
          drepDelegators.clear();
          priorSets.forEach((drep, members) -> drepDelegators.put(drep, new HashSet<>(members)));
          clearedDrepDelegation.clear();
          clearedDrepDelegation.addAll(priorCleared);
        });
    drepDelegators.clear();
    List<Credential> dangling = new ArrayList<>();
    for (Map.Entry<Credential, Credential> e : stakeDRep.entrySet()) {
      if (registeredDReps.contains(e.getValue())) {
        drepDelegators.computeIfAbsent(e.getValue(), k -> new HashSet<>()).add(e.getKey());
      } else {
        dangling.add(e.getKey());
      }
    }
    for (Credential staker : dangling) {
      stakeDRep.remove(staker);
      clearedDrepDelegation.add(staker);
    }
  }

  /**
   * One vote delegation. {@code drepRegistered}: whether the credentialed target is registered
   * where this certificate stands. Upstream inserts with {@code Map.adjust} on {@code vsDReps}
   * ({@code Conway/Rules/Deleg.hs:366-368}): {@code drepDelegs} is a field of a registered DRep's
   * state, so a target that is not registered has no set to join, and the account's own pointer is
   * set all the same ({@code :377-379}). Only the bootstrap phase can meet such a target. From
   * major 10 the rule refuses the delegation ({@code :223-229}), so there the flag is not read, and
   * a state that does not know its registrations (a checkpoint older than v9) still moves.
   */
  private void moveDRepDelegator(Credential staker, Credential drep, boolean drepRegistered) {
    Credential priorDrep = stakeDRep.get(staker);
    boolean priorMember = isDRepDelegator(priorDrep, staker);
    boolean priorCleared = clearedDrepDelegation.contains(staker);
    boolean priorDestinationMember = isDRepDelegator(drep, staker);
    noteDRepDelegator(staker, priorDrep, drep);
    recordUndo(
        () -> {
          restoreDRepDelegator(staker, priorDrep, priorMember, priorCleared);
          // PV9 can already retain membership at the destination independently of the pointer.
          // Undoing D2 -> D1 must preserve that earlier D1 membership from D1 -> D2.
          if (priorDestinationMember) {
            drepDelegators.computeIfAbsent(drep, k -> new HashSet<>()).add(staker);
          }
        });
    clearedDrepDelegation.remove(staker);
    boolean bootstrap = drepDelegationMajor < VoteDelegationState.POST_BOOTSTRAP_MAJOR;
    // PV9 credentialed re-delegation inserts only. Abstain, a first delegation, and PV10+ move.
    boolean keepOld = bootstrap && priorDrep != null && drep != null;
    if (!keepOld) {
      detachDRepDelegator(staker);
    }
    if (drep != null) {
      if (!bootstrap || drepRegistered) {
        drepDelegators.computeIfAbsent(drep, k -> new HashSet<>()).add(staker);
      }
      stakeDRep.put(staker, drep);
    }
  }

  private void dropStakeDelegator(Credential staker) {
    Credential priorDrep = stakeDRep.get(staker);
    boolean priorMember = isDRepDelegator(priorDrep, staker);
    boolean priorCleared = clearedDrepDelegation.contains(staker);
    noteDRepDelegator(staker, priorDrep, null);
    recordUndo(() -> restoreDRepDelegator(staker, priorDrep, priorMember, priorCleared));
    detachDRepDelegator(staker);
    clearedDrepDelegation.add(staker);
  }

  /** Whether {@code staker} is in {@code drep}'s set. False for a null DRep. */
  private boolean isDRepDelegator(Credential drep, Credential staker) {
    Set<Credential> members = drep == null ? null : drepDelegators.get(drep);
    return members != null && members.contains(staker);
  }

  private void dropDRepDelegators(Credential drep) {
    Set<Credential> members = drepDelegators.get(drep);
    if (members == null || members.isEmpty()) {
      return;
    }
    List<Credential> copy = List.copyOf(members);
    Map<Credential, Credential> priorAccount = new HashMap<>();
    Map<Credential, Boolean> priorCleared = new HashMap<>();
    for (Credential staker : copy) {
      priorAccount.put(staker, stakeDRep.get(staker));
      priorCleared.put(staker, clearedDrepDelegation.contains(staker));
      noteKey(JField.STAKE_DREP, staker);
      noteKey(JField.CLEARED_DREP_DELEGATION, staker);
    }
    noteKey(JField.DREP_DELEGATORS, drep);
    recordUndo(
        () -> {
          drepDelegators.put(drep, new HashSet<>(copy));
          for (Credential staker : copy) {
            clearedDrepDelegation.remove(staker);
            Credential prior = priorAccount.get(staker);
            if (prior == null) {
              stakeDRep.remove(staker);
            } else {
              stakeDRep.put(staker, prior);
            }
            if (Boolean.TRUE.equals(priorCleared.get(staker))) {
              clearedDrepDelegation.add(staker);
            }
          }
        });
    // The DRep state goes away with its set. Every member's account delegation becomes Nothing,
    // even one whose current pointer has already moved (the PV9 stale-membership case).
    drepDelegators.remove(drep);
    for (Credential staker : copy) {
      stakeDRep.remove(staker);
      clearedDrepDelegation.add(staker);
    }
  }

  private void detachDRepDelegator(Credential staker) {
    Credential old = stakeDRep.remove(staker);
    if (old == null) {
      return;
    }
    Set<Credential> members = drepDelegators.get(old);
    if (members == null) {
      return;
    }
    members.remove(staker);
    if (members.isEmpty()) {
      drepDelegators.remove(old);
    }
  }

  /**
   * Undo of a move or a stake deregistration. {@code priorMember}: whether the staker was in {@code
   * priorDrep}'s set. It was not when the pointer named a DRep that was unregistered at the
   * delegation, and the undo must not put it there.
   */
  private void restoreDRepDelegator(
      Credential staker, Credential priorDrep, boolean priorMember, boolean priorCleared) {
    detachDRepDelegator(staker);
    clearedDrepDelegation.remove(staker);
    if (priorDrep != null) {
      if (priorMember) {
        drepDelegators.computeIfAbsent(priorDrep, k -> new HashSet<>()).add(staker);
      }
      stakeDRep.put(staker, priorDrep);
    }
    if (priorCleared) {
      clearedDrepDelegation.add(staker);
    }
  }

  /**
   * Apply one pre-Conway move-instantaneous-rewards effect (Shelley→Alonzo {@code
   * move_instantaneous_reward} = {@code [ 0/1, {* stake_credential => delta_coin} / coin ]},
   * cardano-ledger {@code applyMIR}): funds are drawn from the source pot — {@code fromReserves}
   * true = reserves, false = treasury — and either
   *
   * <ul>
   *   <li><b>credited to reward accounts</b> ({@link StakeDelegationCerts.MirMove#rewardDeltas},
   *       per-credential signed deltas), the source pot decreasing by their net sum; or
   *   <li><b>moved to the other pot</b> ({@link StakeDelegationCerts.MirMove#crossPotCoin}, a
   *       single {@code coin}) — reserves↔treasury. The coin must not exceed the source pot ({@code
   *       InsufficientForTransferDELEG}); one that does is refused with an {@link
   *       IllegalStateException} before anything moves (S7).
   * </ul>
   *
   * <p>A no-op when the pots are not seeded. Pot moves ({@link #setPots}) and reward credits
   * ({@link #mergeReward}) are journaled, so a reorg that drops the MIR tx restores the pots +
   * balances exactly. cardano-ledger's DELEG rule requires every MIR target to be a registered
   * stake credential (an invalid tx otherwise); folding only chain-valid txs, we credit each delta
   * as given — the drawn total matches the cert regardless, so pot conservation holds.
   *
   * <p><b>Timing residual (vs #42/cardano-ledger):</b> the ledger <em>accumulates</em> MIR into
   * {@code InstantaneousRewards} during the epoch and applies it at the epoch-boundary MIR rule
   * (after SNAP); bean applies it at cert-fold time, so a MIR's reward credit lands in the very
   * next frozen {@code mark} rather than the boundary-after. On the low-MIR mainnet history this
   * shifts a credit by at most one boundary; the byte-exact boundary-timed application is #42's to
   * finalise.
   */
  public void applyMir(StakeDelegationCerts.MirMove mir) {
    if (pots == null) {
      return; // pots not seeded: no pot to move funds from
    }
    if (mir.isCrossPot()) {
      long amt = mir.crossPotCoin().getAsLong();
      // S7: `coin <= available ?! InsufficientForTransferDELEG` (cardano-ledger a8202cd7f3,
      // Shelley/Rules/Deleg.hs:404-406; :369-371 at cardano-ledger-conway-1.22.1.0). The coin is a
      // Word64 carried in a long (Coin.hs:108-109), so 2^63 and above read negative here: more
      // than any pot. `available` (availableAfterMIR, Shelley/LedgerState/NewEpochState.hs:37-41)
      // is the pot less the epoch's earlier MIRs, which is the pot as held here, every MIR being
      // applied when it is folded. Refused before anything moves; unchecked, the signed sums
      // below stored both pots as wrapped values.
      long available = mir.fromReserves() ? pots.reserves() : pots.treasury();
      if (amt < 0 || amt > available) {
        throw new IllegalStateException(
            "MIR transfer of "
                + Long.toUnsignedString(amt)
                + " lovelace exceeds the "
                + (mir.fromReserves() ? "reserves" : "treasury")
                + " it is drawn from ("
                + available
                + "): InsufficientForTransferDELEG");
      }
      // Move amt from the source pot to the other pot (fees untouched).
      if (mir.fromReserves()) {
        setPots(new Pots(pots.treasury() + amt, pots.reserves() - amt, pots.fees()));
      } else {
        setPots(new Pots(pots.treasury() - amt, pots.reserves() + amt, pots.fees()));
      }
      return;
    }
    // HC45: judge every delta before anything moves. Upstream's DELEG keeps each credential's
    // accumulated MIR non-negative and the total within the pot, in unbounded Coin
    // (Shelley/Rules/Deleg.hs:374-400, 447-463). Bean credits a MIR when it is folded, not at the
    // boundary (the timing residual above), so a later negative delta can meet a balance already
    // spent: it takes at most what the account holds (never a negative balance), and the pot gets
    // back exactly what was taken. A sum beyond long range fails closed (ArithmeticException).
    Map<Credential, Long> applied = new java.util.LinkedHashMap<>();
    long net = 0;
    for (Map.Entry<Credential, Long> e : mir.rewardDeltas().entrySet()) {
      long delta = e.getValue();
      if (delta < 0) {
        long held = Math.max(0L, rewardBalances.getOrDefault(e.getKey(), 0L));
        long taken = delta == Long.MIN_VALUE ? held : Math.min(-delta, held);
        if (taken != -delta) {
          LOG.log(
              System.Logger.Level.WARNING,
              "MIR: a delta of "
                  + delta
                  + " meets a reward balance of "
                  + held
                  + "; floored at zero (σ's balance has drifted from the chain's)");
        }
        delta = -taken;
      }
      applied.put(e.getKey(), delta);
      net = Math.addExact(net, delta);
    }
    // The source pot decreases by the net credited (a Shelley MIR is all-positive; Allegra+ deltas
    // may net differently, but the pot always changes by exactly the distributed net).
    Pots after =
        mir.fromReserves()
            ? new Pots(pots.treasury(), Math.subtractExact(pots.reserves(), net), pots.fees())
            : new Pots(Math.subtractExact(pots.treasury(), net), pots.reserves(), pots.fees());
    for (Map.Entry<Credential, Long> e : applied.entrySet()) {
      mergeReward(e.getKey(), e.getValue()); // credit (or debit) the reward account
    }
    setPots(after);
  }

  /**
   * The pre-Conway MIR rule at an epoch boundary over the instantaneous rewards accumulated during
   * the epoch (cardano-ledger {@code a8202cd7f3} {@code Shelley/Rules/Mir.hs:97-158}): only the
   * credentials registered now are paid ({@code Map.intersection accountsMap}); the pots available
   * are the reserves and the treasury moved by the epoch's pot-to-pot transfers ({@code
   * deltaReserves}, {@code deltaTreasury}); when both totals fit, each pot pays its total and every
   * credential is credited both its amounts, else nothing moves at all (not even the transfers).
   * Journaled like every pot and reward mutation.
   *
   * @return whether the transfer was applied
   */
  public boolean applyInstantaneousRewards(
      Map<Credential, Long> fromReserves,
      Map<Credential, Long> fromTreasury,
      long deltaReserves,
      long deltaTreasury) {
    if (pots == null) {
      throw new IllegalStateException("instantaneous rewards need pots");
    }
    Map<Credential, Long> update = new java.util.HashMap<>();
    long totR = 0L;
    for (Map.Entry<Credential, Long> e : fromReserves.entrySet()) {
      if (registeredStake.contains(e.getKey())) {
        totR = Math.addExact(totR, e.getValue());
        update.merge(e.getKey(), e.getValue(), Math::addExact);
      }
    }
    long totT = 0L;
    for (Map.Entry<Credential, Long> e : fromTreasury.entrySet()) {
      if (registeredStake.contains(e.getKey())) {
        totT = Math.addExact(totT, e.getValue());
        update.merge(e.getKey(), e.getValue(), Math::addExact);
      }
    }
    long availableReserves = Math.addExact(pots.reserves(), deltaReserves);
    long availableTreasury = Math.addExact(pots.treasury(), deltaTreasury);
    if (totR > availableReserves || totT > availableTreasury) {
      LOG.log(
          System.Logger.Level.INFO,
          "[ledger] MIR: no transfer (reserves "
              + totR
              + " of "
              + availableReserves
              + ", treasury "
              + totT
              + " of "
              + availableTreasury
              + ")");
      return false;
    }
    setPots(
        new Pots(
            Math.subtractExact(availableTreasury, totT),
            Math.subtractExact(availableReserves, totR),
            pots.fees()));
    for (Map.Entry<Credential, Long> e : update.entrySet()) {
      if (e.getValue() != 0L) {
        mergeReward(e.getKey(), e.getValue());
      }
    }
    return true;
  }

  // ---- recording mutators (record the inverse into the open block's undo log, plan item 4) -----

  private void recordUndo(Runnable inverse) {
    probeUndoSite(current);
    if (current == null && pinSelfCheck && journalK > 0) {
      selfCheckInvalidate();
    }
    if (current != null) {
      current.undos.add(inverse);
    }
  }

  private void putDelegation(Credential c, byte[] pool) {
    byte[] prior = delegations.get(c);
    noteKey(JField.DELEGATIONS, c);
    recordUndo(
        () -> {
          if (prior == null) {
            delegations.remove(c);
          } else {
            delegations.put(c, prior);
          }
        });
    delegations.put(stake.canonicalCredential(c), canonicalDelegation(c, pool));
  }

  private void removeDelegation(Credential c) {
    byte[] prior = delegations.get(c);
    if (prior == null) {
      return;
    }
    noteKey(JField.DELEGATIONS, c);
    recordUndo(() -> delegations.put(c, prior));
    delegations.remove(c);
  }

  private void addRegistered(Credential c) {
    if (registeredStake.contains(c)) {
      return;
    }
    recordAccountPrior(c);
    noteKey(JField.REGISTERED_STAKE, c);
    recordUndo(
        () -> {
          registeredStake.remove(c);
          bumpAccountsVersion();
        });
    registeredStake.add(stake.canonicalCredential(c));
    bumpAccountsVersion(); // registration is the withdrawal-rule membership test
  }

  private void removeRegistered(Credential c) {
    if (!registeredStake.contains(c)) {
      return;
    }
    recordAccountPrior(c);
    noteKey(JField.REGISTERED_STAKE, c);
    recordUndo(
        () -> {
          registeredStake.add(c);
          bumpAccountsVersion();
        });
    registeredStake.remove(c);
    bumpAccountsVersion(); // a de-registered account makes any held withdrawal on it "missing"
  }

  /**
   * LED13-2: normalize a registration's chain position into the {@code Ptr} its pointer addresses
   * name ({@code mkPtrNormalized}, {@code Credential.hs:279-285}): a field outside its width (slot
   * beyond 32 bits, either index beyond 16) reads as the zero pointer.
   */
  private static Addresses.StakePointer mkPtrNormalized(long slot, int txIx, int certIx) {
    if (Long.compareUnsigned(slot, 0xffff_ffffL) > 0
        || Long.compareUnsigned(Integer.toUnsignedLong(txIx), 0xffffL) > 0
        || Long.compareUnsigned(Integer.toUnsignedLong(certIx), 0xffffL) > 0) {
      return Addresses.StakePointer.ZERO;
    }
    return new Addresses.StakePointer(slot, txIx, certIx);
  }

  /** X38: the {@link #keyDeposit} a tag-0 registration records, empty while it is not known. */
  private OptionalLong keyDepositInForce() {
    return keyDeposit > 0 ? OptionalLong.of(keyDeposit) : OptionalLong.empty();
  }

  /** Record {@code c}'s actual registration deposit (recording the prior value for undo). */
  private void putStakeDeposit(Credential c, long deposit) {
    recordStakeDepositPrior(c);
    Long prior = stakeDeposits.get(c);
    noteKey(JField.STAKE_DEPOSITS, c);
    recordUndo(
        () -> {
          if (prior == null) {
            stakeDeposits.remove(c);
          } else {
            stakeDeposits.put(c, prior);
          }
        });
    stakeDeposits.put(stake.canonicalCredential(c), canonicalStakeDeposit(c, deposit));
  }

  /**
   * Drop {@code c}'s recorded deposit (on de-registration; recording the prior value for undo).
   * Both the folded {@link #stakeDeposits} and the seeded {@link #bootstrapStakeDeposits} entries
   * are cleared — the deposit was refunded, so it is no longer owed regardless of which map held it
   * — and each removal records its inverse so a reorg restores it.
   */
  private void removeStakeDeposit(Credential c) {
    recordStakeDepositPrior(c);
    noteKey(JField.STAKE_DEPOSITS, c);
    noteKey(JField.BOOTSTRAP_STAKE_DEPOSITS, c);
    Long prior = stakeDeposits.remove(c);
    if (prior != null) {
      recordUndo(() -> stakeDeposits.put(c, prior));
    }
    Long priorBootstrap = bootstrapStakeDeposits.remove(c);
    if (priorBootstrap != null) {
      recordUndo(() -> bootstrapStakeDeposits.put(c, priorBootstrap));
    }
  }

  private void recordStakeDepositPrior(Credential c) {
    if (current != null) {
      current.priorStakeDeposits.putIfAbsent(c, stakeDepositOf(c));
    }
  }

  /**
   * Record DRep {@code c}'s verbatim anchor item bytes (journaling the prior value). {@code
   * anchorCbor} empty clears a previously stored anchor (explicit {@code null} on re-registration);
   * the stored arrays are never mutated after storing.
   */
  private void putDRepAnchor(Credential c, Optional<byte[]> anchorCbor) {
    noteKey(JField.DREP_ANCHORS, c);
    byte[] prior = drepAnchors.get(c);
    recordUndo(
        () -> {
          if (prior == null) {
            drepAnchors.remove(c);
          } else {
            drepAnchors.put(c, prior);
          }
        });
    if (anchorCbor.isEmpty()) {
      drepAnchors.remove(c);
    } else {
      drepAnchors.put(c, anchorCbor.get().clone());
    }
  }

  /** Drop DRep {@code c}'s recorded anchor on deregistration (journaling the prior value). */
  private void removeDRepAnchor(Credential c) {
    if (!drepAnchors.containsKey(c)) {
      return;
    }
    noteKey(JField.DREP_ANCHORS, c);
    byte[] prior = drepAnchors.remove(c);
    recordUndo(() -> drepAnchors.put(c, prior));
  }

  /** Record DRep {@code c}'s registration deposit (journaling the prior value). */
  private void putDRepDeposit(Credential c, long deposit) {
    Long prior = drepDeposits.get(c);
    recordDRepPrior(c);
    noteKey(JField.DREP_DEPOSITS, c);
    recordUndo(
        () -> {
          if (prior == null) {
            drepDeposits.remove(c);
          } else {
            drepDeposits.put(c, prior);
          }
        });
    drepDeposits.put(c, canonicalDRepDeposit(c, deposit));
  }

  /** Drop DRep {@code c}'s recorded deposit on deregistration (journaling the prior value). */
  private void removeDRepDeposit(Credential c) {
    if (!drepDeposits.containsKey(c)) {
      return;
    }
    recordDRepPrior(c);
    noteKey(JField.DREP_DEPOSITS, c);
    Long prior = drepDeposits.remove(c);
    recordUndo(() -> drepDeposits.put(c, prior));
  }

  private void recordDRepPrior(Credential c) {
    if (current != null && !current.priorDRepDeposits.containsKey(c)) {
      Long prior = drepDeposits.get(c);
      current.priorDRepDeposits.put(
          c, prior == null ? OptionalLong.empty() : OptionalLong.of(prior));
    }
  }

  private void putPool(String hex, byte[] vrf) {
    byte[] prior = registeredPools.get(hex);
    recordPoolPrior(hex);
    noteKey(JField.REGISTERED_POOLS, hex);
    recordUndo(
        () -> {
          if (prior == null) {
            registeredPools.remove(hex);
          } else {
            registeredPools.put(hex, prior);
          }
          registeredPoolsVersion++;
        });
    registeredPools.put(hex, vrf);
    registeredPoolsVersion++;
  }

  private void putPoolParams(String hex, PoolParameters params) {
    PoolParameters prior = poolParams.get(hex);
    PoolParameters priorCurrent = currentPoolParams.get(hex);
    noteKey(JField.POOL_PARAMS, hex);
    noteKey(JField.CURRENT_POOL_PARAMS, hex);
    recordUndo(
        () -> {
          if (prior == null) {
            poolParams.remove(hex);
          } else {
            poolParams.put(hex, prior);
          }
          if (priorCurrent == null) {
            currentPoolParams.remove(hex);
          } else {
            currentPoolParams.put(hex, priorCurrent);
          }
        });
    poolParams.put(hex, params);
    rememberPoolDeposit(hex);
    // A new registration, or POOLREAP's activation of a re-registration, is the pool's CURRENT
    // state (psStakePools: owners/pledge/cost/margin/rewardAccount/relays/metadata) — the
    // byte-exact source the N2C GetStakePoolParams query must serve (Query.hs queryPoolParameters
    // reads psStakePools), so keep currentPoolParams in lock-step.
    currentPoolParams.put(hex, params);
    // #38: a pool-registration certificate is the *authoritative* declaration of the pool's relays,
    // so a followed (re-)registration must overwrite whatever the bootstrap snapshot seeded — even
    // to
    // the empty list when the pool re-registers with no dialable relay. The earlier `if
    // (!isEmpty())`
    // guard meant a relay *change/removal* on a followed cert was silently ignored, leaving stale
    // discovery data. Best-effort discovery data: intentionally NOT rolled back on a reorg (a rare
    // orphaned re-registration leaves at worst a stale peer address, never a validity error).
    poolRelays.put(hex, params.relays());
  }

  /**
   * Stage a re-registration: {@code psFutureStakePoolParams[hex] = future}, replacing any pending
   * row (a chain re-registration or a snapshot seed). Journaled, so a rollback restores the prior
   * row or its absence.
   */
  private void putFutureStakePool(String hex, FutureStakePool future) {
    FutureStakePool prior = futureStakePools.get(hex);
    noteKey(JField.FUTURE_STAKE_POOLS, hex);
    recordUndo(
        () -> {
          if (prior == null) {
            futureStakePools.remove(hex);
          } else {
            futureStakePools.put(hex, prior);
          }
        });
    futureStakePools.put(hex, future);
  }

  /**
   * Record {@link #poolDeposit} for a pool that has no stored deposit yet. A snapshot seed and a
   * re-registration both leave an existing entry alone (upstream keeps {@code spsDeposit} across
   * {@code mkStakePoolState}). Not recorded when the protocol deposit is still unknown or zero.
   */
  private void rememberPoolDeposit(String hex) {
    if (poolDeposits.containsKey(hex) || poolDeposit <= 0) {
      return;
    }
    long amount = poolDeposit;
    noteKey(JField.POOL_DEPOSITS, hex);
    recordUndo(() -> poolDeposits.remove(hex));
    poolDeposits.put(hex, amount);
  }

  /**
   * Record {@code poolIdHex}'s Leios voting key, stamped with the current epoch — upstream's {@code
   * spsBlsKeyL .~ SJust (BlsKeyState blsKey currentEpoch)}. Re-registering renews (overwrite +
   * re-stamp); the prior entry is journalled so a reorg restores it.
   *
   * <p>Note what is <em>not</em> checked here: whether the pool is registered ({@code
   * StakePoolNotRegisteredOnKeyPOOL}) and whether the proof of possession verifies ({@code
   * BlsKeyPossessionProofInvalidPOOL}). Both are transaction-validity rules ({@link
   * LeiosKeyRegistrationRule}), judged by the validator that runs before this fold — not by this
   * fold. The proof is checked at mempool admission, block apply (chain-valid transactions only)
   * and in Gate B, by the verifier node-app installs at boot, because {@code ledger-conway} does
   * not (and must not) depend on {@code crypto-ffi-sodium}; with none installed it is skipped and
   * logged. The pool-registered half runs at admission (when a cert state is wired) and in Gate B.
   * This method is the state effect of a certificate the validator accepted.
   */
  private void putPoolLeiosKey(String poolIdHex, byte[] blsPubKey, byte[] blsPop) {
    LeiosKeyState prior = poolLeiosKeys.get(poolIdHex);
    noteKey(JField.POOL_LEIOS_KEYS, poolIdHex);
    recordUndo(
        () -> {
          if (prior == null) {
            poolLeiosKeys.remove(poolIdHex);
          } else {
            poolLeiosKeys.put(poolIdHex, prior);
          }
        });
    poolLeiosKeys.put(poolIdHex, new LeiosKeyState(blsPubKey, blsPop, currentEpoch()));
  }

  /**
   * A pool's registered Leios voting key and the epoch its registration was recorded in —
   * upstream's {@code BlsKeyState}. The epoch is what activation (two boundaries) and expiry
   * ({@code maxKeyAgeEpochs}) are judged against; {@code -1} means the epoch was unknown when the
   * certificate was folded (a state seeded before the epoch was, which the activation filter then
   * treats as "not yet activatable" rather than guessing).
   */
  public record LeiosKeyState(byte[] blsPubKey, byte[] blsPop, long registeredEpoch) {
    public LeiosKeyState {
      blsPubKey = blsPubKey.clone();
      blsPop = blsPop.clone();
    }

    /** The 96-byte compressed G2 verification key. <b>Returns a copy.</b> */
    @Override
    public byte[] blsPubKey() {
      return blsPubKey.clone();
    }

    /** The 48-byte compressed G1 proof of possession. <b>Returns a copy.</b> */
    @Override
    public byte[] blsPop() {
      return blsPop.clone();
    }
  }

  /** The Leios voting key registered for {@code poolIdHex}, or empty when the pool has none. */
  public Optional<LeiosKeyState> poolLeiosKeyOf(String poolIdHex) {
    return Optional.ofNullable(poolLeiosKeys.get(poolIdHex));
  }

  /** Every registered Leios voting key, keyed by lowercase pool-id hex. An unmodifiable view. */
  public Map<String, LeiosKeyState> poolLeiosKeys() {
    return java.util.Collections.unmodifiableMap(poolLeiosKeys);
  }

  private void stampPoolRegistration(String poolIdHex, long effectiveEpoch) {
    if (effectiveEpoch < 0) {
      return; // epoch unknown (unseeded state): leave the stamp unknown rather than guess
    }
    noteKey(JField.POOL_REGISTRATION_EPOCHS, poolIdHex);
    java.util.TreeSet<Long> epochs =
        poolRegistrationEpochs.computeIfAbsent(poolIdHex, k -> new java.util.TreeSet<>());
    if (epochs.add(effectiveEpoch)) {
      recordUndo(
          () -> {
            java.util.TreeSet<Long> es = poolRegistrationEpochs.get(poolIdHex);
            if (es != null) {
              es.remove(effectiveEpoch);
              if (es.isEmpty()) {
                poolRegistrationEpochs.remove(poolIdHex);
              }
            }
          });
    }
  }

  /**
   * L-CERTFOLLOW C2: the {@code bksRegisteredIn} stamp of the {@code leios_key} that the snapshot
   * seating {@code committeeEpoch}'s committee froze for {@code poolIdHex}. That snapshot is the
   * mark taken at the boundary into {@code committeeEpoch - 1}, which sees every registration that
   * took effect at or before that epoch, so the stamp is the latest one {@code <= committeeEpoch -
   * 1}. Empty means unknown: no registration folded since this state was seeded or restored.
   */
  public Optional<Long> leiosKeyStampFor(String poolIdHex, long committeeEpoch) {
    java.util.TreeSet<Long> epochs = poolRegistrationEpochs.get(poolIdHex);
    return epochs == null
        ? Optional.empty()
        : Optional.ofNullable(epochs.floor(committeeEpoch - 1));
  }

  /**
   * The live W42 {@code BlsKeyState} for {@code poolIdHex}, or empty when this fold is below W42 or
   * the pool has no adopted voting key. This is the registration epoch tag 40 reports. A committee
   * seated from an older snapshot still uses {@link #leiosKeyStampFor}, which can be an earlier
   * epoch of a key that has since rotated.
   */
  public Optional<W42BlsStamp> w42BlsStamp(String poolIdHex) {
    return Optional.ofNullable(w42BlsStamps.get(poolIdHex));
  }

  /**
   * One pool's adopted voting key and the epoch that adoption recorded ({@code bksRegisteredIn}).
   * The bytes are the pool certificate's raw {@code leios_key}.
   */
  public record W42BlsStamp(byte[] rawKey, long registeredIn) {
    public W42BlsStamp {
      rawKey = rawKey == null ? new byte[0] : rawKey.clone();
      if (registeredIn < 0) {
        throw new IllegalArgumentException("bksRegisteredIn must be >= 0, got " + registeredIn);
      }
    }

    @Override
    public byte[] rawKey() {
      return rawKey.clone();
    }
  }

  /**
   * Armed W42, or a test that folded this state as W42. Below that, stamps stay the pre-W42 rule.
   */
  private boolean w42BlsStampRule() {
    return leiosPrototype().atLeast(LeiosPrototype.W42);
  }

  /**
   * {@code registerBlsKey} ({@code 9df9f98c} {@code StakePool.hs}). The same key keeps its live
   * stamp. With no live stamp, a historical floor is copied and an absent floor stays unknown. A
   * different key, or a key where the pool had none, starts a lifetime at {@code epoch}. Dropping
   * the key clears the live pair. {@code epoch} is {@code cEpoch} for a new registration and the
   * epoch POOLREAP is entering for a re-registration.
   */
  private void adoptW42BlsKey(
      String poolIdHex, Optional<byte[]> activeKey, Optional<byte[]> adoptedKey, long epoch) {
    if (epoch < 0) {
      return;
    }
    if (adoptedKey.isEmpty()) {
      clearW42BlsStamp(poolIdHex);
      return;
    }
    byte[] adopted = adoptedKey.get();
    if (activeKey.isPresent() && Arrays.equals(activeKey.get(), adopted)) {
      // W42-7-N1: a missing live stamp copies the historical floor. An absent floor stays unknown
      // (tag 40 refuses). The POOLREAP epoch is not written in its place.
      if (!w42BlsStamps.containsKey(poolIdHex)) {
        leiosKeyStampFor(poolIdHex, epoch + 1)
            .ifPresent(registered -> putW42BlsStamp(poolIdHex, adopted, registered));
      }
      return;
    }
    stampPoolRegistration(poolIdHex, epoch);
    putW42BlsStamp(poolIdHex, adopted, epoch);
  }

  private void putW42BlsStamp(String poolIdHex, byte[] rawKey, long epoch) {
    W42BlsStamp prior = w42BlsStamps.get(poolIdHex);
    if (prior != null && prior.registeredIn() == epoch && Arrays.equals(prior.rawKey(), rawKey)) {
      return;
    }
    noteKey(JField.W42_BLS_STAMPS, poolIdHex);
    recordUndo(
        () -> {
          if (prior == null) {
            w42BlsStamps.remove(poolIdHex);
          } else {
            w42BlsStamps.put(poolIdHex, prior);
          }
        });
    w42BlsStamps.put(poolIdHex, new W42BlsStamp(rawKey, epoch));
  }

  private void clearW42BlsStamp(String poolIdHex) {
    noteKey(JField.W42_BLS_STAMPS, poolIdHex);
    W42BlsStamp prior = w42BlsStamps.remove(poolIdHex);
    if (prior != null) {
      recordUndo(() -> w42BlsStamps.put(poolIdHex, prior));
    }
  }

  /**
   * L-CERTFOLLOW C2: the pool parameters frozen into the {@code set} snapshot, i.e. the
   * registration state at the freeze that seats the CURRENT epoch's Leios committee (upstream's
   * {@code ssStakePoolsSnapShot} of the mark rotated into the set). {@code frozen} is {@code false}
   * when there are no snapshots or the snapshot predates L-PPFREEZE and carries no parameters.
   */
  public FrozenPoolParams setSnapshotPoolParametersOf(String poolIdHex) {
    if (snapshots == null || snapshots.set().poolParams() == null) {
      return new FrozenPoolParams(false, Optional.empty());
    }
    return new FrozenPoolParams(
        true, Optional.ofNullable(snapshots.set().poolParams().get(poolIdHex)));
  }

  /** See {@link #setSnapshotPoolParametersOf}. */
  public record FrozenPoolParams(boolean frozen, Optional<PoolParameters> params) {}

  /**
   * Seed the Leios voting keys from a checkpoint / bootstrap snapshot. Not journalled — seeding
   * happens before any block is applied, so there is nothing to roll back to.
   */
  public void seedPoolLeiosKeys(Map<String, LeiosKeyState> keys) {
    poolLeiosKeys.putAll(keys);
  }

  /**
   * BF-1: stamp each genesis pool's voting key with the epoch the genesis registered it in,
   * upstream's {@code bksRegisteredIn} for an injected pool. cardano-ledger {@code 5c12db1f} (the
   * cardano-node 11.3.0.164 pin) {@code Shelley/Transition.hs:541-543} ({@code injectStakePools})
   * and {@code :567-569} ({@code registerInitialStakePools}) build every genesis pool with {@code
   * mkStakePoolState (nes ^. nesELL)}, so its key is stamped with the genesis epoch and ages out
   * like any other: {@code State/Leios.hs:116-120} seats it keyless from {@code epochNo >=
   * bksRegisteredIn + maxKeyAge}.
   *
   * <p>Left unstamped, {@link #leiosKeyStampFor} answered "unknown", which the committee key
   * lookups read as "not expired", so a genesis key stayed honoured forever (LEIOS-W51 N8: seat 0
   * still keyed in epochs 3 and 4, where the network seats it keyless).
   *
   * <p>Only pools whose parameters carry a voting key are stamped ({@code registerBlsKey <$>
   * mbNewBlsKey}: no key, no {@code BlsKeyState}). Only the historical epoch set is written; the
   * live W42 pair stays empty, and a same-key adoption copies this floor into it ({@link
   * #adoptW42BlsKey}). Not journalled — seeding happens before any block is applied.
   *
   * @param params the genesis pools' parameters, keyed by lowercase pool-id hex
   * @param genesisEpoch the epoch the genesis injects its pools in
   */
  public void seedGenesisLeiosKeyRegistrations(
      Map<String, PoolParameters> params, long genesisEpoch) {
    if (genesisEpoch < 0) {
      throw new IllegalArgumentException("genesis epoch must be >= 0, got " + genesisEpoch);
    }
    params.forEach(
        (hex, p) -> {
          if (p.rawLeiosKey().isPresent()) {
            poolRegistrationEpochs
                .computeIfAbsent(hex, k -> new java.util.TreeSet<>())
                .add(genesisEpoch);
          }
        });
  }

  /**
   * Schedule {@code poolIdHex} to retire at {@code epoch} (recording the prior target for undo).
   */
  private void scheduleRetirement(String poolIdHex, long epoch) {
    Long prior = pendingRetirements.get(poolIdHex);
    noteKey(JField.PENDING_RETIREMENTS, poolIdHex);
    recordUndo(
        () -> {
          if (prior == null) {
            pendingRetirements.remove(poolIdHex);
          } else {
            pendingRetirements.put(poolIdHex, prior);
          }
        });
    pendingRetirements.put(poolIdHex, epoch);
  }

  /**
   * Cancel a pending retirement of {@code poolIdHex} (a re-registration; no-op if none pending).
   */
  private void cancelRetirement(String poolIdHex) {
    noteKey(JField.PENDING_RETIREMENTS, poolIdHex);
    Long prior = pendingRetirements.remove(poolIdHex);
    if (prior != null) {
      recordUndo(() -> pendingRetirements.put(poolIdHex, prior));
    }
  }

  /**
   * Activate {@code psFutureStakePoolParams} before the retired set is read.
   *
   * <p>cardano-ledger {@code a8202cd7f3}, {@code PoolReap.hs} {@code poolReapTransition}: {@code
   * psStakePools} is the merge of the future-params map onto the current pools ({@code dropMissing}
   * / {@code preserveMissing} / {@code zipWithMatched}), then {@code psFutureStakePoolParams} is
   * emptied, and only then is {@code psRetiring} restricted to this epoch. {@code mkStakePoolState}
   * keeps the current deposit and delegators and replaces the VRF, pledge, cost, margin, reward
   * account, owners, relays, and metadata. A future row whose pool is not registered is not
   * inserted.
   *
   * <p>Conway's EPOCH runs SNAP on the pre-activation state and POOLREAP second ({@code
   * Conway/Rules/Epoch.hs} {@code epochTransition}). Calling this at the start of {@link
   * #reapRetiredPools} puts the same step after {@link #freezeLiveSnapshot} on the W35 arm and
   * before it on the W36 arm. The deposit and the delegation map are separate fields here, so
   * replacing {@link #currentPoolParams} leaves both untouched. The undo of the clear is recorded
   * first, so a rollback restores the per-pool parameters and then the map.
   *
   * <p><b>W49 split (cardano-ledger {@code 7e72138b4}, #6310).</b> Dijkstra's POOLREAP activates
   * only the future parameters of the pools that retire at the boundary ({@code
   * retiringFutureParams = restrictKeys future retired}); every other pool's row stays pending
   * until POOLUPDATE, which runs after SNAP ({@link #updatePoolsAfterSnap}). {@code only} names the
   * pools to activate, {@code null} meaning every staged pool.
   *
   * @param only the pools whose staged row activates now, or {@code null} for all of them
   */
  private void activateFutureStakePools(long adoptionEpoch, Set<String> only) {
    if (futureStakePools.isEmpty()) {
      return;
    }
    Map<String, FutureStakePool> prior = Map.copyOf(futureStakePools);
    noteWhole(JField.FUTURE_STAKE_POOLS);
    recordUndo(
        () -> {
          futureStakePools.clear();
          futureStakePools.putAll(prior);
        });
    // `only` null: every staged row activates and the map empties. Otherwise only the named pools
    // activate (W49 POOLREAP: the retiring ones) and every other row stays staged, untouched.
    if (only == null) {
      futureStakePools.clear();
    } else {
      futureStakePools.keySet().removeAll(only);
    }
    for (Map.Entry<String, FutureStakePool> entry : prior.entrySet()) {
      String hex = entry.getKey();
      if (only != null && !only.contains(hex)) {
        continue;
      }
      if (!registeredPools.containsKey(hex) && !currentPoolParams.containsKey(hex)) {
        continue;
      }
      FutureStakePool future = entry.getValue();
      Optional<byte[]> activeKey =
          Optional.ofNullable(currentPoolParams.get(hex)).flatMap(PoolParameters::rawLeiosKey);
      putPool(hex, future.vrfKeyHash());
      putPoolParams(hex, future.params());
      // 9df9f98c PoolReap passes the current BlsKeyState into mkStakePoolState. The comparison is
      // against the key that is still active at this boundary, so a drop and a restore inside the
      // same epoch keep the original stamp.
      if (w42BlsStampRule()) {
        adoptW42BlsKey(hex, activeKey, future.params().rawLeiosKey(), adoptionEpoch);
      }
    }
  }

  /**
   * POOLUPDATE, the rule rc-2026w49 re-tagged onto Dijkstra's EPOCH (cardano-ledger {@code
   * 7e72138b4}, #6310 "POOLUPDATE adopts pool parameters after SNAP"; {@code
   * Dijkstra/Rules/PoolUpdate.hs}, {@code Epoch.hs} {@code epochTransition}): after SNAP and
   * HARDFORK, every stake pool that is still registered adopts its staged parameters, VRF key and
   * voting key, so delegators get a whole epoch to react to the change. The parameters enter the
   * NEXT mark, and the voting key is stamped {@code succ e} ({@code mkStakePoolState (succ e)}),
   * one epoch later than POOLREAP's {@code e}, because the key reaches the mark one boundary later.
   * Same-key adoption keeps the existing stamp, as in POOLREAP.
   *
   * <p>Runs once per Dijkstra boundary under {@link LeiosPrototype#W49}, in {@link #tickEpochW36}
   * after the freeze and rotate; {@code enteredEpoch} is the epoch being entered ({@code e}). Every
   * journalled effect records its inverse, so a rollback across the boundary restores the pending
   * rows and the pool state together.
   */
  private void updatePoolsAfterSnap(long enteredEpoch) {
    activateFutureStakePools(enteredEpoch + 1, null);
  }

  /**
   * Reap pools whose scheduled retirement epoch has been reached: at the boundary into {@code
   * newEpoch}, remove every pool with {@code pendingRetirements == newEpoch} from the
   * registered-pool set, its parameters, and the pending map — so it drops out of the per-epoch
   * {@link PoolDistribution} (which is filtered by {@link #registeredPools}) — refund its deposit,
   * and <b>clear the delegations pointing at it</b> ({@link #clearDelegationsTo}). cardano-ledger's
   * POOLREAP. Each removal records its inverse so a reorg across the boundary restores the pool
   * bit-for-bit. {@link #activateFutureStakePools} runs first, so a pool that both re-registers and
   * retires refunds to the reward account in the future parameters. From {@link LeiosPrototype#W49}
   * it activates the retiring pools' rows only when {@code dijkstraEpochRule}; Conway's EPOCH rule
   * (the W35 arm, also at Conway-era boundaries of a W49 network) activates every staged row.
   *
   * @param dijkstraEpochRule {@code true} from {@link #tickEpochW36}, {@code false} from {@link
   *     #tickEpochW35}
   */
  private void reapRetiredPools(long newEpoch, boolean dijkstraEpochRule) {
    List<String> due = new ArrayList<>();
    for (Map.Entry<String, Long> e : pendingRetirements.entrySet()) {
      // CN160: only the entered epoch is due (PoolReap.hs:172 `v == e`); a stale entry below it
      // (legacy/seeded state) stays pending exactly as the reference keeps it.
      if (e.getValue() == newEpoch) {
        due.add(e.getKey());
      }
    }
    // W49 (#6310): in Dijkstra's EPOCH only the retiring pools adopt their future parameters here,
    // to refund and retire under them. The rest stay pending until POOLUPDATE, after SNAP
    // (updatePoolsAfterSnap), so the mark this boundary freezes still holds their old parameters,
    // VRF key and voting key. Conway's EPOCH has no POOLUPDATE and its POOLREAP activates every
    // staged row, so the restriction needs the Dijkstra rule as well as the generation: a W49
    // network is Conway-era for its first epochs (magic-164: epochs 0-3).
    boolean splitActivation = dijkstraEpochRule && leiosPrototype().atLeast(LeiosPrototype.W49);
    activateFutureStakePools(newEpoch, splitActivation ? Set.copyOf(due) : null);
    // #6379: hand the retired set to the governance fold that runs beside this tick (Dijkstra
    // rule), or clear it (Conway rule: no governance-vote cleanup, so no stale set from an
    // earlier Dijkstra tick may read as this boundary's reap). Journaled like every other
    // boundary effect, so a reorg across the boundary restores the prior set (and with it, the
    // votes the fold dropped).
    java.util.Set<String> priorReaped = lastReapedPools;
    recordUndo(() -> lastReapedPools = priorReaped);
    lastReapedPools = dijkstraEpochRule ? Set.copyOf(due) : Set.of();
    for (String hex : due) {
      recordPoolPrior(hex);
      for (JField f :
          new JField[] {
            JField.POOL_DEPOSITS,
            JField.REGISTERED_POOLS,
            JField.POOL_PARAMS,
            JField.CURRENT_POOL_PARAMS,
            JField.PENDING_RETIREMENTS,
            JField.POOL_LEIOS_KEYS,
            JField.W42_BLS_STAMPS
          }) {
        noteKey(f, hex);
      }
      // POOLREAP deposit refund (cardano-ledger a8202cd7f3, PoolReap.hs poolReapTransition):
      // refund spsDeposit — the amount this pool locked — not the poolDeposit parameter in force
      // today. A pool with no stored deposit still uses that parameter. The credit goes to the
      // reward account when it is registered, otherwise to the treasury. Read the account BEFORE
      // the params are dropped below. WHICH mark the credit reaches depends on the network's
      // generation: under W35 this runs after freezeLiveSnapshot (Conway EPOCH, SNAP before
      // POOLREAP) so it lands in the NEXT mark; under W42 it runs before it (Dijkstra EPOCH,
      // POOLREAP before SNAP) so it lands in the mark frozen at this very boundary.
      long refund = poolDeposits.getOrDefault(hex, poolDeposit);
      if (refund > 0) {
        PoolParameters params =
            currentPoolParams.containsKey(hex) ? currentPoolParams.get(hex) : poolParams.get(hex);
        if (params != null) {
          Credential rewardCred = params.rewardAccount();
          if (registeredStake.contains(rewardCred)) {
            mergeReward(rewardCred, refund); // refunded → the credential's σ reward half
          } else if (pots != null) {
            setPots(new Pots(pots.treasury() + refund, pots.reserves(), pots.fees())); // unclaimed
          }
        }
      }
      Long priorDeposit = poolDeposits.remove(hex);
      byte[] priorVrf = registeredPools.remove(hex);
      if (priorVrf != null) {
        registeredPoolsVersion++;
      }
      PoolParameters priorParams = poolParams.remove(hex);
      PoolParameters priorCurrent = currentPoolParams.remove(hex);
      Long priorEpoch = pendingRetirements.remove(hex);
      // POOLREAP drops the pool's whole state, so its Leios voting key goes with it — a reaped
      // pool must not keep a committee-visible key. (Re-registration is the case that PRESERVES
      // the key; retirement is not. Confirm against the merged PoolReap.hs at the release pin —
      // plan §8-U5.)
      LeiosKeyState priorLeiosKey = poolLeiosKeys.remove(hex);
      W42BlsStamp priorW42Stamp = w42BlsStamps.remove(hex);
      recordUndo(
          () -> {
            if (priorVrf != null) {
              registeredPools.put(hex, priorVrf);
              registeredPoolsVersion++;
            }
            if (priorParams != null) {
              poolParams.put(hex, priorParams);
            }
            if (priorCurrent != null) {
              currentPoolParams.put(hex, priorCurrent);
            }
            if (priorEpoch != null) {
              pendingRetirements.put(hex, priorEpoch);
            }
            if (priorLeiosKey != null) {
              poolLeiosKeys.put(hex, priorLeiosKey);
            }
            if (priorW42Stamp != null) {
              w42BlsStamps.put(hex, priorW42Stamp);
            }
            if (priorDeposit != null) {
              poolDeposits.put(hex, priorDeposit);
            }
          });
    }
    clearDelegationsTo(due);
  }

  /**
   * #156 — POOLREAP's second half: every credential delegating to a pool reaped this boundary loses
   * its stake-pool delegation, exactly as cardano-ledger's {@code poolReapTransition} ends with
   * {@code certDStateL . accountsL %~ removeStakePoolDelegations (delegsToClear cs retired)}
   * ({@code Shelley/Rules/PoolReap.hs}), where {@code delegsToClear} is the union of the retiring
   * pools' delegator sets.
   *
   * <p><b>Why this is consensus-critical.</b> {@code ActiveStake} holds only credentials that are
   * registered <em>and delegated</em> with non-zero stake, and {@code ssTotalActiveStake} is its
   * sum ({@code State/Stake.hs}) — the denominator of every pool's {@code spssStakeRatio =
   * poolStake / ssTotalActiveStake}, i.e. of the σ the Praos threshold {@code 1 − (1 − f)^σ} uses.
   * Leaving an orphaned delegation in the live map made every later {@link #freezeLiveSnapshot}
   * carry stake upstream had already deactivated, so {@link StakeSnapshots#distributionOf} summed
   * it into {@code totalActiveStake} and <b>every</b> surviving pool's σ came out too small. The
   * error is monotone (each reap adds to it, nothing removes it) and only becomes load-bearing when
   * the inflated self-frozen {@code mark} rotates into the {@code set} at an epoch boundary — the
   * #156 leadership false-reject that wedges the multi-peer follow.
   *
   * <p>Only the delegation is dropped: the credential stays a registered staker and keeps its
   * reward balance and deposit ({@code Account.hs removeStakePoolDelegations} sets {@code
   * stakePoolDelegation := Nothing} and nothing else; POOLREAP even asserts that it "may not create
   * or remove account addresses"). Called from {@link #reapRetiredPools} — i.e. after {@link
   * #freezeLiveSnapshot} under {@link LeiosPrototype#NONE} (Conway's SNAP-before-POOLREAP order),
   * so the mark frozen at that boundary still counts the delegator and only the <em>next</em> one
   * drops it; under {@link LeiosPrototype#W42} POOLREAP precedes SNAP ({@code
   * Dijkstra/Rules/Epoch.hs:169,234}) and the delegator is already gone from the mark frozen at the
   * same boundary. Each removal is journaled via {@link #removeDelegation}, so a reorg across the
   * boundary restores it.
   *
   * <p>Cost: one pass over the live delegation map, and only when a pool actually retired at this
   * boundary (the common case is an early return). The boundary already walks the same map once to
   * freeze it.
   */
  private void clearDelegationsTo(List<String> reapedPoolIdsHex) {
    if (reapedPoolIdsHex.isEmpty() || delegations.isEmpty()) {
      return;
    }
    List<byte[]> reaped = new ArrayList<>(reapedPoolIdsHex.size());
    for (String hex : reapedPoolIdsHex) {
      reaped.add(HEX.parseHex(hex));
    }
    List<Credential> orphaned = new ArrayList<>();
    if (reaped.size() == 1) {
      byte[] singleRetired = reaped.get(0);
      for (Map.Entry<Credential, byte[]> e : delegations.entrySet()) {
        if (Arrays.equals(e.getValue(), singleRetired)) {
          orphaned.add(e.getKey());
        }
      }
    } else {
      Set<RetiredPoolKey> retiredPoolSet = HashSet.newHashSet(reaped.size());
      for (byte[] poolId : reaped) {
        retiredPoolSet.add(new RetiredPoolKey(poolId));
      }
      // One reusable probe instead of a wrapper per delegation entry: the probe is never a set
      // member, so re-pointing it between lookups cannot disturb the set.
      RetiredPoolKey probe = new RetiredPoolKey(null);
      for (Map.Entry<Credential, byte[]> e : delegations.entrySet()) {
        probe.bytes = e.getValue();
        if (retiredPoolSet.contains(probe)) {
          orphaned.add(e.getKey());
        }
      }
    }
    for (Credential c : orphaned) {
      removeDelegation(c); // journaled: a reorg across this boundary re-delegates
    }
  }

  /**
   * A content-addressed {@code byte[]} key: {@link #clearDelegationsTo} wraps (never clones) the
   * live delegation value on lookup, so probing the retired-pool set allocates only this shell. The
   * set owns parsed copies that are never mutated after insertion.
   */
  private static final class RetiredPoolKey {
    // Re-pointable so the multi-pool scan reuses one probe shell instead of allocating one per
    // delegation entry. A probe is only ever passed to Set.contains (never stored in the set),
    // so re-pointing it between lookups is safe.
    private byte[] bytes;

    private RetiredPoolKey(byte[] bytes) {
      this.bytes = bytes;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof RetiredPoolKey k && Arrays.equals(bytes, k.bytes);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(bytes);
    }
  }

  private void recordedProduce(Transaction.Input ref, byte[] address, long coin) {
    Credential cred = Addresses.stakeCredentialOf(address);
    if (cred == null) {
      // LED13-2: a pointer address stakes through its certificate pointer, not an inline
      // credential — journal the pointer aggregate + index exactly like the inline path.
      Addresses.StakePointer ptr = Addresses.stakePointerOf(address);
      if (ptr == null) {
        return; // no staking credential: produce is a no-op, nothing to record
      }
      long priorPtrStake = stake.pointerStakeOf(ptr);
      IncrementalStake.PointerStakeRef priorPtrEntry = stake.peekPointer(ref);
      noteKey(JField.STAKE_BY_POINTER, ptr);
      recordUndo(
          () -> {
            stake.setByPointer(ptr, priorPtrStake);
            stake.setPointerIndex(ref, priorPtrEntry);
          });
      stake.producePointer(ref, ptr, coin);
      return;
    }
    long priorStake = stake.stakeOf(cred);
    IncrementalStake.StakeRef priorEntry = stake.peek(ref);
    noteKey(JField.STAKE_BY_CREDENTIAL, cred);
    recordUndo(
        () -> {
          stake.setByCredential(cred, priorStake);
          stake.setIndex(ref, priorEntry);
        });
    stake.produceCredential(ref, cred, coin);
  }

  private void recordedConsume(Transaction.Input ref) {
    IncrementalStake.StakeRef entry = stake.peek(ref);
    if (entry == null) {
      // LED13-2: not an inline-credential output — maybe a tracked pointer-address one.
      IncrementalStake.PointerStakeRef ptrEntry = stake.peekPointer(ref);
      if (ptrEntry == null) {
        return; // not a tracked stake-bearing output: consume is a no-op, nothing to record
      }
      long priorPtrStake = stake.pointerStakeOf(ptrEntry.pointer());
      noteKey(JField.STAKE_BY_POINTER, ptrEntry.pointer());
      recordUndo(
          () -> {
            stake.setByPointer(ptrEntry.pointer(), priorPtrStake);
            stake.setPointerIndex(ref, ptrEntry);
          });
      stake.consume(ref);
      return;
    }
    long priorStake = stake.stakeOf(entry.credential());
    noteKey(JField.STAKE_BY_CREDENTIAL, entry.credential());
    recordUndo(
        () -> {
          stake.setByCredential(entry.credential(), priorStake);
          stake.setIndex(ref, entry);
        });
    stake.consume(ref);
  }

  private void setPots(Pots next) {
    Pots prior = pots;
    noteScalar(Scalar.POTS);
    recordUndo(() -> pots = prior);
    pots = next;
  }

  private void mergeReward(Credential c, long delta) {
    Long prior = rewardBalances.get(c);
    recordAccountPrior(c);
    noteKey(JField.REWARD_BALANCES, c);
    recordUndo(
        () -> {
          if (prior == null) {
            rewardBalances.remove(c);
          } else {
            rewardBalances.put(c, prior);
          }
          bumpAccountsVersion(); // the REVERSE transition changes the visible state too
        });
    // the stored key is the one canonical instance (a present key keeps the instance it has)
    Credential key = stake.canonicalCredential(c);
    if (canonical == null) {
      // L1: the hot path (no canonical tracker) keeps the cached non-capturing Long::sum —
      // identical to canonicalRewardTotal with no other side, which just returns the total.
      rewardBalances.merge(key, delta, Long::sum);
    } else {
      rewardBalances.merge(key, delta, (oldTotal, d) -> canonicalRewardTotal(c, oldTotal + d));
    }
    bumpAccountsVersion();
    if (rewardCreditTap != null && !rewardCreditTapPaused && delta != 0L) {
      rewardCreditTap.merge(c, delta, Long::sum);
    }
  }

  /**
   * D12: when non-null, every reward credit EXCEPT the epoch reward update's (see {@link
   * #applyRewardUpdate}) is added here as it is paid. Not journaled and not part of the state: the
   * tracker sets it around one real epoch transition to learn the few credits the update does not
   * carry (reaped-pool refunds, returned proposal deposits, enacted treasury withdrawals), then
   * clears it. The update's own credits, up to one per stake account, are deliberately not copied.
   */
  private Map<Credential, Long> rewardCreditTap;

  private boolean rewardCreditTapPaused;

  /** Install ({@code null}: clear) the tap of {@link #rewardCreditTap}. */
  public void tapRewardCredits(Map<Credential, Long> tap) {
    this.rewardCreditTap = tap;
  }

  /** Capture the pre-block account value once, alongside the existing executable inverse. */
  private void recordAccountPrior(Credential credential) {
    if (current != null) {
      current.priorAccounts.computeIfAbsent(
          credential,
          ignored ->
              new AccountPrior(
                  registeredStake.contains(credential),
                  rewardBalances.getOrDefault(credential, 0L)));
    }
  }

  private void recordPoolPrior(String poolIdHex) {
    if (current != null) {
      current.priorRegisteredPools.computeIfAbsent(
          poolIdHex, ignored -> registeredPools.containsKey(poolIdHex));
    }
  }

  /**
   * Advance {@link #accountsVersion()} — a <b>transition counter</b> over the reward/registration
   * state. Every mutation must call this on the forward transition <em>and</em> from its undo
   * lambda, so that the counter also advances when a reorg (or an aborted block frame) rewinds the
   * state.
   *
   * <p>Bumping on the reverse transition matters because the counter's job is <b>provenance</b>: it
   * names the ledger instant a snapshot was taken at, so two verdicts can be told apart. A rollback
   * genuinely produces a new instant — the balances afterwards are not the balances before the
   * block — and leaving the version untouched would let a post-rollback snapshot claim the identity
   * of a pre-rollback one, in diagnostics and in any future consumer.
   *
   * <p>It is <b>not</b> a revalidation gate, and must never become one: the held set is account
   * state too, so a held transaction can be dropped with this counter untouched, invalidating a
   * dependent held transaction. Withdrawal-bearing transactions are re-checked unconditionally
   * (#204).
   *
   * <p>Never make this decrement: matching a value it previously held would make two genuinely
   * different states indistinguishable.
   */
  private void bumpAccountsVersion() {
    accountsVersion++;
  }

  /**
   * Fold one <em>valid</em> transaction's input/output flow into the incremental stake: each spent
   * input leaves the UTxO (subtracting its staking credential's stake), each output enters it
   * (adding to the staking credential in its address). The produced output's ref is {@code (txId,
   * index)} where {@code txId} is the transaction-body hash ({@link Transaction#txId()}). A
   * transaction never spends its own outputs, so the within-transaction order of consume vs produce
   * is immaterial; across a block, transactions must be applied in block order so a later
   * transaction can spend an earlier one's output.
   */
  public void applyTransaction(Transaction tx) {
    for (Transaction.Input in : tx.inputs()) {
      recordedConsume(in);
    }
    List<Transaction.Output> outs = tx.outputs();
    for (int i = 0; i < outs.size(); i++) {
      Transaction.Output o = outs.get(i);
      recordedProduce(new Transaction.Input(tx.txId(), i), o.addressReadOnly(), o.value().coin());
    }
    // #160: a withdrawal debits a reward account, so the named credential's reward half of σ drops
    // (the withdrawn coin re-enters the UTxO via the tx's outputs above, where it is already
    // counted). Without this the reward balance went stale and σ over-counted withdrawn delegators.
    // Recorded for reorg undo via mergeReward, which journals the PRIOR value — so whatever delta
    // is applied below, the undo restores exactly what was there.
    //
    // HOW MUCH is debited is the generation's choice:
    //
    //   Conway / prototype-2026w35 — upstream drainAccounts ZEROES the account (cardano-ledger
    //     1587f21a7d1306dc590c2749a5c66232ef66aad0, libs/cardano-ledger-core/src/Cardano/Ledger/
    //     State/Account.hs:273-281, still what Conway Rules/Ledger.hs:403 applies), because the
    //     rule that just ran required the withdrawal to drain the account exactly.
    //   prototype-2026w36 — Dijkstra's new ENTITIES rule applies applyWithdrawals instead
    //     (Rules/Entities.hs:294 -> Account.hs:284-292), SUBTRACTING the declared amount, because
    //     a non-legacy transaction may withdraw any amount up to the balance.
    //
    // No per-transaction legacy/non-legacy distinction is needed HERE, and there is no witness set
    // at fold time to compute one from: every chain-valid legacy transaction has
    // declared == balance, so subtract-declared is identical to zero-out for it. That is also why a
    // Leios-armed process folding CONWAY-era history (a from-genesis catch-up) cannot corrupt it —
    // the two arithmetics agree on every transaction Conway ever accepted. The legacy distinction
    // is a validation-side concern only.
    //
    // The clamp is NOT redundant. Upstream's subtractCompactCoin (Coin.hs:211-218) is an unguarded
    // Word64 subtraction that wraps, and is safe only because upstream validated the same accounts
    // first. This fold also folds certified Leios closures whose LOCAL verdict bean disputes (the
    // certificate outranks a local verdict — it is reported, never acted on), so it genuinely can
    // meet declared > held. Wrapping there would turn a 1-lovelace overdraw into a ~1.8e19 reward
    // balance, hence a wrong σ, hence a wrong leader schedule and a wrong stake-selected Leios
    // committee. Clamp and count it as the state-divergence signal it is.
    boolean subtractDeclared = leiosPrototype().atLeast(LeiosPrototype.W42);
    boolean overdrawLogged = false;
    for (Transaction.Withdrawal w : tx.withdrawalEntries()) {
      Credential c = Addresses.rewardAccountCredential(w.rewardAccount());
      if (c == null) {
        continue;
      }
      long prior = rewardBalances.getOrDefault(c, 0L);
      if (!subtractDeclared) {
        if (w.coin() != prior) {
          withdrawalMismatches++;
          withdrawalMismatchDelta = Math.addExact(withdrawalMismatchDelta, w.coin() - prior);
          if (withdrawalMismatches <= 20) {
            LOG.log(
                System.Logger.Level.WARNING,
                "[ledger] withdrawal mismatch #"
                    + withdrawalMismatches
                    + ": tx "
                    + java.util.HexFormat.of().formatHex(tx.txId())
                    + " withdraws "
                    + w.coin()
                    + " from "
                    + c
                    + " which holds "
                    + prior
                    + " (the chain requires equality: this fold's balance differs from the"
                    + " chain's)");
          }
        }
        if (prior != 0L) {
          mergeReward(c, -prior); // empty the account (post-withdrawal balance is 0)
        }
        continue;
      }
      long declared = w.coin();
      long applied = Long.compareUnsigned(declared, prior) > 0 ? prior : declared;
      if (applied != 0L) {
        mergeReward(c, -applied);
      }
      if (Long.compareUnsigned(declared, prior) > 0) {
        withdrawalOverdrawals++;
        if (!overdrawLogged) {
          overdrawLogged = true;
          LOG.log(
              System.Logger.Level.WARNING,
              "[ledger] ⚠ withdrawal of "
                  + declared
                  + " exceeds the locally-held reward balance "
                  + prior
                  + " in tx "
                  + java.util.HexFormat.of().formatHex(tx.txId())
                  + " — clamped to 0 (bean's reward state for this credential has drifted below"
                  + " the chain's; this is a divergence signal, not a rule verdict)");
        }
      }
    }
    // #158: each gov action this tx tables locks a deposit that is RETURNED to its return account
    // when the action is removed at a later epoch boundary. Track it (id = (txId, index)) so the
    // boundary can credit the return account's reward balance — the σ reward half. The action
    // expires after currentEpoch + govActionLifetime; skip when the lifetime is unseeded (the
    // seeded proposals carry their own expiry, so this only governs live-tabled ones).
    if (govActionLifetime >= 0 && currentEpoch() >= 0) {
      List<Governance.ProposalProcedure> proposals = tx.governanceProposals();
      for (int i = 0; i < proposals.size(); i++) {
        Governance.ProposalProcedure p = proposals.get(i);
        Credential returnCred = Addresses.rewardAccountCredential(p.rewardAccount());
        if (returnCred != null) {
          registerProposalDeposit(
              new Governance.GovActionId(tx.txId(), i),
              p.deposit(),
              returnCred,
              currentEpoch() + govActionLifetime);
        }
      }
    }
    applyDirectDeposits(tx);
  }

  /**
   * E17: pay a valid transaction's Dijkstra {@code direct_deposits} (body key 25) into the reward
   * balances — the reward half of σ. Present only where the transaction's generation applies them
   * ({@link Transaction#directDeposits()}, {@code prototype-2026w36} on).
   *
   * <p>Upstream credits AFTER the level's certificates, and only an account registered then:
   * ENTITIES runs {@code applyDirectDeposits} on the accounts after CERTS (cardano-ledger {@code
   * d93c6546}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Entities.hs:306-310};
   * SUBENTITIES after SUBCERTS, {@code Rules/SubEntities.hs:275-277}), and {@code
   * updateAccountBalances} adjusts a registered account only ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/State/Account.hs:297-327}). A fold site applies the
   * stake certificates after this method, so the registration the certificates leave is computed
   * here from the transaction's own certificates, in order. A registration or de-registration
   * leaves the balance map as it is, so the credit lands on the same entry either way.
   */
  private void applyDirectDeposits(Transaction tx) {
    List<Transaction.DirectDeposit> deposits = tx.directDeposits();
    List<Cert> certs = tx.certificates().certs();
    if (deposits.size() > 1 && !certs.isEmpty()) {
      // Several deposits over a non-empty certificate set: fold the certificates once into the
      // registered bit each one leaves, instead of re-scanning them per deposit. A registration
      // or de-registration leaves the balance map as is, so only the last certificate naming a
      // credential decides — exactly what the per-deposit scan below computes (|=/&= collapse to
      // last-wins).
      Map<Credential, Boolean> certOverrides = new HashMap<>(certs.size());
      for (Cert cert : certs) {
        switch (cert) {
          case Cert.RegStaking reg -> certOverrides.put(reg.stake(), Boolean.TRUE);
          case Cert.RegDeleg reg -> certOverrides.put(reg.stake(), Boolean.TRUE);
          case Cert.UnRegStaking unreg -> certOverrides.put(unreg.stake(), Boolean.FALSE);
          default -> {
            // No other certificate registers or de-registers a stake credential.
          }
        }
      }
      for (Transaction.DirectDeposit deposit : deposits) {
        Credential c = Addresses.rewardAccountCredential(deposit.rewardAccount());
        if (c == null || deposit.coin() == 0L) {
          continue;
        }
        Boolean ov = certOverrides.get(c);
        if (ov != null ? ov : registeredStake.contains(c)) {
          mergeReward(c, deposit.coin());
        }
      }
      return;
    }
    for (Transaction.DirectDeposit deposit : deposits) {
      Credential c = Addresses.rewardAccountCredential(deposit.rewardAccount());
      if (c != null && deposit.coin() != 0L && registeredAfterCertificates(tx, c)) {
        mergeReward(c, deposit.coin());
      }
    }
  }

  /** Whether {@code c} is a registered account once {@code tx}'s certificates have applied. */
  private boolean registeredAfterCertificates(Transaction tx, Credential c) {
    boolean registered = registeredStake.contains(c);
    for (Cert cert : tx.certificates().certs()) {
      switch (cert) {
        case Cert.RegStaking reg -> registered |= c.equals(reg.stake());
        case Cert.RegDeleg reg -> registered |= c.equals(reg.stake());
        case Cert.UnRegStaking unreg -> registered &= !c.equals(unreg.stake());
        default -> {
          // No other certificate registers or de-registers a stake credential.
        }
      }
    }
    return registered;
  }

  /**
   * Accrue a <em>valid</em> transaction's {@code treasury_donation} (tx body key 22) into the
   * pending donation pot, which the next boundary moves into the treasury (see {@link
   * #pendingTreasuryDonation}) — cardano-ledger's {@code updateTreasuryDonation}, {@code IsValid
   * True} arm. Recording the inverse so a reorg that drops the transaction unwinds it.
   *
   * <p>A caller-wired pot movement, exactly like {@link #accrueFees}: a follow fold pairs it with
   * {@code applyTransaction} on the valid branch (never on the phase-2-invalid one), and a caller
   * that maintains its own donation accumulator — {@code api/LedgerAccountingProvider}, whose
   * checkpoint carries the pending total — must NOT call this, or the donation lands twice.
   */
  public void accrueTreasuryDonation(Transaction tx) {
    long donation = tx.donation();
    if (donation == 0) {
      return;
    }
    long prior = pendingTreasuryDonation;
    noteScalar(Scalar.PENDING_TREASURY_DONATION);
    recordUndo(() -> pendingTreasuryDonation = prior);
    pendingTreasuryDonation = Math.addExact(prior, donation);
  }

  /**
   * Seed the pending donation pot from a ledger snapshot's {@code utxosDonation} ({@link
   * SnapshotGovStateLoader#loadUtxosDonation}): the donations of the transactions between the last
   * epoch boundary and the snapshot point, which are not in the blocks this state will fold. The
   * next boundary moves them into the treasury with the ones folded after ({@code
   * transferPendingTreasuryDonation}; cardano-ledger {@code a8202cd7f3} {@code
   * Conway/Rules/Epoch.hs:354}, {@code :359}). Unseeded, the treasury stays short by that amount
   * for good.
   *
   * <p>A seed, not a fold: not journaled, and only for a state built from a snapshot. A state
   * restored from a checkpoint already holds its pending total ({@link Snapshot}).
   */
  public void seedPendingTreasuryDonation(long donation) {
    if (donation < 0) {
      throw new IllegalArgumentException("utxosDonation " + donation);
    }
    this.pendingTreasuryDonation = donation;
  }

  /**
   * The {@code treasury_donation} accrued since the last epoch boundary and not yet moved into the
   * treasury — the pot {@link #accrueTreasuryDonation} feeds and {@code
   * transferPendingTreasuryDonation} drains. Read-only; exposed so a fold test can observe a
   * donation without driving a whole epoch boundary, and so a diagnostic can report the amount in
   * flight.
   */
  public long pendingTreasuryDonation() {
    return pendingTreasuryDonation;
  }

  /**
   * EPOCH rule: move the donations accrued since the last boundary into the treasury and clear the
   * pending total (cardano-ledger {@code Conway/Rules/Epoch.hs}: {@code casTreasuryL <>~
   * utxosDonationL} then {@code utxosDonationL .~ zero}). Runs after SNAP, like the expired-deposit
   * return, so it lands in the epoch the boundary opens. A no-op while the pots are unseeded — the
   * donation stays <em>pending</em> rather than being dropped, so a later {@link #seedPots} does
   * not silently lose it.
   */
  private void transferPendingTreasuryDonation() {
    if (pendingTreasuryDonation == 0 || pots == null) {
      return;
    }
    setPots(
        new Pots(
            Math.addExact(pots.treasury(), pendingTreasuryDonation), pots.reserves(), pots.fees()));
    long prior = pendingTreasuryDonation;
    noteScalar(Scalar.PENDING_TREASURY_DONATION);
    recordUndo(() -> pendingTreasuryDonation = prior);
    pendingTreasuryDonation = 0;
  }

  /**
   * Accrue a phase-2-<b>invalid</b> transaction's forfeited collateral into the fees pot — the pot
   * half {@link #applyInvalidTransactionCollateral} (UTxO/σ only) does not touch.
   *
   * <p>cardano-ledger's UTXOS rule adds {@code collAdaBalance = Σ collateral input coin − the
   * collateral return} to {@code utxosFees} on the {@code IsValid False} arm ({@code
   * Babbage/Rules/Utxo.hs}: {@code utxosFees utxoState <> Coin collateralFees}), and the next
   * boundary folds the fees pot into the reward pot. Dropping it under-funds that pot by the
   * collateral of every phase-2-failed transaction, so <b>every pool is under-paid</b> (A-MED-17b);
   * {@code api/LedgerAccountingProvider} gets it right with a UTxO-resolved amount.
   *
   * <p><b>Source: the declared {@code total_collateral}</b> (tx body key 17). Upstream's {@code
   * validateTotalCollateral} part 6 requires {@code total_collateral == collAdaBalance} whenever
   * the field is present, so for a followed block it <em>is</em> the forfeited amount. A body that
   * omits key 17 cannot be resolved from this state (the incremental stake indexes coins only for
   * stake-bearing outputs, and collateral is frequently enterprise), so it accrues nothing rather
   * than a guessed amount — an under-accrual, never an over-accrual. Callers holding a real UTxO
   * view (the accounting provider) should keep computing the balance themselves and call {@link
   * #accrueFees} directly.
   *
   * <p><b>Not used by the σ fold</b> (WS44). That under-accrual left the preprod fee pot short by
   * 418802660 lovelace over epochs 312–313 (74 invalid transactions without key 17), so {@code
   * LedgerStateTracker} accrues the balance the UTxO sink resolved and recorded instead ({@code
   * CollateralFeeRecorder}). Only the offline {@code MultiEraStakingReplay}, which has no UTxO,
   * still calls this.
   */
  public void accrueCollateralFees(Transaction tx) {
    Transaction.Collateral col = tx.collateral();
    if (col == null) {
      return;
    }
    accrueFees(col.total());
  }

  /**
   * Fold a phase-2-<b>invalid</b> transaction's collateral into the incremental stake — the half
   * {@link #applyTransaction} (valid-only) skips. A failed-script tx still mutates the UTxO: its
   * collateral inputs are consumed and (Babbage rule) a collateral-return output is produced at
   * index = the number of regular outputs. The off-heap UTxO sink does exactly this ({@code
   * SnapshotUtxoLsm.apply}); the incremental stake (σ's UTxO half) MUST mirror it or σ drifts from
   * the UTxO — collateral inputs are usually enterprise (no stake, a no-op {@link
   * #recordedConsume}) while the return lands at a stake-bearing base address, so omitting it
   * <em>under</em>-counts σ and false-rejects marginal leadership blocks (#159/#158). Recorded for
   * reorg undo via {@link #recordedConsume}/{@link #recordedProduce}, so a rollback restores it.
   */
  public void applyInvalidTransactionCollateral(Transaction tx) {
    Transaction.Collateral col = tx.collateral();
    if (col == null || col.isEmpty()) {
      return;
    }
    for (Transaction.Input in : col.inputs()) {
      recordedConsume(in);
    }
    Transaction.Output ret = col.returnOutput();
    if (ret != null) {
      // The collateral-return output's ref is (txId, #regular-outputs) — the index the UTxO sink
      // assigns it — so a later spend of the return resolves the same index entry.
      recordedProduce(
          new Transaction.Input(tx.txId(), tx.outputs().size()), ret.address(), ret.value().coin());
    }
  }

  /**
   * Seed one snapshot UTxO output into the incremental stake (the bootstrap-resume path): replay
   * every entry of the loaded snapshot UTxO through this so a later {@link #applyTransaction} that
   * spends a pre-snapshot output can subtract its stake. A no-op for outputs without a staking
   * credential.
   */
  public void seedUtxo(Transaction.Input outRef, byte[] address, long coin) {
    stake.produce(outRef, address, coin);
  }

  /**
   * CKD (owner decision 2026-11-23): seed the incremental stake as a copy of {@code other}'s that
   * shares its entries, instead of re-deriving it from the UTxO. Equal to that re-derivation when
   * {@code other} was seeded from the same UTxO at the same point and has folded nothing since: the
   * settled checkpointer's tracker at boot. On mainnet this saves a second copy of 9.5 M output
   * references, credentials and contributions (rel-mithril heap-b2: 10.5 GB live with the
   * checkpoint against 5.0 GB without).
   *
   * <p>Returns {@code false}, overwriting nothing, when this state already holds a payload that
   * differs from {@code other}'s (same class of hazard as {@link #credentialSeedEquals}: a future
   * seed-path change must fail closed into the caller's UTxO-rescan fallback, never replace this
   * state's payload with {@code other}'s). An empty target loses nothing and takes the share.
   */
  public boolean shareIncrementalStakeFrom(LedgerState other) {
    if (!stake.isEmpty() && !stake.contentEquals(other.stake)) {
      return false;
    }
    stake.shareFrom(other.stake);
    return true;
  }

  /**
   * CKD: let other trackers read this one's per-output stake index while it folds. Also swaps the
   * four credential-keyed maps the settled checkpointer's fold thread probes on the live state
   * ({@link #canonicalLong}, {@link #canonicalDelegation}) for concurrent ones, so a live rotation
   * under a settled {@code get} cannot tear a bin and recurse without bound ({@code
   * HashMap.TreeNode.find} → {@code StackOverflowError}, which escapes the {@code RuntimeException}
   * guard and halts the node). Only the map implementations change; every key and value is kept.
   * Safe: no write path stores a null key or value (keys are {@link Credential} records, values are
   * boxed {@code long}s or 28-byte pool ids, so {@code ConcurrentHashMap}'s null rejection is
   * unreachable), and neither checkpoint serialization (the codec sorts by {@code CRED_ORDER}) nor
   * reward computation (per-credential sums and lookups) depends on iteration order.
   */
  public void makeIncrementalStakeIndexConcurrent() {
    stake.makeIndexConcurrent();
    if (!(delegations instanceof java.util.concurrent.ConcurrentHashMap)) {
      delegations = new java.util.concurrent.ConcurrentHashMap<>(delegations);
    }
    if (!(stakeDeposits instanceof java.util.concurrent.ConcurrentHashMap)) {
      stakeDeposits = new java.util.concurrent.ConcurrentHashMap<>(stakeDeposits);
    }
    if (!(drepDeposits instanceof java.util.concurrent.ConcurrentHashMap)) {
      drepDeposits = new java.util.concurrent.ConcurrentHashMap<>(drepDeposits);
    }
    if (!(rewardBalances instanceof java.util.concurrent.ConcurrentHashMap)) {
      rewardBalances = new java.util.concurrent.ConcurrentHashMap<>(rewardBalances);
    }
  }

  /**
   * CKD: reuse {@code other}'s per-output stake entries when this state produces the same output,
   * so the sharing {@link #shareIncrementalStakeFrom} sets up survives the outputs created after
   * boot. {@code other}'s index must be concurrent ({@link #makeIncrementalStakeIndexConcurrent}).
   */
  public void internIncrementalStakeAgainst(LedgerState other) {
    stake.internAgainst(other.stake);
  }

  /**
   * CKD-cred (owner decision 2026-11-24): seed the credential-keyed accounting maps — {@link
   * #delegations} (+ its {@link #registeredStake} membership), {@link #stakeDeposits}, {@link
   * #bootstrapStakeDeposits}, {@link #drepDeposits} and {@link #rewardBalances} — as a copy of
   * {@code other}'s that shares its keys and values, instead of keeping the instances the snapshot
   * or checkpoint seed decoded. Equal to that seed when {@code other} was seeded from the same
   * snapshot or checkpoint at the same point and has folded nothing since: the settled
   * checkpointer's tracker at boot. Like {@link IncrementalStake#restore}, the maps are replaced
   * verbatim (no seed bumps: both trackers already bumped when they seeded).
   */
  public void shareCredentialMapsFrom(LedgerState other) {
    delegations.clear();
    delegations.putAll(other.delegations);
    registeredStake.clear();
    registeredStake.addAll(other.registeredStake);
    stakeDeposits.clear();
    stakeDeposits.putAll(other.stakeDeposits);
    bootstrapStakeDeposits.clear();
    bootstrapStakeDeposits.putAll(other.bootstrapStakeDeposits);
    drepDeposits.clear();
    drepDeposits.putAll(other.drepDeposits);
    rewardBalances.clear();
    rewardBalances.putAll(other.rewardBalances);
  }

  /**
   * CKD-cred C2: whether this state's six credential-keyed accounting maps ({@link #delegations}
   * with content-equal pool ids, {@link #registeredStake}, {@link #stakeDeposits}, {@link
   * #bootstrapStakeDeposits}, {@link #drepDeposits}, {@link #rewardBalances}) hold the same
   * seed-point contents as {@code other}'s. The settled checkpointer shares maps only when both
   * trackers were seeded from the same point; a mismatch fails closed (no sharing, the settled
   * tracker rescans the UTxO itself). O(n) over the six maps; called once at boot.
   */
  public boolean credentialSeedEquals(LedgerState other) {
    if (!stakeDeposits.equals(other.stakeDeposits)) {
      return false;
    }
    if (!bootstrapStakeDeposits.equals(other.bootstrapStakeDeposits)) {
      return false;
    }
    if (!drepDeposits.equals(other.drepDeposits)) {
      return false;
    }
    if (!rewardBalances.equals(other.rewardBalances)) {
      return false;
    }
    if (!registeredStake.equals(other.registeredStake)) {
      return false;
    }
    if (delegations.size() != other.delegations.size()) {
      return false;
    }
    for (Map.Entry<Credential, byte[]> e : delegations.entrySet()) {
      byte[] theirs = other.delegations.get(e.getKey());
      if (theirs == null || !Arrays.equals(e.getValue(), theirs)) {
        return false;
      }
    }
    return true;
  }

  /**
   * CKD-cred: reuse {@code other}'s credential-keyed entries when this state folds the same block,
   * so the sharing {@link #shareCredentialMapsFrom} sets up survives the certificates and rewards
   * folded after boot; see {@link #canonical}.
   */
  public void internCredentialMapsAgainst(LedgerState other) {
    this.canonical = other;
  }

  /**
   * CKD-cred core: the canonical tracker's boxed total for {@code key} when it equals {@code
   * value}, else a box of our own. Values never change, only instance identity. A {@code null}
   * canonical map (no canonical tracker) and any lookup failure fall back to a box of our own.
   */
  private static Long canonicalLong(Map<Credential, Long> liveValues, Credential key, long value) {
    if (liveValues != null) {
      try {
        Long shared = liveValues.get(key);
        if (shared != null && shared == value) {
          return shared;
        }
      } catch (RuntimeException ignored) {
        // A concurrent read that failed: fall through to a box of our own.
      }
    }
    return value;
  }

  /** CKD-cred: the canonical tracker's recorded deposit for {@code key}, else a box of our own. */
  private Long canonicalStakeDeposit(Credential key, long value) {
    LedgerState live = canonical;
    return canonicalLong(live == null ? null : live.stakeDeposits, key, value);
  }

  /** CKD-cred: the canonical tracker's recorded DRep deposit for {@code key}, else our own box. */
  private Long canonicalDRepDeposit(Credential key, long value) {
    LedgerState live = canonical;
    return canonicalLong(live == null ? null : live.drepDeposits, key, value);
  }

  /** CKD-cred: the canonical tracker's reward balance for {@code key}, else a box of our own. */
  private Long canonicalRewardTotal(Credential key, long value) {
    LedgerState live = canonical;
    return canonicalLong(live == null ? null : live.rewardBalances, key, value);
  }

  /**
   * CKD-cred: the canonical tracker's pool-delegation bytes for {@code key} when content-equal,
   * else our own array. Stored arrays are only ever replaced, never mutated in place, so sharing a
   * content-equal instance is invisible.
   */
  private byte[] canonicalDelegation(Credential key, byte[] pool) {
    LedgerState live = canonical;
    if (live != null) {
      try {
        byte[] shared = live.delegations.get(key);
        if (shared != null && Arrays.equals(shared, pool)) {
          return shared;
        }
      } catch (RuntimeException ignored) {
        // A concurrent read that failed: fall through to our own array.
      }
    }
    return pool;
  }

  /** CKD instrumentation: entries of this per-output stake index shared with {@code other}'s. */
  public long incrementalStakeEntriesSharedWith(LedgerState other) {
    return stake.sharedEntriesWith(other.stake);
  }

  /** CKD instrumentation: the number of indexed stake-bearing outputs. */
  public int incrementalStakeIndexedOutputs() {
    return stake.indexedOutputCount();
  }

  /** The UTxO-controlled lovelace of {@code stakeCredential} (the reward half is added in 1c). */
  public long utxoStakeOf(Credential stakeCredential) {
    return stake.stakeOf(stakeCredential);
  }

  /**
   * #166 diagnostic: a read-only view of the incremental stake's per-output index ({@code outRef →
   * (credential, coin)}), for the outRef-level σ-consistency probe.
   */
  public Map<Transaction.Input, IncrementalStake.StakeRef> incrementalStakeIndex() {
    return stake.indexView();
  }

  public Map<Addresses.StakePointer, Long> incrementalStakeByPointer() {
    return stake.byPointer();
  }

  public Map<Transaction.Input, IncrementalStake.PointerStakeRef> incrementalStakePointerIndex() {
    return stake.pointerIndexView();
  }

  /**
   * A staking credential's frozen active stake (UTxO coin + reward balance) from the {@code set}
   * snapshot — the per-epoch distribution governance ratification weights DRep/SPO votes by (the
   * same {@code set} snapshot {@link #poolDistributionForEpoch} aggregates for the SPO side). Using
   * this rather than the <em>live</em> incremental stake keeps the DRep distribution consistent
   * with the SPO one and with the chain (the ~2-epoch-delayed activated stake). 0 before the
   * snapshots are seeded or for an absent credential.
   */
  public long setSnapshotStakeOf(Credential stakeCredential) {
    return snapshots == null ? 0L : snapshots.set().stake().getOrDefault(stakeCredential, 0L);
  }

  /**
   * A pool's frozen active stake from the {@code set} snapshot — the per-pool row of the same
   * snapshot {@link #setSnapshotStakeOf} reads per credential. Empty before the snapshots are
   * seeded; a seeded snapshot with no row for the pool answers {@code 0} (present zero, exactly
   * as the per-credential read answers {@code 0} for an absent credential).
   */
  public OptionalLong setSnapshotStakeByPoolOf(String poolIdHex) {
    return snapshots == null
        ? OptionalLong.empty()
        : OptionalLong.of(snapshots.set().stakeByPool().getOrDefault(poolIdHex, 0L));
  }

  /** The number of distinct staking credentials currently controlling UTxO stake. */
  public int stakeCredentialCount() {
    return stake.credentialCount();
  }

  /**
   * A read-only view of the live <b>incremental</b> per-credential UTxO stake (#159 σ-exactness
   * check). This is maintained by {@link #applyTransaction} via {@code recordedProduce}/{@code
   * recordedConsume}; it MUST equal a fresh re-derivation from the live UTxO ({@code
   * forEachLiveOutput} → {@link #seedUtxo}). A divergence is a produce/consume/undo drift that
   * makes σ wrong — the residual that false-rejects razor-thin marginal leadership blocks. Exposed
   * for {@code StakeConsistencyCheck} to diff against the off-heap UTxO scan.
   */
  public Map<Credential, Long> incrementalStakeByCredential() {
    return stake.byCredential();
  }

  /**
   * Bulk-restore the <b>complete</b> live incremental (UTxO) stake — the per-credential aggregate
   * and the per-output index — from a from-genesis accounting checkpoint (task&nbsp;#73). Unlike
   * {@link #seedIncrementalStakeByCredential} (aggregate only, for a snapshot seed that re-derives
   * from the persisted UTxO), this installs the full per-output index so the restored projection
   * can continue folding a settled-store delta byte-exactly: spends of pre-checkpoint outputs
   * decrement correctly, and every σ mark the delta freezes reflects the true UTxO stake.
   * Round-trips {@link #incrementalStakeByCredential} + {@link #incrementalStakeIndex} verbatim.
   */
  public void restoreIncrementalStake(
      Map<Credential, Long> byCredential, Map<Transaction.Input, IncrementalStake.StakeRef> index) {
    stake.restore(byCredential, index);
  }

  public void restoreIncrementalStake(
      Map<Credential, Long> byCredential,
      Map<Transaction.Input, IncrementalStake.StakeRef> index,
      Map<Addresses.StakePointer, Long> byPointer,
      Map<Transaction.Input, IncrementalStake.PointerStakeRef> pointerIndex) {
    stake.restore(byCredential, index, byPointer, pointerIndex);
  }

  /** The number of staking credentials currently delegating to some pool. */
  public int delegationCount() {
    return delegations.size();
  }

  /** The pool {@code poolId} (hex) that {@code staker} delegates to, if any. */
  public Optional<String> delegatedPool(Credential staker) {
    byte[] pool = delegations.get(staker);
    return pool == null ? Optional.empty() : Optional.of(HEX.formatHex(pool));
  }

  /**
   * The live count of credentials delegating to {@code poolIdHex} right now — σ-drift
   * instrumentation (#35): a watched pool's count dropping mid-epoch pinpoints a follow-path block
   * that mis-applied a delegation, before the next freeze turns it into a σ=0 leadership miss.
   */
  public int liveDelegatorCount(String poolIdHex) {
    byte[] target = parsePoolId(poolIdHex);
    if (target == null) {
      return 0;
    }
    int n = 0;
    for (byte[] pool : delegations.values()) {
      if (Arrays.equals(pool, target)) {
        n++;
      }
    }
    return n;
  }

  /**
   * A canonical pool-id hex (28 bytes: 56 lowercase hex chars) as bytes, or {@code null} when
   * {@code poolIdHex} is noncanonical (wrong length, uppercase, or unparseable) — a form no live
   * pool id formats to, so the count query answers 0 without formatting every delegation.
   */
  private static byte[] parsePoolId(String poolIdHex) {
    if (poolIdHex == null
        || poolIdHex.length() != 56
        || !poolIdHex.equals(poolIdHex.toLowerCase(Locale.ROOT))) {
      return null;
    }
    try {
      return HEX.parseHex(poolIdHex);
    } catch (IllegalArgumentException nonHex) {
      return null;
    }
  }

  /**
   * Any even-length all-lowercase hex string as bytes, or {@code null} when {@code hex} is
   * noncanonical — a form no stored hash formats to, so the VRF query falls back to the per-entry
   * hex comparison (or answers empty) instead of throwing on unparseable input.
   */
  private static byte[] parseLowerHex(String hex) {
    if (hex == null || (hex.length() & 1) == 1 || !hex.equals(hex.toLowerCase(Locale.ROOT))) {
      return null;
    }
    try {
      return HEX.parseHex(hex);
    } catch (IllegalArgumentException nonHex) {
      return null;
    }
  }

  /**
   * Live stake credentials delegating to each pool, keyed by lowercase pool-id hex. One pass over
   * the delegation map. A pool that nobody delegates to is absent: this map is the folded
   * delegation state, so absence means an empty set, not an unknown one. The lists are copies; the
   * map is safe to read after the caller's ledger lock is released.
   */
  public Map<String, List<Credential>> stakeDelegatorsByPool() {
    Map<BytesKey, List<Credential>> byBytes = new HashMap<>();
    for (Map.Entry<Credential, byte[]> entry : delegations.entrySet()) {
      byte[] pool = entry.getValue();
      if (pool == null || entry.getKey() == null) {
        continue;
      }
      byBytes.computeIfAbsent(BytesKey.of(pool), k -> new ArrayList<>()).add(entry.getKey());
    }
    Map<String, List<Credential>> out = HashMap.newHashMap(byBytes.size());
    byBytes.forEach((pool, members) -> out.put(pool.toHex(), List.copyOf(members)));
    return Map.copyOf(out);
  }

  /**
   * Live delegator counts per pool, keyed by lowercase pool-id hex. The count-only twin of {@link
   * #stakeDelegatorsByPool}: the same guard (a delegation with a null pool or credential is not a
   * delegator of any pool), the same keys, and each count agrees with the corresponding list size —
   * so the row query can answer without materializing the member lists.
   */
  public Map<String, Integer> stakeDelegatorCountsByPool() {
    Map<BytesKey, int[]> counts = new HashMap<>();
    for (Map.Entry<Credential, byte[]> entry : delegations.entrySet()) {
      byte[] pool = entry.getValue();
      if (pool == null || entry.getKey() == null) {
        continue;
      }
      counts.computeIfAbsent(BytesKey.of(pool), k -> new int[1])[0]++;
    }
    Map<String, Integer> out = HashMap.newHashMap(counts.size());
    counts.forEach((pool, n) -> out.put(pool.toHex(), n[0]));
    return Map.copyOf(out);
  }

  /**
   * PERF-BYTES-R3-16: {@link #stakeDelegatorsByPool} restricted to {@code poolIdFilter} — the row
   * query only renders those pools, so other pools' member lists are never built. A {@code null}
   * filter accumulates every pool (identical to the unfiltered overload); a non-hex filter entry
   * can never match a real pool id and is skipped.
   */
  public Map<String, List<Credential>> stakeDelegatorsByPool(Set<String> poolIdFilter) {
    Set<BytesKey> wanted = toBytesKeyFilter(poolIdFilter);
    Map<BytesKey, List<Credential>> byBytes = new HashMap<>();
    for (Map.Entry<Credential, byte[]> entry : delegations.entrySet()) {
      byte[] pool = entry.getValue();
      if (pool == null || entry.getKey() == null) {
        continue;
      }
      BytesKey key = BytesKey.of(pool);
      if (wanted != null && !wanted.contains(key)) {
        continue;
      }
      byBytes.computeIfAbsent(key, k -> new ArrayList<>()).add(entry.getKey());
    }
    Map<String, List<Credential>> out = HashMap.newHashMap(byBytes.size());
    byBytes.forEach((pool, members) -> out.put(pool.toHex(), List.copyOf(members)));
    return Map.copyOf(out);
  }

  /**
   * PERF-BYTES-R3-16: {@link #stakeDelegatorCountsByPool} restricted to {@code poolIdFilter} — the
   * count-only twin of {@link #stakeDelegatorsByPool(Set)}. Same filter semantics; each count
   * agrees with the corresponding filtered list size.
   */
  public Map<String, Integer> stakeDelegatorCountsByPool(Set<String> poolIdFilter) {
    Set<BytesKey> wanted = toBytesKeyFilter(poolIdFilter);
    Map<BytesKey, int[]> counts = new HashMap<>();
    for (Map.Entry<Credential, byte[]> entry : delegations.entrySet()) {
      byte[] pool = entry.getValue();
      if (pool == null || entry.getKey() == null) {
        continue;
      }
      BytesKey key = BytesKey.of(pool);
      if (wanted != null && !wanted.contains(key)) {
        continue;
      }
      counts.computeIfAbsent(key, k -> new int[1])[0]++;
    }
    Map<String, Integer> out = HashMap.newHashMap(counts.size());
    counts.forEach((pool, n) -> out.put(pool.toHex(), n[0]));
    return Map.copyOf(out);
  }

  /**
   * {@code poolIdFilter} hex strings as binary keys, or {@code null} when the filter itself is
   * {@code null} (match every pool).
   */
  private static Set<BytesKey> toBytesKeyFilter(Set<String> poolIdFilter) {
    if (poolIdFilter == null) {
      return null;
    }
    Set<BytesKey> wanted = new HashSet<>(poolIdFilter.size());
    for (String hex : poolIdFilter) {
      if (hex == null) {
        continue;
      }
      try {
        wanted.add(BytesKey.fromHex(hex));
      } catch (IllegalArgumentException notHex) {
        // A non-hex filter entry can never match a real pool id.
      }
    }
    return wanted;
  }

  /**
   * The live total <b>active</b> stake (UTxO-controlled + reward balance) delegated to {@code
   * poolIdHex} — what {@link #freezeLiveSnapshot} would freeze for this pool right now. σ-drift
   * instrumentation (#35). A positive value with {@link #isPoolRegistered} false is the σ=0 symptom
   * ({@link StakeSnapshots#distributionOf} drops a pool whose VRF key is unknown).
   */
  public long liveDelegatedStake(String poolIdHex) {
    byte[] target = parsePoolId(poolIdHex);
    if (target == null) {
      return 0L;
    }
    long total = 0;
    for (Map.Entry<Credential, byte[]> e : delegations.entrySet()) {
      if (Arrays.equals(e.getValue(), target)) {
        total += stake.stakeOf(e.getKey()) + rewardBalances.getOrDefault(e.getKey(), 0L);
      }
    }
    return total;
  }

  /** Whether {@code staker} is currently a registered staking credential. */
  public boolean isRegistered(Credential staker) {
    return registeredStake.contains(staker);
  }

  /**
   * A defensive copy of every currently-registered staking credential (WS82) — the "queried the
   * empty set" source for {@code GetStakeDelegDeposits}: cardano-ledger {@code a8202cd7f3} {@code
   * queryAccountsDeposits} ({@code
   * libs/cardano-ledger-api/src/Cardano/Ledger/Api/State/Query/Account.hs:20-34}) answers every
   * registered account's deposit when the queried credential set is empty ({@code Set.null creds =
   * accountsMap}), not the empty map.
   */
  public Set<Credential> registeredStakeCredentials() {
    return new HashSet<>(registeredStake);
  }

  /**
   * The number of currently-registered staking credentials, without the 1.3M-entry copy {@link
   * #registeredStakeCredentials} builds. For call sites that only need the size (the boundary
   * read-out's credential count).
   */
  public int registeredStakeCount() {
    return registeredStake.size();
  }

  /**
   * The <b>actual deposit</b> {@code staker} paid at registration (the explicit {@code coin} of its
   * Conway {@code reg_cert}/{@code reg_deleg_cert}, or the {@link #keyDeposit} in force at its
   * tag-0 registration, X38), if bean folded that cert, else the bootstrap snapshot's record. Empty
   * for a tag-0 registration folded while {@link #keyDeposit} was unknown, or a bootstrap
   * credential the snapshot seed did not name — the N2C {@code GetStakeDelegDeposits} reply then
   * falls back to the current {@code keyDeposit} pparam. Feeds the byte-exact deposit per
   * credential cardano-ledger's {@code lookupDepositDState} returns.
   */
  public Optional<Long> stakeDepositOf(Credential staker) {
    Long folded = stakeDeposits.get(staker);
    if (folded != null) {
      return Optional.of(folded); // a followed re-registration's explicit deposit wins
    }
    return Optional.ofNullable(
        bootstrapStakeDeposits.get(staker)); // else the snapshot's recorded one
  }

  /**
   * L-REFUND-DREPSEED: the deposit DRep {@code drep}'s registration recorded, if known (seeded from
   * the bootstrap snapshot or folded from a followed tag-16 certificate).
   */
  public OptionalLong drepDepositOf(Credential drep) {
    Long d = drepDeposits.get(drep);
    return d == null ? OptionalLong.empty() : OptionalLong.of(d);
  }

  /** A defensive copy of every recorded DRep deposit — the checkpoint's bulk read. */
  /**
   * DEBUG-EPOCHSTATE gate 1: the retained DRep anchors (verbatim item bytes; absent key = {@code
   * SNothing}). Read-only view for the epoch-state encoder; mutate only through the fold and seeds.
   */
  public java.util.Map<Credential, byte[]> drepAnchors() {
    return java.util.Collections.unmodifiableMap(drepAnchors);
  }

  public java.util.Map<Credential, Long> drepDeposits() {
    return new java.util.HashMap<>(drepDeposits);
  }

  /**
   * The sum of every recorded DRep deposit, without the full-map copy {@link #drepDeposits} builds.
   * Deposits are non-negative, so the summation order between the live map and its copy cannot
   * change the total.
   */
  public long drepDepositsTotal() {
    long total = 0L;
    for (long deposit : drepDeposits.values()) {
      total = Math.addExact(total, deposit);
    }
    return total;
  }

  /** The number of currently-registered pools. */
  public int registeredPoolCount() {
    return registeredPools.size();
  }

  /** Whether a pool with id {@code poolIdHex} is currently registered. */
  public boolean isPoolRegistered(String poolIdHex) {
    return registeredPools.containsKey(poolIdHex);
  }

  /** A snapshot of the currently-registered pool ids (hex) — σ-drift instrumentation (#35). */
  public java.util.Set<String> registeredPoolIds() {
    return new java.util.HashSet<>(registeredPools.keySet());
  }

  /**
   * The VRF key hash of pool {@code poolIdHex}, if registered. The 32-byte hash feeds the {@code
   * StakePoolParams} (field 2) the N2C {@code GetStakePoolParams}/{@code GetPoolState} queries
   * serve. Returns a defensive copy.
   */
  public java.util.Optional<byte[]> poolVrfKeyHash(String poolIdHex) {
    byte[] vrf = registeredPools.get(poolIdHex);
    return vrf == null ? java.util.Optional.empty() : java.util.Optional.of(vrf.clone());
  }

  /**
   * The VRF key hash pool {@code poolIdHex} has STAGED in a pending re-registration ({@link
   * #futureStakePools}, upstream's {@code psFutureStakePoolParams}), if any — the WS53 twin of
   * {@link #poolVrfKeyHash}, seeding {@code CertState#poolFutureVrfKeyHashes} for {@code
   * LedgerValidator#requirePoolVrfKeyNotDuplicated} (WS51 finding H1). Returns a defensive copy.
   */
  public java.util.Optional<byte[]> poolFutureVrfKeyHash(String poolIdHex) {
    FutureStakePool staged = futureStakePools.get(poolIdHex);
    return staged == null
        ? java.util.Optional.empty()
        : java.util.Optional.of(staged.vrfKeyHash().clone());
  }

  /**
   * The pool's live BLS public key (the raw 192-byte {@code bls_pubkey}, canonical form is the
   * rule's business), if the pool is registered with one — the W49 twin of {@link #poolVrfKeyHash},
   * seeding {@code CertState#poolBlsKeys} for {@code
   * LedgerValidator#requirePoolBlsKeyNotDuplicated}. Prefer the active key over any staged one (a
   * staged re-registration must not hide the key the network currently verifies against). Returns a
   * defensive copy.
   */
  public java.util.Optional<byte[]> poolBlsKey(String poolIdHex) {
    PoolParameters p = currentPoolParams.get(poolIdHex);
    if (p == null) {
      return java.util.Optional.empty();
    }
    return p.blsKey().map(k -> k.publicKey().clone());
  }

  /**
   * The BLS public key pool {@code poolIdHex} has STAGED in a pending re-registration ({@link
   * #futureStakePools}), if any — the W49 twin of {@link #poolFutureVrfKeyHash}, seeding {@code
   * CertState#poolFutureBlsKeys}. Returns a defensive copy.
   */
  public java.util.Optional<byte[]> poolFutureBlsKey(String poolIdHex) {
    FutureStakePool staged = futureStakePools.get(poolIdHex);
    if (staged == null) {
      return java.util.Optional.empty();
    }
    return staged.params().blsKey().map(k -> k.publicKey().clone());
  }

  /**
   * The pool's ACTIVE parameters (VRF key hash included, BLS key excluded) as a {@link
   * PoolParamsFingerprint}: {@code psStakePools[pool]} for {@code
   * CertState#poolOwnersWitnessRequired}. {@link PoolParamsFingerprint#UNKNOWN} when the pool is
   * registered but its parameters were not captured whole; empty when it is not registered.
   */
  public java.util.Optional<String> poolParamsFingerprint(String poolIdHex) {
    byte[] vrf = registeredPools.get(poolIdHex);
    if (vrf == null) {
      return java.util.Optional.empty();
    }
    PoolParameters p = currentPoolParams.get(poolIdHex);
    String fp =
        p == null ? null : PoolParamsFingerprint.of(java.util.HexFormat.of().formatHex(vrf), p);
    return java.util.Optional.of(fp == null ? PoolParamsFingerprint.UNKNOWN : fp);
  }

  /**
   * The parameters a pending re-registration will put in force ({@code psFutureStakePoolParams}),
   * as a {@link PoolParamsFingerprint}; empty when none is pending.
   */
  public java.util.Optional<String> poolFutureParamsFingerprint(String poolIdHex) {
    FutureStakePool staged = futureStakePools.get(poolIdHex);
    if (staged == null) {
      return java.util.Optional.empty();
    }
    String fp =
        PoolParamsFingerprint.of(
            java.util.HexFormat.of().formatHex(staged.vrfKeyHash()), staged.params());
    return java.util.Optional.of(fp == null ? PoolParamsFingerprint.UNKNOWN : fp);
  }

  /**
   * A snapshot of the pending pool retirements (pool id hex → the epoch the retirement takes
   * effect). Feeds the {@code GetPoolState} reply's retiring map. A defensive copy.
   */
  public java.util.Map<String, Long> pendingRetirements() {
    return new java.util.HashMap<>(pendingRetirements);
  }

  /**
   * The pools (id hexes) the most recent Dijkstra-rule boundary's POOLREAP retired; see the field.
   * The governance fold consumes it at that boundary (#6379) and it is otherwise inert.
   */
  public java.util.Set<String> lastReapedPoolIds() {
    return lastReapedPools;
  }

  /**
   * A snapshot of the pending re-registrations (pool id hex → the {@link FutureStakePool} POOLREAP
   * will activate at the next boundary) — upstream's {@code psFutureStakePoolParams}
   * (cardano-ledger {@code a8202cd7f3}, {@code CertState.hs:235-239}). Feeds the {@code
   * GetPoolState} reply's future map (field 1 of {@code QueryPoolStateResult}), which used to be
   * served empty regardless of whether one was staged (WS40 left this open: "bean tracks no future
   * params" — bean has tracked them, in this very map, since WS40; only the query never read it). A
   * defensive copy.
   */
  public java.util.Map<String, FutureStakePool> futureStakePools() {
    return new java.util.HashMap<>(futureStakePools);
  }

  /**
   * The pool id (hex), other than {@code excludePoolIdHex}, currently registered — or staged in a
   * pending re-registration — with VRF key hash {@code vrfHex}. Empty when no other pool holds it.
   *
   * <p>Backs {@code VRFKeyHashAlreadyRegistered} (cardano-ledger {@code a8202cd7f3}, {@code
   * Shelley/Rules/Pool.hs:264-306}: {@code psVRFKeyHashes} membership, checked {@code when
   * (hardforkConwayDisallowDuplicatedVRFKeys pv)}). Rather than maintain a separate {@code
   * psVRFKeyHashes}-shaped map (and its own undo journal and checkpoint field), this derives the
   * answer from {@link #registeredPools} and {@link #futureStakePools} — upstream's {@code
   * psStakePools} and {@code psFutureStakePoolParams} respectively, which WS40 already keeps
   * byte-faithful across registration, re-registration, activation ({@link
   * #activateFutureStakePools}), retirement ({@link #reapRetiredPools}), rollback ({@code
   * recordUndo}) and checkpoint restore. A derived query can never drift from those two maps, so
   * the VRF-uniqueness answer is correct at every one of those points automatically, with no extra
   * bookkeeping of its own.
   *
   * <p><b>Not modelled:</b> the one-time HARDFORK-crossing backfill that seeds {@code
   * psVRFKeyHashes} from PRE-EXISTING duplicate VRF keys that predate the rule ({@code
   * populateVRFKeyHashes}, {@code Conway/Rules/HardFork.hs:107-122}, and the {@code NonZero Word64}
   * occurrence-count semantics {@code removeVRFKeyHashOccurrences} needs to tell two grandfathered
   * co-owners of one legacy VRF apart at retirement). Bean has no path that can create a duplicate
   * once this rule is enforced (every registration/re-registration is checked against it), so the
   * gap only matters for real chain history that already contained a duplicate before the network's
   * own crossing — unverifiable here without that live history (WS47 report).
   *
   * <p>W42 ({@code 9df9f98c} {@code Pool.hs:176-186,265-274}) counts every reference. {@link
   * #poolVrfKeyHashOccurrences} is that count. This method stays the single-owner query the pre-W42
   * rule uses.
   */
  public java.util.Optional<String> poolVrfKeyHashOwner(String vrfHex, String excludePoolIdHex) {
    byte[] target = parseLowerHex(vrfHex);
    if (target == null) {
      return java.util.Optional.empty();
    }
    for (java.util.Map.Entry<String, byte[]> e : registeredPools.entrySet()) {
      if (!e.getKey().equals(excludePoolIdHex) && Arrays.equals(e.getValue(), target)) {
        return java.util.Optional.of(e.getKey());
      }
    }
    for (java.util.Map.Entry<String, FutureStakePool> e : futureStakePools.entrySet()) {
      if (!e.getKey().equals(excludePoolIdHex)
          && Arrays.equals(e.getValue().vrfKeyHash(), target)) {
        return java.util.Optional.of(e.getKey());
      }
    }
    return java.util.Optional.empty();
  }

  /**
   * References to {@code vrfHex} held by registered pools outside {@code excludePoolIds}. One for
   * each active key, plus one for a future key that differs from that pool's active key ({@code
   * 9df9f98c} {@code Dijkstra/Rules/Pool.hs:176-186}). A future on a pool that is not registered
   * does not count. POOLREAP releases a superseded active key by replacing it and clearing the
   * future row, so this scan follows that release without a separate map.
   */
  public int poolVrfKeyHashOccurrences(String vrfHex, Set<String> excludePoolIds) {
    Set<String> excluded = excludePoolIds == null ? Set.of() : excludePoolIds;
    byte[] targetVrf = parseLowerHex(vrfHex);
    int n = 0;
    for (Map.Entry<String, byte[]> e : registeredPools.entrySet()) {
      if (excluded.contains(e.getKey()) || e.getValue() == null) {
        continue;
      }
      if (targetVrf != null
          ? Arrays.equals(e.getValue(), targetVrf)
          : HEX.formatHex(e.getValue()).equals(vrfHex)) {
        n++;
      }
    }
    for (Map.Entry<String, FutureStakePool> e : futureStakePools.entrySet()) {
      if (excluded.contains(e.getKey()) || !registeredPools.containsKey(e.getKey())) {
        continue;
      }
      byte[] active = registeredPools.get(e.getKey());
      byte[] future = e.getValue().vrfKeyHash();
      if (future == null || (active != null && Arrays.equals(active, future))) {
        continue;
      }
      if (targetVrf != null
          ? Arrays.equals(future, targetVrf)
          : HEX.formatHex(future).equals(vrfHex)) {
        n++;
      }
    }
    return n;
  }

  /**
   * A defensive copy of every credential's <b>folded</b> registration deposit ({@link
   * #stakeDeposits}), the post-snapshot {@code GetStakeDelegDeposits} source. Bulk read for the
   * {@link Snapshot} checkpoint (it is not UTxO-derivable and a followed re-registration can change
   * it, so it must be captured).
   */
  public java.util.Map<Credential, Long> stakeDeposits() {
    return new java.util.HashMap<>(stakeDeposits);
  }

  /**
   * The sum of every credential's folded registration deposit, without the full-map copy {@link
   * #stakeDeposits} builds. Deposits are non-negative, so the summation order between the live map
   * and its copy cannot change the total. For call sites that only need the sum (the boundary
   * read-out's deposit totals).
   */
  public long stakeDepositsTotal() {
    long total = 0L;
    for (long deposit : stakeDeposits.values()) {
      total = Math.addExact(total, deposit);
    }
    return total;
  }

  /**
   * A defensive copy of every pre-snapshot credential's registration deposit ({@link
   * #bootstrapStakeDeposits}). Bulk read for the {@link Snapshot} checkpoint — de-registrations
   * mutate it after the seed, so it cannot simply be re-seeded on restore.
   */
  public java.util.Map<Credential, Long> bootstrapStakeDeposits() {
    return new java.util.HashMap<>(bootstrapStakeDeposits);
  }

  /**
   * The sum of every pre-snapshot credential's registration deposit, without the full-map copy
   * {@link #bootstrapStakeDeposits} builds. Deposits are non-negative, so the summation order
   * between the live map and its copy cannot change the total.
   */
  public long bootstrapStakeDepositsTotal() {
    long total = 0L;
    for (long deposit : bootstrapStakeDeposits.values()) {
      total = Math.addExact(total, deposit);
    }
    return total;
  }

  /**
   * A defensive copy of the <b>current</b> registered pool parameters ({@link #currentPoolParams},
   * the {@code GetStakePoolParams}/{@code GetPoolState} source and the POOLREAP refund's reward
   * account). Bulk read for the {@link Snapshot} checkpoint. The map values ({@link
   * PoolParameters}) are immutable, so the shallow copy is safe.
   */
  public java.util.Map<String, PoolParameters> currentPoolParams() {
    return new java.util.HashMap<>(currentPoolParams);
  }

  /**
   * The {@code poolDeposit} protocol parameter (the POOLREAP refund amount), or {@code -1} if
   * unseeded. Captured in the {@link Snapshot} so a restored state crossing a retirement boundary
   * refunds the correct deposit rather than nothing.
   */
  public long poolDeposit() {
    return poolDeposit;
  }

  /**
   * The deposit recorded for {@code poolIdHex}, or the current protocol {@link #poolDeposit()} when
   * this pool has no stored deposit. Same fallback {@code GetPoolState} already serves.
   */
  public long poolDepositOf(String poolIdHex) {
    return poolDeposits.getOrDefault(poolIdHex, poolDeposit);
  }

  /**
   * The sum of every registered pool's deposit (each pool's stored deposit, or the current {@link
   * #poolDeposit} protocol parameter when it has none) — the same per-pool amounts the loop over
   * {@code registeredPoolIds()} plus {@link #poolDepositOf} adds, without the id-set copy. Pool
   * deposits are non-negative, so the summation order cannot change the total.
   */
  public long poolDepositsTotal() {
    long total = 0L;
    for (String poolIdHex : registeredPools.keySet()) {
      total = Math.addExact(total, poolDeposits.getOrDefault(poolIdHex, poolDeposit));
    }
    return total;
  }

  /**
   * The {@code govActionLifetime} pparam, or {@code -1} if unseeded. Captured in the {@link
   * Snapshot}.
   */
  public long govActionLifetime() {
    return govActionLifetime;
  }

  /**
   * A defensive copy of the tracked governance-action deposits awaiting return ({@link
   * #proposalDeposits}). Captured in the {@link Snapshot} — the accumulator evolves as proposals
   * are tabled/returned between boundaries, so it cannot be re-seeded and drives the σ reward half
   * at a later boundary ({@link #refundExpiredProposalDeposits}). {@link Governance.GovActionId}
   * keys and {@link ProposalDeposit} values are immutable, so the shallow copy is safe.
   */
  public java.util.Map<Governance.GovActionId, ProposalDeposit> proposalDeposits() {
    return new java.util.HashMap<>(proposalDeposits);
  }

  /**
   * The tracked proposal deposits summed per return credential: upstream's {@code
   * proposalsDeposits} (cardano-ledger {@code a8202cd7f3} {@code
   * Conway/Governance/Proposals.hs:566-577}), which the DRep pulser snapshots as {@code
   * dpProposalDeposits} ({@code Conway/Governance.hs:511}) and adds to the voting stake of the
   * return account's DRep and pool ({@code Conway/Governance/DRepPulser.hs:216-232}). A deposit has
   * left the UTxO and is not in a reward balance, so no stake snapshot of this class holds it.
   *
   * <p>Read after a boundary's returns ({@link #refundExpiredProposalDeposits}, {@link
   * #returnEnactedProposalDeposits}) and before the next block's transactions, the entries are
   * those of the proposals the boundary kept.
   */
  public java.util.Map<Credential, Long> proposalDepositsByReturnCredential() {
    java.util.Map<Credential, Long> byCredential = new java.util.HashMap<>();
    for (ProposalDeposit deposit : proposalDeposits.values()) {
      byCredential.merge(deposit.returnCredential(), deposit.deposit(), Math::addExact);
    }
    return byCredential;
  }

  /**
   * The sum of every tracked gov-action deposit, without the per-credential regrouping {@link
   * #proposalDepositsByReturnCredential} builds. The regrouping only partitions the same deposits,
   * so this total equals the sum of that map's values (all non-negative, hence order-independent).
   * For call sites that only need the sum (the boundary read-out's proposal-deposit total).
   */
  public long proposalDepositsTotal() {
    long total = 0L;
    for (ProposalDeposit deposit : proposalDeposits.values()) {
      total = Math.addExact(total, deposit.deposit());
    }
    return total;
  }

  /**
   * The rotating mark/set/go stake snapshots, or empty until seeded. Feeds the {@code
   * GetStakeSnapshots} reply (per-pool mark/set/go sums + totals). The returned object is the live
   * one held under the tracker monitor — read-only here.
   */
  public java.util.Optional<StakeSnapshots> stakeSnapshots() {
    return java.util.Optional.ofNullable(snapshots);
  }

  /**
   * The reward-account credential of pool {@code poolIdHex}, if registered. Used to derive a pool's
   * <em>default</em> governance vote from what that account is delegated to (upstream {@code
   * defaultStakePoolVote}): a pool that does not vote on an action falls back to its reward
   * account's DRep delegation (always-abstain ⇒ abstain, always-no-confidence ⇒ no-confidence).
   */
  public java.util.Optional<Credential> poolRewardAccount(String poolIdHex) {
    PoolParameters p = poolParams.get(poolIdHex);
    return p == null ? java.util.Optional.empty() : java.util.Optional.of(p.rewardAccount());
  }

  /**
   * Seed the rotating mark/set/go snapshots loaded from the bootstrap snapshot ({@link
   * SnapshotLoader#loadStakeSnapshot} indices 0/1/2) for operating in {@code currentEpoch}. {@code
   * poolDistributionForEpoch(currentEpoch)} then aggregates the {@code set} snapshot — which
   * reproduces the snapshot's stored {@code nesPd} (verified, snapshot-format.md).
   */
  public void seedSnapshots(
      StakeSnapshot mark, StakeSnapshot set, StakeSnapshot go, long currentEpoch) {
    this.snapshots = new StakeSnapshots(mark, set, go, currentEpoch);
    this.cachedGoDistribution = null;
    this.cachedSetDistribution = null;
    this.cachedMarkDistribution = null;
    this.cachedLeiosSetDistribution = null;
    this.cachedLeiosMarkDistribution = null;
  }

  /**
   * Seed the pool → VRF-key-hash map from the bootstrap snapshot's {@code nesPd} so the
   * snapshot-derived distribution carries VRF keys for pools registered <em>before</em> the
   * snapshot (post-snapshot registrations populate it from their certificates via {@link
   * #applyStakeCerts}).
   *
   * <p>X52: {@code nesPd} is not the registered set. A pool outside the {@code psStakePools} seed
   * ({@link #seedPoolVrfKeys}) is dropped, whichever of the two seeds runs first.
   *
   * <p>X53: nor are its VRF keys the registered ones. Once the {@code psStakePools} seed has run,
   * its key wins; this seed adds nothing over it.
   */
  public void seedPoolVrf(PoolDistribution nesPd) {
    for (PoolDistribution.PoolStake p : nesPd.pools()) {
      String hex = HEX.formatHex(p.poolId());
      if (seededStakePoolIds == null) {
        registeredPools.put(hex, p.vrfKeyHash());
      } else if (seededStakePoolIds.contains(hex)) {
        registeredPools.putIfAbsent(hex, p.vrfKeyHash());
      }
    }
    registeredPoolsVersion++;
  }

  /**
   * Seed the VRF key of <b>every</b> registered pool ({@link SnapshotLoader#loadStakePoolVrfKeys},
   * the full {@code psStakePools}), not just those with active stake in {@code nesPd}. σ-drift #35:
   * a pool registered with zero stake at the snapshot epoch is absent from {@code nesPd}, so
   * without this its VRF key is never seeded and {@link StakeSnapshots#distributionOf} drops it
   * (σ=0) once it gains delegated stake — until a followed re-registration re-adds it (which the
   * multi-peer follow can miss).
   *
   * <p>X52: this map is also the registered SET. {@code nesPd} is the pool distribution of the mark
   * frozen one boundary back, before that boundary's POOLREAP (cardano-ledger {@code a8202cd7f3}
   * {@code Conway/Rules/NewEpoch.hs:178}, {@code Conway/Rules/Epoch.hs:290,293}), so it can list a
   * pool that {@code PoolReap.hs:222} has already removed from {@code psStakePools}. Such a pool is
   * dropped here, with the {@code go} row {@link #seedPoolParams} loaded for it. Kept, it made a
   * later registration of that pool a re-registration (staged, no deposit), where {@code
   * Shelley/Rules/Pool.hs:262-276} registers it anew with the deposit.
   *
   * <p>X53: and its VRF keys are the registered keys, over those of {@code nesPd}. A pool whose
   * VRF-changing re-registration took effect at one of those two boundaries ({@code
   * PoolReap.hs:150-166}) has the new key here and the old one in {@code nesPd}. The next SNAP
   * freezes the new one from {@code psStakePools} ({@code Shelley/Rules/Snap.hs:84}, {@code
   * State/SnapShots.hs:215,447-448}), and {@code PoolReap.hs:224-227} has dropped the old one from
   * {@code psVRFKeyHashes}. The seeded set and mark keep their own frozen keys for the two epochs
   * they govern.
   */
  public void seedPoolVrfKeys(Map<String, byte[]> poolIdToVrfKeyHash) {
    seededStakePoolIds = Set.copyOf(poolIdToVrfKeyHash.keySet());
    registeredPools.keySet().retainAll(seededStakePoolIds);
    poolParams.keySet().retainAll(seededStakePoolIds);
    registeredPools.putAll(poolIdToVrfKeyHash);
    registeredPoolsVersion++;
  }

  /**
   * Seed the pool → {@link PoolParameters} map from the bootstrap snapshot ({@code
   * SnapshotLoader#loadPoolParameters}) so the reward calculation has parameters for pools
   * registered <em>before</em> the snapshot (post-snapshot registrations populate it from their
   * certificates via {@link #applyStakeCerts}).
   *
   * <p>X52: the {@code go} rows also hold pools reaped since that freeze. A pool outside the {@code
   * psStakePools} seed ({@link #seedPoolVrfKeys}) is dropped, whichever of the two seeds runs
   * first. The {@code go} snapshot's own frozen rows are not touched.
   */
  public void seedPoolParams(Map<String, PoolParameters> params) {
    params.forEach(
        (hex, p) -> {
          if (seededStakePoolIds == null || seededStakePoolIds.contains(hex)) {
            poolParams.put(hex, p);
          }
        });
  }

  /**
   * Seed the <b>current</b> registered pool parameters from {@code PState.psStakePools} ({@link
   * SnapshotLoader#loadCurrentPoolParameters}) — the byte-exact, up-to-date source for the N2C
   * {@code GetStakePoolParams}/{@code GetPoolState} replies (a stock node serves the current {@code
   * psStakePoolParams}, not the ~2-epoch-stale go-snapshot row {@link #seedPoolParams} loads for
   * the reward calc). These carry the verbatim relays/metadata, so no separate {@link
   * #seedPoolRawWire} is needed for them. Followed (re-)registrations keep this current via {@link
   * #putPoolParams}.
   */
  public void seedCurrentPoolParams(Map<String, PoolParameters> params) {
    currentPoolParams.putAll(params);
  }

  /**
   * Attach the verbatim {@code relays}/{@code metadata} wire CBOR ({@link
   * SnapshotLoader#loadStakePoolRawWire}: each value is the pair {@code (rawRelays, rawMetadata)})
   * to the already-seeded {@link #poolParams}, so the N2C {@code GetStakePoolParams}/{@code
   * GetPoolState} replies re-emit those two fields <b>byte-identically</b> for snapshot-seeded
   * pools (the reward-state rows {@link #seedPoolParams} loads carry no relays/metadata). Must run
   * after {@link #seedPoolParams}; a pool absent from {@code poolParams} (e.g. a registered pool
   * with no reward-state row) is skipped. Best-effort enrichment — never consensus-relevant.
   */
  public void seedPoolRawWire(Map<String, byte[][]> rawWireByPool) {
    rawWireByPool.forEach(
        (hex, pair) -> {
          PoolParameters base = poolParams.get(hex);
          if (base != null && pair.length == 2) {
            poolParams.put(
                hex,
                base.withRawWire(
                    java.util.Optional.ofNullable(pair[0]),
                    java.util.Optional.ofNullable(pair[1])));
          }
        });
  }

  /**
   * The reward-relevant (frozen go-snapshot) parameters of pool {@code poolIdHex}, if registered.
   */
  public Optional<PoolParameters> poolParametersOf(String poolIdHex) {
    return Optional.ofNullable(poolParams.get(poolIdHex));
  }

  /**
   * The <b>current</b> registration parameters of pool {@code poolIdHex} (the {@code
   * GetStakePoolParams}/{@code GetPoolState} source), if registered — from {@code psStakePools},
   * byte-exact and current. Falls back to the frozen {@link #poolParams} only if the current map
   * has no entry (e.g. an older snapshot without a {@code psStakePools} seed), so the query still
   * answers.
   */
  public Optional<PoolParameters> currentPoolParametersOf(String poolIdHex) {
    PoolParameters cur = currentPoolParams.get(poolIdHex);
    return cur != null ? Optional.of(cur) : Optional.ofNullable(poolParams.get(poolIdHex));
  }

  /**
   * A live read-only view of the <b>current</b> pool parameters ({@code psStakePools}), keyed by
   * lowercase pool-id hex. Unmodifiable and allocation-free: the per-pool query path reads one
   * entry through {@link #currentPoolParametersOf} and the batch path iterates this view, so
   * neither copies the map. Valid only while the caller holds the ledger's exclusive access.
   */
  public Map<String, PoolParameters> currentPoolParamsView() {
    return java.util.Collections.unmodifiableMap(currentPoolParams);
  }

  /**
   * A live read-only view of the <b>frozen</b> go-snapshot pool parameters, keyed by lowercase
   * pool-id hex. Unmodifiable and allocation-free; the batch path iterates it together with
   * {@link #currentPoolParamsView} so an older state without a {@code psStakePools} seed still
   * answers. Same confinement contract as {@link #currentPoolParamsView}.
   */
  public Map<String, PoolParameters> poolParamsView() {
    return java.util.Collections.unmodifiableMap(poolParams);
  }

  /**
   * Seed the pool → relays map from the bootstrap snapshot's registered pool params ({@code
   * SnapshotLoader#loadStakePoolParams}) — the current registered set, for P2P ledger-peer
   * discovery. Post-snapshot registrations add to it from their certificates (via {@link
   * #applyStakeCerts} → {@code putPoolParams}).
   */
  public void seedPoolRelays(Map<String, List<Relay>> relays) {
    relays.forEach(
        (id, rs) -> {
          if (!rs.isEmpty()) {
            poolRelays.put(id, rs);
          }
        });
  }

  /** Pool {@code poolIdHex}'s relays for ledger-peer discovery (empty if unknown). */
  public List<Relay> relaysOf(String poolIdHex) {
    return poolRelays.getOrDefault(poolIdHex, List.of());
  }

  /** The number of pools whose reward parameters are currently tracked. */
  public int poolParameterCount() {
    return poolParams.size();
  }

  /**
   * Seed the pots (treasury/reserves/fees) from the bootstrap snapshot ({@code
   * SnapshotLoader#loadPots}).
   */
  public void seedPots(Pots seed) {
    this.pots = seed;
    // sigma-7b: the frozen fee snapshot is ssFee. A snapshot seed must then call seedLiveFeePot
    // with utxosFees — this line alone would also put ssFee in the live pot and drop the fees
    // accrued since the boundary (preview e1431). Genesis seeds both at 0, so it does not.
    this.rewardFeeSnapshot = seed == null ? 0 : seed.fees();
  }

  /**
   * Install the snapshot's live fee pot ({@code utxosFees}) without touching the frozen {@code
   * ssFee} ({@link #rewardFeeSnapshot}).
   *
   * <p>Mid-epoch {@code utxosFees = ssFee + fees accrued since the last boundary} (cardano-ledger
   * {@code a8202cd7f3}, {@code Snap.hs:101} copies the pot into {@code ssFee} and does not zero it;
   * {@code IncrementalStake.hs:126} later subtracts {@code deltaF = -ssFee}). {@link #seedPots}
   * from {@link SnapshotLoader#loadPots} stores {@code ssFee} in both fields. Leaving the live pot
   * there makes the first boundary's debit erase the fees accrued since the snapshot's previous
   * boundary, so the next reward update — the one the preview e1431 soak withdrew — is short. Call
   * this after {@link #seedPots}.
   */
  public void seedLiveFeePot(long utxosFees) {
    if (pots == null) {
      throw new IllegalStateException("seedPots before seedLiveFeePot");
    }
    setPots(new Pots(pots.treasury(), pots.reserves(), utxosFees));
  }

  /**
   * Replace the pots and the frozen fee snapshot together, verbatim — the restore seam for a caller
   * that captured both (an undo record). Unlike {@link #seedPots}, it does not re-derive the frozen
   * value from the fee pot: that re-derivation is a bootstrap stand-in, and applied on a rollback
   * it would overwrite the real frozen {@code ssFee} with the live pot (L-CKPT).
   */
  public void restorePots(Pots pots, long rewardFeeSnapshot) {
    this.pots = pots;
    this.rewardFeeSnapshot = rewardFeeSnapshot;
  }

  /**
   * sigma-7b: the fee pot FROZEN at the last epoch boundary -- upstream's {@code ssFee}, recorded
   * by SNAP ({@code Snap.hs:96-102}) and the only fee value the reward update may consume ({@code
   * rPot = ssFee <> deltaR1}, {@code PulsingReward.hs:139}). The live {@code pots.fees()} keeps
   * accruing the CURRENT epoch's fees on top; consuming it instead pays each epoch's reward pot one
   * epoch of fees too early, which is a permanent, per-epoch divergence from the chain.
   */
  private long rewardFeeSnapshot;

  /** The frozen fee snapshot ({@code ssFee}) the next reward update will consume. Test seam. */
  public long rewardFeeSnapshot() {
    return rewardFeeSnapshot;
  }

  /**
   * Seed the {@code poolDeposit} protocol parameter (deployed pparams idx 6) so a pool retirement
   * refunds the correct deposit to its reward account at POOLREAP (cardano-ledger {@code
   * PoolReap.hs}). Without it a retirement refunds nothing.
   */
  public void seedPoolDeposit(long deposit) {
    this.poolDeposit = deposit;
  }

  /**
   * X38: seed the {@code keyDeposit} parameter in force (the snapshot's or the provider's current
   * pparams), which a tag-0 registration records from now on ({@link #keyDeposit}). Seeding is
   * pre-block, like {@link #seedPoolDeposit}, so it is not journaled.
   */
  public void seedKeyDeposit(long deposit) {
    this.keyDeposit = deposit;
  }

  /**
   * The {@code keyDeposit} parameter σ records at a tag-0 registration, or {@code -1} if unknown.
   * Captured in the {@link Snapshot}.
   */
  public long keyDeposit() {
    return keyDeposit;
  }

  /**
   * Seed per-pool {@code spsDeposit} values ({@link SnapshotLoader#loadPoolDeposits}). A pool
   * absent from this map is refunded {@link #poolDeposit} at POOLREAP. Seeding is pre-block, like
   * {@link #seedPoolDeposit}, so it is not journaled. Does not replace an entry already recorded.
   */
  public void seedPoolDeposits(Map<String, Long> deposits) {
    deposits.forEach(poolDeposits::putIfAbsent);
  }

  /**
   * Seed {@code PState.psRetiring} from the bootstrap snapshot ({@link
   * SnapshotLoader#loadPendingRetirements}). A retirement certified before the snapshot is not
   * replayed; without this map {@link #reapRetiredPools} never refunds that pool's deposit. Seeding
   * is pre-block, like the other snapshot seeds, so it is not journaled.
   */
  public void seedPendingRetirements(Map<String, Long> retiring) {
    pendingRetirements.putAll(retiring);
  }

  /**
   * Seed {@code PState.psFutureStakePoolParams} ({@link SnapshotLoader#loadFutureStakePoolParams}).
   * The map is applied by {@link #activateFutureStakePools} at the next POOLREAP, not here: SNAP
   * must freeze the parameters the snapshot already recorded. Seeding is pre-block, like {@link
   * #seedPendingRetirements}, so it is not journaled.
   */
  public void seedFutureStakePools(Map<String, FutureStakePool> future) {
    futureStakePools.putAll(future);
  }

  /** Seed the reward-formula params (ρ, τ, a0, nOpt) from the bootstrap snapshot. */
  public void seedRewardParams(RewardParams params) {
    this.rewardParams = params;
    followRewardKeysIfHeld();
  }

  /** The name {@link Enact} reports for this class's reader of the enacted updates. */
  public static final String SIGMA_FOLLOWER = "LedgerState.applyEnactedParameterUpdates (sigma)";

  /** Keys 8-11/38 are followed only with reward parameters (none for a maxSupply == 0 rotation). */
  private void followRewardKeysIfHeld() {
    if (rewardParams != null) {
      EnactedParamUpdate.registerRewardFollower(SIGMA_FOLLOWER);
    }
  }

  /**
   * L-RWPP: record the reward-formula params an enacted {@code ParameterChange} puts in force from
   * {@code epochInForce} on (see {@link #stagedRewardParams}). The enacted pparams carry no {@code
   * d} (Babbage removed it), so the {@code d} in force is kept.
   *
   * <p>A no-op when the reward params are unseeded (the reward calculation is inert then) and when
   * the enactment changes none of the five values — which is every enactment that does not touch
   * update keys 8–11, so an unchanged case leaves the state, and its checkpoint, byte-identical.
   * Journaled: inside an open block frame, or — when an enact sink runs after the ledger tracker
   * has already committed this block — on the newest committed frame, so a rollback across the
   * enacting block unstages it.
   */
  public void stageRewardParams(long epochInForce, RewardParams enacted) {
    stageRewardParams(epochInForce, enacted, false);
  }

  /**
   * As {@link #stageRewardParams(long, RewardParams)}, but with the {@code d} of {@code enacted}:
   * the pre-Conway parameters carry the decentralisation parameter, which genesis-key updates move
   * (mainnet: 1 at Shelley, stepped to 0 by epoch 257) and the Alonzo-to-Babbage translation drops
   * (Babbage's {@code ppDG} is {@code minBound}, 0). The reward update rewarding an epoch reads the
   * {@code d} in force during that epoch, {@code prevPParams} (cardano-ledger {@code a8202cd7f3}
   * {@code Shelley/LedgerState/PulsingReward.hs:120}).
   */
  public void stageRewardParamsWithDecentralisation(long epochInForce, RewardParams enacted) {
    stageRewardParams(epochInForce, enacted, true);
  }

  private void stageRewardParams(long epochInForce, RewardParams enacted, boolean takeD) {
    if (rewardParams == null || enacted == null) {
      return;
    }
    RewardParams before = rewardParamsInForce(epochInForce - 1);
    RewardParams candidate = takeD ? enacted : enacted.withDecentralisation(before.d());
    RewardParams prior = stagedRewardParams.get(epochInForce);
    boolean unchanged = candidate.equals(before);
    if (unchanged ? prior == null : candidate.equals(prior)) {
      return;
    }
    noteKeyOnNewestFrame(JField.STAGED_REWARD_PARAMS, epochInForce);
    recordUndoOnNewestFrame(
        () -> {
          if (prior == null) {
            stagedRewardParams.remove(epochInForce);
          } else {
            stagedRewardParams.put(epochInForce, prior);
          }
        });
    if (unchanged) {
      stagedRewardParams.remove(epochInForce);
    } else {
      stagedRewardParams.put(epochInForce, candidate);
    }
  }

  /** The reward-formula params in force during {@code epoch} (L-RWPP); {@code null} if unseeded. */
  private RewardParams rewardParamsInForce(long epoch) {
    Map.Entry<Long, RewardParams> staged = stagedRewardParams.floorEntry(epoch);
    return staged != null ? staged.getValue() : rewardParams;
  }

  /**
   * L-RWPP: after the boundary into {@code enteredEpoch} the next reward update rewards {@code
   * enteredEpoch - 1}, so every staged entry keyed at or before it is folded into {@link
   * #rewardParams} (the latest wins). Journaled with the tick's frame.
   */
  private void promoteStagedRewardParams(long enteredEpoch) {
    java.util.SortedMap<Long, RewardParams> due = stagedRewardParams.headMap(enteredEpoch);
    if (due.isEmpty()) {
      return;
    }
    RewardParams priorParams = rewardParams;
    Map<Long, RewardParams> priorDue = new java.util.TreeMap<>(due);
    noteScalar(Scalar.REWARD_PARAMS);
    for (Long epochInForce : priorDue.keySet()) {
      noteKey(JField.STAGED_REWARD_PARAMS, epochInForce);
    }
    recordUndo(
        () -> {
          rewardParams = priorParams;
          stagedRewardParams.putAll(priorDue);
        });
    rewardParams = due.get(((java.util.TreeMap<Long, RewardParams>) priorDue).lastKey());
    due.clear();
  }

  /**
   * {@link #recordUndo}, but when no block frame is open, onto the newest COMMITTED frame. An enact
   * sink behind the composite follow sink runs after the ledger tracker has committed the block it
   * fires on, so that frame is the block that carried the enactment.
   */
  private void recordUndoOnNewestFrame(Runnable inverse) {
    probeUndoSite(newestFrame());
    if (newestFrame() == null && pinSelfCheck && journalK > 0) {
      selfCheckInvalidate();
    }
    if (current != null) {
      current.undos.add(inverse);
    } else if (journalK > 0 && !history.isEmpty()) {
      history.peekLast().undos.add(inverse);
    }
  }

  /**
   * Update <em>only</em> the decentralisation parameter {@code d} of the current reward params,
   * leaving the monetary constants (ρ/τ/a0/nOpt) untouched — the per-epoch {@code d} feed a
   * from-genesis reward calculation needs (plan {@code staking-ledger-from-genesis.md} #42's 🔴
   * {@code d}-parameter/overlay item; wired here so an accounting projection can thread the
   * effective {@code d} for each pre-Conway epoch into {@link RewardsCalculator} via {@link
   * #computeRewardUpdate}). The reward <em>formula</em> already applies {@code (1 − d)} ({@link
   * Rewards#efficiency}); this only changes which {@code d} it sees.
   *
   * <p>A no-op when the reward params are not seeded ({@code d} is meaningless without them — the
   * reward calc is inert in that state anyway). Journaled: if a block frame is open the prior
   * params are restored on rollback, so a reorg across the boundary where {@code d} stepped is
   * exact. The caller (the projection) also re-applies {@code d} deterministically from its epoch
   * schedule every time it re-crosses the boundary, so correctness does not rely on the journal
   * alone.
   */
  public void setDecentralisation(Ratio d) {
    if (rewardParams == null) {
      return; // unseeded: no reward params to refine; the reward calc is inert here
    }
    RewardParams prior = rewardParams;
    noteScalar(Scalar.REWARD_PARAMS);
    recordUndo(() -> rewardParams = prior);
    rewardParams = rewardParams.withDecentralisation(d);
  }

  /**
   * Seed the per-credential reward balances from the bootstrap snapshot's accounts ({@code
   * SnapshotLoader#loadAccounts}) — the non-UTxO half of each credential's active stake.
   */
  public void seedRewards(Map<Credential, Long> balances) {
    for (Map.Entry<Credential, Long> e : balances.entrySet()) {
      rewardBalances.put(stake.canonicalCredential(e.getKey()), e.getValue());
    }
    bumpAccountsVersion();
  }

  /**
   * Seed the live <b>incremental stake</b> directly from the snapshot's {@code utxosStakeDistr}
   * ({@link SnapshotLoader#loadIncrementalStakeCredMap}). Needed for the live total-stake-fraction
   * distribution ({@code GetStakeDistribution2} = cardano-ledger {@code poolsByTotalStakeFraction})
   * on a {@link LedgerState} seeded from a snapshot {@code state} alone — i.e. without replaying
   * the UTxO {@code tables} through {@link #applyTransaction} (which is how the live follower keeps
   * the incremental stake current). The live follower seeds the per-output index from the UTxO
   * instead, so this is for the snapshot-only / pre-UTxO-scan path; it installs the per-credential
   * aggregate only (see {@link IncrementalStake#seedByCredential}).
   */
  public void seedIncrementalStakeByCredential(Map<Credential, Long> credStake) {
    stake.seedByCredential(credStake);
  }

  /**
   * #158 — seed the tracked governance-action deposits from the bootstrap gov state ({@code
   * SnapshotGovStateLoader}): each tabled proposal's deposit + return account, keyed by its {@link
   * Governance.GovActionId}, with the expiry epoch the snapshot recorded. At each subsequent epoch
   * boundary an expired action's deposit is returned to its return account's reward balance ({@link
   * #refundExpiredProposalDeposits}). Without this, a delegator that tabled a gov action and let it
   * expire stays under-counted by the deposit until a re-snapshot — the #158 σ false-reject (a
   * 100,000-ADA TreasuryWithdrawals deposit returned to credential {@code 104b7df2…} entering
   * Preview epoch 1335 that bean dropped, sinking pool1397kpa7's σ below the leader threshold for
   * block 4,411,744 at epoch 1337).
   *
   * @param tabled proposals tabled at bootstrap (deposit + return reward account), by action id
   * @param expiresAfter each action's expiry epoch (it is removed entering {@code expiresAfter + 2}
   *     — the removal test {@code gasExpiresAfter < reCurrentEpoch} runs against the epoch that
   *     just COMPLETED; see {@link #refundExpiredProposalDeposits})
   */
  public void seedProposalDeposits(
      Map<Governance.GovActionId, Governance.ProposalProcedure> tabled,
      Map<Governance.GovActionId, Long> expiresAfter) {
    for (Map.Entry<Governance.GovActionId, Governance.ProposalProcedure> e : tabled.entrySet()) {
      Long exp = expiresAfter.get(e.getKey());
      if (exp == null) {
        continue; // no recorded expiry — cannot schedule a return; skip (defensive)
      }
      Credential returnCred = Addresses.rewardAccountCredential(e.getValue().rewardAccount());
      if (returnCred == null) {
        continue; // malformed return account — no reward credit possible
      }
      proposalDeposits.put(
          e.getKey(), new ProposalDeposit(e.getValue().deposit(), returnCred, exp));
    }
  }

  /**
   * #158 — seed {@code govActionLifetime} (deployed pparam idx 26) so a proposal tabled by the
   * followed chain can be scheduled to expire ({@code proposedEpoch + govActionLifetime}). Until
   * seeded, live-tabled proposals are not tracked for a deposit return.
   */
  public void seedGovActionLifetime(long lifetime) {
    this.govActionLifetime = lifetime;
  }

  /**
   * WS58: apply the {@code protocol_param_update} maps of the ParameterChange actions enacted
   * entering {@code epochInForce}, in enactment order, to the parameters σ keeps itself.
   *
   * <p>{@code govActionLifetime}: upstream's GOV rule sets {@code gasExpiresAfter = curEpoch +
   * govActionLifetime} from the LEDGER environment's pparams (cardano-ledger {@code a8202cd7f3},
   * {@code Conway/Rules/Gov.hs:409-417,562-563}; the environment is built from the ledger's own
   * {@code pp}, {@code Conway/Rules/Ledger.hs:368,428}), and those are the pparams the epoch
   * boundary just put in force ({@code Conway/Rules/Epoch.hs:327}). A proposal tabled in {@code
   * epochInForce} or later therefore expires after the enacted lifetime, and {@link
   * #applyTransaction} reads this field for exactly that. Before this call σ kept the lifetime it
   * was seeded with for ever, so every deposit tabled after an enacted change was returned at the
   * wrong boundary.
   *
   * <p>The reward-formula parameters (rho, tau, a0, nOpt; update keys 8–11): each update, in order,
   * overlays the values σ has in force for {@code epochInForce - 1}, and the result is staged for
   * {@code epochInForce} ({@link #stageRewardParams}, L-RWPP). Only the keys an update sets change:
   * σ's own values fill the rest, never another array's (the from-genesis RATIFY seed ratifies
   * against a Conway array whose non-governance fields are defaults, not this network's genesis).
   * Staging an unchanged set is a no-op, so this and the one-shot or {@code
   * -Dcardano.bean.ratify.enact} sinks, which stage the same values from the served array, agree.
   *
   * <p>X38, {@code keyDeposit} (update key 5, {@code conway.cddl:667}): the amount a stake
   * registration stores is the LEDGER environment's {@code ppKeyDeposit} ({@code
   * Conway/Rules/Deleg.hs:202, :242, :304}), so a tag-0 registration from {@code epochInForce} on
   * records the enacted value ({@link #keyDeposit}). Likewise {@code poolDeposit} (update key 6): a
   * pool registered from {@code epochInForce} on records the enacted deposit ({@link
   * #rememberPoolDeposit}), which POOLREAP later refunds.
   *
   * <p>Journaled on the open block frame (the boundary tick's), so a rollback across the boundary
   * restores the previous lifetime, key deposit and unstages the parameters. An update this cannot
   * decode is skipped and logged; σ keeps the values it has, except the key deposit: that update
   * may have changed it, so σ forgets it and records nothing at a tag-0 registration rather than a
   * value it cannot vouch for.
   */
  public void applyEnactedParameterUpdates(long epochInForce, List<byte[]> updates) {
    if (updates == null) {
      return;
    }
    RewardParams staged = rewardParams == null ? null : rewardParamsInForce(epochInForce - 1);
    boolean rewardParamsChanged = false;
    for (byte[] update : updates) {
      EnactedParamUpdate fields;
      try {
        fields = EnactedParamUpdate.decode(update);
      } catch (RuntimeException unreadable) {
        LOG.log(
            System.Logger.Level.WARNING,
            "WS58: an update enacted for epoch "
                + epochInForce
                + " does not decode; σ keeps its parameters but forgets the key deposit: "
                + unreadable);
        adoptKeyDeposit(-1L);
        continue;
      }
      fields.govActionLifetime().ifPresent(this::adoptGovActionLifetime);
      fields.keyDeposit().ifPresent(this::adoptKeyDeposit);
      fields.poolDeposit().ifPresent(this::adoptPoolDeposit);
      if (staged != null && fields.touchesRewardParams()) {
        staged = fields.overlay(staged);
        rewardParamsChanged = true;
      }
    }
    if (rewardParamsChanged) {
      stageRewardParams(epochInForce, staged);
    }
  }

  private void adoptGovActionLifetime(long lifetime) {
    if (lifetime == govActionLifetime) {
      return;
    }
    long prior = govActionLifetime;
    noteScalarOnNewestFrame(Scalar.GOV_ACTION_LIFETIME);
    recordUndoOnNewestFrame(() -> govActionLifetime = prior);
    govActionLifetime = lifetime;
  }

  private void adoptKeyDeposit(long deposit) {
    if (deposit == keyDeposit) {
      return;
    }
    long prior = keyDeposit;
    noteScalarOnNewestFrame(Scalar.KEY_DEPOSIT);
    recordUndoOnNewestFrame(() -> keyDeposit = prior);
    keyDeposit = deposit;
  }

  /**
   * Adopt an enacted {@code poolDeposit} (update key 6): the amount a pool registration from {@code
   * epochInForce} on records ({@link #rememberPoolDeposit}) and POOLREAP refunds. Without this a
   * governance change to the deposit kept refunding the bootstrap value.
   */
  private void adoptPoolDeposit(long deposit) {
    if (deposit == poolDeposit) {
      return;
    }
    long prior = poolDeposit;
    noteScalarOnNewestFrame(Scalar.POOL_DEPOSIT);
    recordUndoOnNewestFrame(() -> poolDeposit = prior);
    poolDeposit = deposit;
  }

  /**
   * #158 — track a gov action tabled by the followed chain (the fold-path counterpart to {@link
   * #seedProposalDeposits}): its deposit is returned to {@code returnCredential}'s reward balance
   * when it is removed, at the boundary entering {@code expiresAfter + 2} (see {@link
   * #refundExpiredProposalDeposits}). Reversible — a reorg that drops the tabling tx drops the
   * tracked deposit.
   */
  private void registerProposalDeposit(
      Governance.GovActionId id, long deposit, Credential returnCredential, long expiresAfter) {
    ProposalDeposit prior = proposalDeposits.get(id);
    noteKey(JField.PROPOSAL_DEPOSITS, id);
    recordUndo(
        () -> {
          if (prior == null) {
            proposalDeposits.remove(id);
          } else {
            proposalDeposits.put(id, prior);
          }
        });
    proposalDeposits.put(id, new ProposalDeposit(deposit, returnCredential, expiresAfter));
  }

  /**
   * AR2-01 — seed the REGISTERED stake credentials, independently of whether they delegate.
   *
   * <p>{@link #seedDelegations} was the only bootstrap writer of {@code registeredStake}, so bean's
   * registered population was silently the DELEGATED population. That was tolerable while nothing
   * enforced membership; the #204 withdrawal-drain work then began enforcing it ({@code
   * requireWithdrawalsDrainAccounts} throws {@code WithdrawalsMissingAccounts} when {@link #lookup}
   * reports a credential unregistered, and {@code lookup} resolves a credential only when {@code
   * registeredStake.contains(c)} while marking it {@code queried} regardless — so the {@code
   * covers} guard passes and the membership verdict fires). A credential registered on chain but
   * not delegating therefore false-rejects a chain-valid withdrawal, and the same seed drives
   * {@code ProposalReturnAccountDoesNotExist}.
   *
   * <p>The population is real rather than theoretical: bean's own POOLREAP path ({@code
   * clearDelegationsTo}) manufactures registered-undelegated credentials at every pool retirement,
   * and re-registering an already-registered credential is itself invalid, so such a credential can
   * never re-enter the set once missed.
   *
   * <p>In a Cardano snapshot the DState accounts map IS the registered set — an account exists iff
   * the stake credential is registered — so its key set is exactly this input, and both seed sites
   * already decode the whole map to seed rewards from it. This is the credential-side twin of the
   * fix the pool side already got ({@link #seedPoolVrfKeys} loads the full map because "a pool
   * registered with zero stake is absent from nesPd").
   */
  public void seedRegisteredStake(java.util.Collection<Credential> registeredCredentials) {
    registeredStake.addAll(registeredCredentials);
    bumpAccountsVersion();
  }

  /**
   * Seed the live <b>delegation map</b> (staking credential → pool id) from the bootstrap
   * snapshot's accounts ({@code SnapshotLoader#loadAccounts}, the DState {@code poolDelegation}
   * field). <b>Required for leadership past the snapshot epoch+1:</b> {@link #freezeLiveSnapshot}
   * iterates this map to build each self-frozen stake snapshot. The snapshot's <em>stored</em>
   * mark/set/go carry the per-pool σ for the snapshot epoch and +1 (used directly), but every later
   * epoch's σ is a mark bean <em>self-freezes</em> from the live delegation map — so without this
   * seed the live map holds only post-bootstrap delegation certs, the self-frozen σ is (almost)
   * empty, and the producer leads nothing from epoch+2 on. Each seeded credential is also a
   * registered staker.
   */
  public void seedDelegations(Map<Credential, byte[]> delegationsByCredential) {
    for (Map.Entry<Credential, byte[]> e : delegationsByCredential.entrySet()) {
      Credential c = stake.canonicalCredential(e.getKey()); // one instance across the maps
      delegations.put(c, e.getValue());
      registeredStake.add(c);
    }
    bumpAccountsVersion();
  }

  /**
   * Seed the per-credential <b>actual registration deposits</b> of every credential registered
   * <em>before</em> the snapshot point, decoded from the bootstrap snapshot's {@code DState}
   * accounts ({@link SnapshotLoader#loadAccountDeposits}). This is the byte-exact source for the
   * N2C {@code GetStakeDelegDeposits} (22) reply for a pre-snapshot credential — cardano-ledger's
   * {@code lookupDepositDState} returns the deposit recorded at registration, which differs from
   * the current {@code keyDeposit} pparam after a governance change. Without this seed such a
   * credential would answer the stale {@code keyDeposit}. A followed re-registration's explicit
   * deposit (folded into {@link #stakeDeposits}) takes precedence; a de-registration drops the
   * seeded entry. Stored in a separate map so a later de-registration's per-block undo restores it
   * precisely on a reorg.
   */
  public void seedStakeDeposits(Map<Credential, Long> depositsByCredential) {
    for (Map.Entry<Credential, Long> e : depositsByCredential.entrySet()) {
      bootstrapStakeDeposits.put(stake.canonicalCredential(e.getKey()), e.getValue());
    }
  }

  /**
   * L-REFUND-DREPSEED: seed every pre-snapshot DRep's recorded deposit from the bootstrap
   * snapshot's {@code VState} ({@code DRepState} field 2, {@link
   * SnapshotGovStateLoader#decodeDRepDeposits}). Without it a DRep registered before the snapshot
   * point has no record, and its deregistration falls back to the one-sided parameter bound.
   */
  public void seedDRepDeposits(Map<Credential, Long> depositsByDRep) {
    drepDeposits.putAll(depositsByDRep);
  }

  /**
   * DEBUG-EPOCHSTATE gate 1: seed every pre-snapshot DRep's verbatim anchor item bytes from the
   * bootstrap snapshot's {@code VState} ({@code DRepState} field 1, {@link
   * SnapshotGovStateLoader#decodeDRepAnchors}). Absent keys ({@code SNothing} anchors) stay absent.
   */
  public void seedDRepAnchors(Map<Credential, byte[]> anchorsByDRep) {
    anchorsByDRep.forEach((c, raw) -> drepAnchors.put(c, raw.clone()));
  }

  /** Accrue a block's transaction fees into the fees pot (consumed by the next reward update). */
  public void accrueFees(long fees) {
    if (pots != null && fees != 0) {
      setPots(new Pots(pots.treasury(), pots.reserves(), pots.fees() + fees));
    }
  }

  /** Count one block made by pool {@code poolId} in the current epoch ({@code nesBcur}). */
  public void recordBlock(byte[] poolId) {
    BytesKey key = BytesKey.of(poolId);
    String poolIdHex = poolIdHexCache.get(key);
    if (poolIdHex == null) {
      poolIdHex = HexFormat.of().formatHex(poolId);
      if (poolIdHexCache.size() < 8_192) {
        poolIdHexCache.put(key, poolIdHex);
      }
    }
    recordBlock(poolIdHex);
  }

  /** Count one block made by pool {@code poolIdHex} in the current epoch ({@code nesBcur}). */
  public void recordBlock(String poolIdHex) {
    Long prior = blocksThisEpoch.get(poolIdHex);
    noteKey(JField.BLOCKS_THIS_EPOCH, poolIdHex);
    recordUndo(
        () -> {
          if (prior == null) {
            blocksThisEpoch.remove(poolIdHex);
          } else {
            blocksThisEpoch.put(poolIdHex, prior);
          }
        });
    blocksThisEpoch.merge(poolIdHex, 1L, Long::sum);
  }

  /**
   * Seed the previous epoch's per-pool block counts ({@code nesBprev}) from the bootstrap snapshot
   * ({@code SnapshotLoader#loadBlocks(state, true)}) — the reward calculation's block input for the
   * first epochs after bootstrap, before the node has followed a full epoch of its own.
   */
  public void seedBlocksPrevEpoch(Map<String, Long> blocks) {
    blocksPrevEpoch.putAll(blocks);
  }

  /**
   * Seed the <em>current</em> epoch's per-pool block counts ({@code nesBcur}) from the bootstrap
   * snapshot ({@code SnapshotLoader#loadBlocks(state, false)}) — the blocks already made this epoch
   * before the snapshot point. <b>Required for reward correctness:</b> a Mithril snapshot sits near
   * the end of its epoch, so {@code nesBcur} already holds almost the whole epoch's blocks. The
   * live follow then continues counting from the snapshot point forward, so {@code blocksThisEpoch}
   * reaches the epoch's full count. Without this seed, the first boundary rotation ({@code nesBprev
   * ← nesBcur}) carries an almost-empty count, and the reward calculation two epochs out
   * under-credits exactly the pools that made the discarded blocks — a per-pool deficit that drifts
   * σ low and compounds (the G1c-rewards-live drift; {@code BlockCountSeedDriftIT}).
   */
  public void seedBlocksThisEpoch(Map<String, Long> blocks) {
    blocksThisEpoch.putAll(blocks);
  }

  /** Blocks pool {@code poolIdHex} has made so far in the current epoch. */
  public long blocksThisEpochOf(String poolIdHex) {
    return blocksThisEpoch.getOrDefault(poolIdHex, 0L);
  }

  /**
   * An immutable copy of the per-pool block counts for the in-progress epoch ({@code nesBcur}) —
   * pool-id hex → blocks produced. Read for the epoch-history retention snapshot at the boundary
   * (before {@link #tickEpoch} rotates {@code nesBcur → nesBprev}). A copy, so a caller may retain
   * it safely across subsequent mutations.
   */
  public Map<String, Long> blocksThisEpoch() {
    return Map.copyOf(blocksThisEpoch);
  }

  /**
   * A read-only view of the same counts {@link #blocksThisEpoch} copies, for the provider's
   * per-block {@code StateView}: its compact constructor {@code Map.copyOf}s once more, so handing
   * it the view keeps the single copy it already takes and drops this method's redundant first one
   * on the hottest path. A read-only view: do not retain across folds — unlike the copy, the view
   * observes later mutations (in particular the boundary rotation must keep reading the copy).
   */
  public Map<String, Long> blocksThisEpochView() {
    return java.util.Collections.unmodifiableMap(blocksThisEpoch);
  }

  /** Blocks pool {@code poolIdHex} made in the previous epoch (the reward calc input). */
  public long blocksPrevEpochOf(String poolIdHex) {
    return blocksPrevEpoch.getOrDefault(poolIdHex, 0L);
  }

  /**
   * Apply an epoch-boundary reward update ({@code nesRu}, as {@link RewardsCalculator} computes
   * it), in the ledger's nesRu sign convention: the treasury <b>gains</b> {@code deltaTreasury} (a
   * positive inflow) and the reserves <b>lose</b> {@code deltaReserves} (a positive outflow — the
   * monetary expansion net of undistributed rewards); the fees pot is fully consumed into the
   * reward pot, so it resets to 0. Each credential's reward is credited. The pots are conserved:
   * {@code deltaReserves + fees == deltaTreasury + Σ rewards} (verified bit-exact against {@code
   * nesRu} in SnapshotLoaderIT / LedgerStateCrossCheckIT).
   */
  public void applyRewardUpdate(RewardsCalculator.Result update) {
    if (pots != null) {
      setPots(
          new Pots(
              pots.treasury() + update.deltaTreasury(),
              pots.reserves() - update.deltaReserves(),
              // sigma-7b: debit exactly what the update consumed (upstream deltaF = -feesSS,
              // applied as `fees += deltaF` -- IncrementalStake.hs:126). The residue is the fees
              // accrued during the epoch that just ended; zeroing here handed them to THIS
              // update's pot an epoch early and left nothing for the next one.
              pots.fees() - update.feesConsumed()));
    }
    // A credential that DE-registered between the go-snapshot freeze and this boundary has no
    // reward account to credit — cardano-ledger's applyRUpd folds its reward into the treasury
    // (deltaT), not into the (absent) account (a delegator deregistering mid-epoch is common).
    // Crediting it unconditionally drifts treasury low vs the node and leaves a phantom balance
    // that would resurrect on re-registration. Route registered-else-treasury, exactly as
    // reapRetiredPools does for the POOLREAP deposit refund. Conservation still holds:
    // deltaReserves + fees == deltaTreasury + Σ rewards regardless of routing, so the amount
    // that would have gone to an absent account now lands in the treasury instead of vanishing.
    rewardCreditTapPaused = true; // the update's own map is the record of these (D12)
    try {
      for (Map.Entry<Credential, Long> e : update.rewards().entrySet()) {
        creditRewardOrTreasury(e.getKey(), e.getValue());
      }
    } finally {
      rewardCreditTapPaused = false;
    }
  }

  /**
   * Credit {@code amount} to {@code c}'s reward balance if it is a registered stake credential;
   * otherwise route it to the treasury (unclaimed) when the pots are tracked, or drop it when they
   * are not. This is the registered-else-treasury branch cardano-ledger applies to rewards and
   * removed-gov-action / retired-pool deposits (applyRUpd, Epoch.hs {@code
   * returnProposalDepositsUMap}, PoolReap.hs) — shared by {@link #applyRewardUpdate} and both
   * proposal-deposit return paths ({@link #refundExpiredProposalDeposits}, {@link
   * #returnEnactedProposalDeposits}) so they cannot diverge; mirrors {@link #reapRetiredPools}.
   */
  private void creditRewardOrTreasury(Credential c, long amount) {
    if (registeredStake.contains(c)) {
      mergeReward(c, amount); // still registered → the credential's σ reward half
    } else if (pots != null) {
      setPots(new Pots(pots.treasury() + amount, pots.reserves(), pots.fees())); // unclaimed
    }
    // else: pots not tracked → the unclaimed amount is dropped (matches reapRetiredPools).
  }

  /** The pots (treasury/reserves/fees), or empty if not seeded. */
  public Optional<Pots> pots() {
    return Optional.ofNullable(pots);
  }

  /** The reward balance of {@code stakeCredential} (the non-UTxO half of its active stake). */
  public long rewardBalanceOf(Credential stakeCredential) {
    return rewardBalances.getOrDefault(stakeCredential, 0L);
  }

  // ---------------------------------------------------------------------------------------------
  // RewardAccountView — the live "accounts" resolver the withdrawal rule validates against (#204).
  // Backed by the same journaled registeredStake / rewardBalances the rest of this class maintains,
  // so a reorg that rewinds those maps rewinds what the validator sees, with no extra bookkeeping.
  //
  // THREADING: these are plain reads of this class's mutable maps and carry its confinement
  // contract — they are atomic only with respect to a caller that holds the same exclusive access
  // as the writer. Production must NOT hand a raw LedgerState to the multi-threaded mempool; the
  // node wires LedgerStateTracker, which implements the same interface and resolves the batch under
  // its own monitor. Direct use here is for genuinely confined callers (the tracker itself, and
  // single-threaded fixtures).
  // ---------------------------------------------------------------------------------------------

  @Override
  public Accounts lookup(java.util.Collection<Credential> credentials) {
    java.util.Set<Credential> queried = new java.util.LinkedHashSet<>();
    Map<Credential, Long> resolved = new HashMap<>();
    for (Credential c : credentials) {
      if (c == null) {
        continue; // a malformed reward account has no credential to resolve; the rule reports it
      }
      queried.add(c);
      if (registeredStake.contains(c)) {
        resolved.put(c, rewardBalances.getOrDefault(c, 0L));
      }
    }
    return new Accounts(queried, resolved, accountsVersion);
  }

  /**
   * Reconstruct the requested reward accounts at an exact retained block point without executing
   * inverse closures or mutating the live ledger. Empty means {@code point} is outside the bounded
   * journal. Cost is O(k × requested/touched credentials), never a full account-state copy.
   */
  public Optional<Accounts> lookupAt(
      LedgerPoint point, java.util.Collection<Credential> credentials) {
    java.util.Set<Credential> queried = new java.util.LinkedHashSet<>(credentials);
    Map<Credential, AccountPrior> values = new HashMap<>();
    for (Credential credential : queried) {
      values.put(
          credential,
          new AccountPrior(
              registeredStake.contains(credential), rewardBalances.getOrDefault(credential, 0L)));
    }
    boolean found = false;
    for (java.util.Iterator<BlockUndo> it = history.descendingIterator(); it.hasNext(); ) {
      BlockUndo block = it.next();
      if (block.point.equals(point)) {
        found = true;
        break;
      }
      if (block.point.slot() <= point.slot()) {
        break;
      }
      for (Credential credential : queried) {
        AccountPrior prior = block.priorAccounts.get(credential);
        if (prior != null) {
          values.put(credential, prior);
        }
      }
    }
    if (!found && (historyFloor == null || !historyFloor.equals(point))) {
      // H2: an ORIGIN query against an ORIGIN journal anchor reads the genesis state. A
      // from-genesis boot seeds the anchor at ORIGIN (seedJournalAnchor) and eviction only ever
      // advances it to real block points, so this fires exactly while the journal still reaches
      // back to genesis — and snapshot boots, which never anchor ORIGIN, stay empty. Narrower
      // than honouring any anchor on purpose: an eviction-advanced anchor must keep reading
      // empty so the K-KPARAM/WS33 stale-pin protocol still observes eviction (see
      // journalRetainsIsFalseBeforeTheFirstCommitAndOnceEvicted). No typed-priors gate: the
      // first-touch priors this walk reads (priorAccounts, priorRegisteredPools,
      // priorDRepDeposits) are recorded for every frame regardless of typed priors — switching
      // them off only drops the typed overlays (dropPriors) — so the reconstruction works in the
      // default posture too. Pins stay impossible there: retainedPoints and pinAt still gate on
      // typed priors. Either witness suffices: the eviction floor or the genesis anchor.
      if (!LedgerPoint.ORIGIN.equals(point) || !LedgerPoint.ORIGIN.equals(journalAnchor)) {
        return Optional.empty();
      }
    }
    Map<Credential, Long> registeredBalances = new HashMap<>();
    values.forEach(
        (credential, value) -> {
          if (value.registered()) {
            registeredBalances.put(credential, value.balance());
          }
        });
    return Optional.of(new Accounts(queried, registeredBalances, accountsVersion));
  }

  /**
   * Exact validation-relevant cert state (stake-account and pool membership only) at a retained
   * point. Values are reconstructed from typed first-touch deltas; live state is never mutated.
   */
  public Optional<CertState> certStateAt(
      LedgerPoint point,
      java.util.Collection<Credential> credentials,
      java.util.Collection<String> poolIds) {
    Map<Credential, AccountPrior> accountValues = new HashMap<>();
    for (Credential credential : credentials) {
      accountValues.put(
          credential,
          new AccountPrior(
              registeredStake.contains(credential), rewardBalances.getOrDefault(credential, 0L)));
    }
    Map<String, Boolean> poolValues = new HashMap<>();
    for (String poolId : poolIds) {
      poolValues.put(poolId, registeredPools.containsKey(poolId));
    }
    Map<Credential, Optional<Long>> stakeValues = new HashMap<>();
    for (Credential credential : credentials) {
      stakeValues.put(credential, stakeDepositOf(credential));
    }
    Map<Credential, OptionalLong> drepValues = new HashMap<>();
    for (Credential credential : credentials) {
      drepValues.put(credential, drepDepositOf(credential));
    }
    boolean found = false;
    for (java.util.Iterator<BlockUndo> it = history.descendingIterator(); it.hasNext(); ) {
      BlockUndo block = it.next();
      if (block.point.equals(point)) {
        found = true;
        break;
      }
      if (block.point.slot() <= point.slot()) {
        break;
      }
      for (Credential credential : credentials) {
        AccountPrior prior = block.priorAccounts.get(credential);
        if (prior != null) {
          accountValues.put(credential, prior);
        }
      }
      for (String poolId : poolIds) {
        Boolean prior = block.priorRegisteredPools.get(poolId);
        if (prior != null) {
          poolValues.put(poolId, prior);
        }
      }
      for (Credential credential : credentials) {
        Optional<Long> stakePrior = block.priorStakeDeposits.get(credential);
        if (stakePrior != null) {
          stakeValues.put(credential, stakePrior);
        }
        OptionalLong prior = block.priorDRepDeposits.get(credential);
        if (prior != null) {
          drepValues.put(credential, prior);
        }
      }
    }
    if (!found && (historyFloor == null || !historyFloor.equals(point))) {
      // H2: as in lookupAt — an ORIGIN query against an ORIGIN journal anchor resolves to
      // the genesis cert state; eviction-advanced anchors keep reading empty for the stale-pin
      // protocol, and snapshot boots (which never anchor ORIGIN) stay empty. As in lookupAt, no
      // typed-priors gate: the first-touch priors are recorded for every frame regardless.
      // Either witness suffices: the eviction floor or the genesis anchor.
      if (!LedgerPoint.ORIGIN.equals(point) || !LedgerPoint.ORIGIN.equals(journalAnchor)) {
        return Optional.empty();
      }
    }
    Map<Credential, Long> stakeDepositsAtPoint = new HashMap<>();
    accountValues.forEach(
        (credential, value) -> {
          if (value.registered()) {
            stakeDepositsAtPoint.put(
                credential, stakeValues.get(credential).orElse(CertState.DEPOSIT_UNKNOWN));
          }
        });
    Map<String, Long> poolDepositsAtPoint = new HashMap<>();
    poolValues.forEach(
        (poolId, registered) -> {
          if (registered) {
            poolDepositsAtPoint.put(poolId, 0L);
          }
        });
    // Both stake and DRep amounts use first-touch priors for exact reconstruction.
    Map<Credential, Long> drepDepositsAtPoint = new HashMap<>();
    drepValues.forEach(
        (credential, deposit) -> deposit.ifPresent(d -> drepDepositsAtPoint.put(credential, d)));
    return Optional.of(
        new CertState(
            stakeDepositsAtPoint, Map.of(), poolDepositsAtPoint, drepDepositsAtPoint, Map.of()));
  }

  @Override
  public long accountsVersion() {
    return accountsVersion;
  }

  /**
   * The frozen inputs of one {@link #computeRewardUpdate} call, captured for background
   * precomputation (P2-A). Every field is immutable or copied at capture: the {@code go} snapshot
   * and its frozen parameters are never mutated in place (snapshot rotation replaces them), {@code
   * blocksPrevEpoch} is copied, and {@link Pots}/{@link RewardParams} are immutable records — so a
   * worker thread may run {@link RewardsCalculator#compute} on these while the fold thread keeps
   * folding. {@link #matches} names exactly when a captured set is still current: same epoch, same
   * frozen objects, same fee snapshot, same reserves (the only pot the formula reads), same reward
   * params, same per-pool block counts.
   */
  public record RewardComputeInputs(
      long epoch,
      StakeSnapshot go,
      Map<String, PoolParameters> poolParams,
      Map<String, Long> blocksPrevEpoch,
      Pots pots,
      long feePot,
      RewardParams rewardParams) {
    public boolean matches(RewardComputeInputs other) {
      return other != null
          && epoch == other.epoch
          && go == other.go
          && poolParams == other.poolParams
          && feePot == other.feePot
          && pots.reserves() == other.pots.reserves()
          && rewardParams.equals(other.rewardParams)
          && blocksPrevEpoch.equals(other.blocksPrevEpoch);
    }
  }

  /**
   * Capture the inputs {@link #computeRewardUpdate} would use right now, for background
   * precomputation. Empty when the reward calculation is inert (snapshots, pots or reward params
   * unseeded) or when the {@code go} snapshot carries no frozen parameters (a legacy genesis seed
   * or pre-v7 checkpoint where the live {@code poolParams} can mutate mid-epoch): such seeds fall
   * back cleanly to synchronous {@code computeRewardUpdate}.
   */
  public Optional<RewardComputeInputs> captureRewardComputeInputs() {
    if (snapshots == null || pots == null || rewardParams == null) {
      return Optional.empty();
    }
    Map<String, PoolParameters> frozenParams = snapshots.go().poolParams();
    if (frozenParams == null) {
      return Optional.empty();
    }
    return Optional.of(
        new RewardComputeInputs(
            snapshots.currentEpoch(),
            snapshots.go(),
            frozenParams,
            Map.copyOf(blocksPrevEpoch),
            pots,
            rewardFeeSnapshot,
            rewardParamsInForce(snapshots.currentEpoch() - 1)));
  }

  /**
   * Compute the epoch reward update from the maintained state, delegating to the (offline-verified)
   * {@link RewardsCalculator}: the {@code go} snapshot is the stake distribution AND the pool
   * parameters, and the live {@link #blocksPrevEpoch} the per-pool blocks made last epoch ({@code
   * nesBprev}), against the live pots and reward params. Empty unless the snapshots, pots and
   * reward params are all seeded.
   *
   * <p><b>L-PPFREEZE — the parameters come off the snapshot, not off the live map.</b> Upstream
   * destructures both out of one value ({@code SnapShot stake delegs poolParams = ssStakeGo ss}),
   * so the pledge gate, the leader/member split and the credited reward account are the ones frozen
   * two boundaries ago. Paying from the live {@link #poolParams} — which every followed
   * (re-)registration overwrites — credited a pool that changed its {@code rewardAccount} on the
   * WRONG credential, and a pool that changed its margin/cost/pledge/owners on the wrong split.
   * Reward balances are the non-UTxO half of the next frozen stake, so either error propagates into
   * σ and into leadership. A legacy {@code go} with no frozen parameters (a genesis seed, a pre-v7
   * checkpoint) falls back to the live map, which is exactly its pre-fix behaviour.
   */
  public Optional<RewardsCalculator.Result> computeRewardUpdate(
      long slotCoeffInverse, long epochLength, long maxSupply) {
    return computeRewardUpdate(
        slotCoeffInverse, epochLength, maxSupply, RewardsCalculator.FORGO_PREFILTER_MAJOR, null);
  }

  /**
   * {@link #computeRewardUpdate(long, long, long)} under the protocol major of the rewarded epoch
   * (upstream's {@code prevPParams}) and the stake credentials registered when the update's reward
   * pulser started, which the rules before protocol major 7 read ({@link
   * RewardsCalculator#compute(StakeSnapshot, Map, Map, Pots, long, RewardParams, long, long, long,
   * int, Set)}). This state keeps neither: a caller that folds such epochs supplies them.
   *
   * @param registeredAtPulserStart {@code null} when the caller did not see the pulser start
   */
  public Optional<RewardsCalculator.Result> computeRewardUpdate(
      long slotCoeffInverse,
      long epochLength,
      long maxSupply,
      int protocolMajor,
      Set<Credential> registeredAtPulserStart) {
    if (snapshots == null || pots == null || rewardParams == null) {
      return Optional.empty();
    }
    // L-RWPP: this update rewards the epoch before the operating one (blocksPrevEpoch), so it uses
    // the parameters in force during THAT epoch — upstream's prevPParams.
    RewardParams inForce = rewardParamsInForce(snapshots.currentEpoch() - 1);
    Map<String, PoolParameters> frozenParams = snapshots.go().poolParams();
    return Optional.of(
        RewardsCalculator.compute(
            snapshots.go(),
            frozenParams == null ? poolParams : frozenParams,
            blocksPrevEpoch,
            pots,
            rewardFeeSnapshot, // sigma-7b: the frozen ssFee, never the live pot
            inForce,
            slotCoeffInverse,
            epochLength,
            maxSupply,
            protocolMajor,
            registeredAtPulserStart));
  }

  /**
   * Cross an epoch boundary: freeze a new {@code mark} from the live state and rotate {@code go ←
   * set ← mark}. Requires {@link #seedSnapshots} first. Apply the epoch's reward update
   * <em>before</em> ticking ({@link #applyRewardUpdate}) so the frozen {@code mark} reflects the
   * credited rewards. The frozen {@code mark} governs leader election two epochs later. Supplies no
   * reward update: the reward-bearing overloads apply the supplied update before snapshot rotation.
   */
  public void tickEpoch() {
    tickEpoch(null);
  }

  /**
   * Cross an epoch boundary applying {@code rewardUpdate} first (may be {@code null} when no update
   * is available): credit rewards + move the pots, then freeze the new {@code mark} (now reflecting
   * the credited rewards) and rotate.
   *
   * <p>No enacted gov-action ids: equivalent to {@code tickEpoch(rewardUpdate, List.of())}. Under
   * {@link LeiosPrototype#W42} a caller that HAS enacted ids must pass them here rather than
   * returning them afterwards — see {@link #tickEpoch(RewardsCalculator.Result,
   * java.util.Collection)}.
   */
  public void tickEpoch(RewardsCalculator.Result rewardUpdate) {
    tickEpoch(rewardUpdate, List.of());
  }

  /**
   * Cross an epoch boundary, returning the deposits of the gov actions {@code enactedGovActionIds}
   * names in the position the network's {@linkplain LeiosPrototype generation} puts them.
   *
   * <h4>Two EPOCH rules, one method</h4>
   *
   * <p>The two magic-164 generations pin DIFFERENT cardano-ledger revisions, and the boundary order
   * is not the same in both:
   *
   * <ul>
   *   <li><b>{@link LeiosPrototype#NONE}</b> (cardano-ledger {@code 9edd1c664}) — Dijkstra reuses
   *       Conway's EPOCH ({@code Dijkstra/Era.hs:204}), whose {@code epochTransition} runs SNAP
   *       FIRST, on the untouched pre-boundary state ({@code Conway/Rules/Epoch.hs:289} hands SNAP
   *       {@code ledgerState0}), and POOLREAP / the deposit returns / the donation after it. The
   *       mark frozen at a boundary therefore EXCLUDES that boundary's own effects.
   *   <li><b>{@link LeiosPrototype#W42}</b> (cardano-ledger {@code 1587f21a}, kept by rc-2026w41
   *       {@code 505fa722}) — Dijkstra grows its OWN EPOCH ({@code Dijkstra/Era.hs:213-215}),
   *       ordered POOLREAP → enacted withdrawals → {@code returnProposalDeposits} → donation →
   *       HARDFORK → SNAP ({@code Dijkstra/Rules/Epoch.hs:169-236}; SNAP is handed {@code
   *       epochState2}, i.e. the post-everything state). The mark frozen at a boundary INCLUDES
   *       that boundary's effects.
   * </ul>
   *
   * <p>Conway itself is byte-identical between the two revisions, so this is Dijkstra-only and is
   * gated, never a global reorder. What moves is exactly the three effects bean actually applies at
   * a boundary and that SNAP reads: the POOLREAP deposit refund, the reaped pool's removal (its
   * delegators AND its entry in the frozen pool set), and the proposal-deposit returns (expiry and
   * enacted halves). {@link #applyRewardUpdate} and {@link #rotateBlocks} do NOT move — they are
   * NEWEPOCH-level and run before EPOCH under both revisions ({@code Conway/Rules/NewEpoch.hs
   * :168-187}) — and neither does the {@code ssFee} freeze, which is order-invariant (nothing
   * between POOLREAP and SNAP touches {@code utxosFees}).
   *
   * <p><b>Why the epoch arguments differ between the arms.</b> {@link StakeSnapshots#rotate}
   * increments {@code currentEpoch}, so "the epoch being entered" is {@code currentEpoch()} after
   * the rotate but {@code currentEpoch() + 1} before it, and "the epoch that just ended" is {@code
   * currentEpoch() - 1} after but {@code currentEpoch()} before. Both arms therefore reap at the
   * SAME entered epoch and expire against the SAME completed epoch; only the freeze moves. Getting
   * either argument wrong would reap pools, or return deposits, one whole epoch early — a worse σ
   * error than the one the reorder fixes.
   *
   * <p><b>Gate scope.</b> The upstream discriminator is the ERA (Dijkstra has its own EPOCH; Conway
   * does not). This overload has no era input and gates on {@code atLeast(W42)} alone, which is
   * exact only for a Leios boundary into a Dijkstra-era epoch. WS92: magic-164 (systemStart
   * 2026-09-07) is Conway for epochs 0-3 — its first Dijkstra block is block 4255, slot 86463 — so
   * the era term this note once anticipated is real: the consensus fold names the rule through
   * {@link #tickEpoch(RewardsCalculator.Result, Map, java.util.Collection, boolean)}. The
   * comparison is {@code atLeast(W42)}, so only the Leios generation takes this order: rc-2026w41
   * leaves Dijkstra's EPOCH order as it is (cardano-ledger {@code 505fa722} {@code
   * Dijkstra/Rules/Epoch.hs} differs from {@code d93c6546} only in where SNAP reads the pool
   * distribution, {@code :241}). A generation that reorders it must change this gate.
   *
   * @param rewardUpdate the epoch's reward update, or {@code null} when none is available
   * @param enactedGovActionIds the gov actions removed by ratification at this boundary; empty for
   *     every caller that is not the consensus σ path
   */
  public void tickEpoch(
      RewardsCalculator.Result rewardUpdate,
      java.util.Collection<Governance.GovActionId> enactedGovActionIds) {
    tickEpoch(rewardUpdate, Map.of(), enactedGovActionIds);
  }

  /**
   * As {@link #tickEpoch(RewardsCalculator.Result, java.util.Collection)}, with the treasury
   * withdrawals enacted at this boundary ({@link #applyEnactedWithdrawals}). Only the {@link
   * LeiosPrototype#W42} arm applies them here, between POOLREAP and the deposit returns, because
   * its SNAP follows ({@code Dijkstra/Rules/Epoch.hs:166-177,231-236}); under {@link
   * LeiosPrototype#NONE} the caller applies them after this tick, where Conway's rule has them
   * ({@code Conway/Rules/Epoch.hs:289-304}, after SNAP and POOLREAP).
   */
  public void tickEpoch(
      RewardsCalculator.Result rewardUpdate,
      Map<Credential, Long> enactedWithdrawals,
      java.util.Collection<Governance.GovActionId> enactedGovActionIds) {
    tickEpoch(
        rewardUpdate,
        enactedWithdrawals,
        enactedGovActionIds,
        leiosPrototype().atLeast(LeiosPrototype.W42));
  }

  /**
   * As {@link #tickEpoch(RewardsCalculator.Result, Map, java.util.Collection)}, with the EPOCH rule
   * named by the caller rather than inferred from the prototype generation alone (WS92). Upstream
   * the rule is the ERA's: a boundary into a Conway-era epoch runs Conway's EPOCH (SNAP first, on
   * the pre-boundary state, cardano-ledger {@code d93c6546} {@code Conway/Rules/Epoch.hs:290}, the
   * deposit returns after it at {@code :333}), a boundary into a Dijkstra-era epoch runs Dijkstra's
   * (returns at {@code Dijkstra/Rules/Epoch.hs:194-195}, SNAP last at {@code :233-239}). magic-164
   * is Conway for epochs 0-3 and Dijkstra from epoch 4, so a Leios network does carry Conway
   * boundaries; {@code LedgerStateTracker} knows the era of the block that crosses the boundary and
   * passes {@code dijkstraEpochRule = W42 && that block is a Dijkstra block}.
   *
   * @param dijkstraEpochRule {@code true} for Dijkstra's own EPOCH order (the W42 arm), {@code
   *     false} for Conway's (which also serves pre-W42 Dijkstra)
   */
  public void tickEpoch(
      RewardsCalculator.Result rewardUpdate,
      Map<Credential, Long> enactedWithdrawals,
      java.util.Collection<Governance.GovActionId> enactedGovActionIds,
      boolean dijkstraEpochRule) {
    tickEpoch(rewardUpdate, enactedWithdrawals, enactedGovActionIds, dijkstraEpochRule, null);
  }

  /**
   * As {@link #tickEpoch(RewardsCalculator.Result, Map, java.util.Collection, boolean)}, running
   * {@code afterRewardUpdate} between the reward update and the EPOCH rule: the place of the
   * pre-Conway MIR rule in NEWEPOCH ({@code applyRUpd}, then {@code MIR}, then {@code EPOCH},
   * cardano-ledger {@code a8202cd7f3} {@code Shelley/Rules/NewEpoch.hs:158-166}), so its credits
   * reach the mark the EPOCH rule's SNAP freezes. {@code null} runs nothing.
   */
  public void tickEpoch(
      RewardsCalculator.Result rewardUpdate,
      Map<Credential, Long> enactedWithdrawals,
      java.util.Collection<Governance.GovActionId> enactedGovActionIds,
      boolean dijkstraEpochRule,
      Runnable afterRewardUpdate) {
    if (snapshots == null) {
      throw new IllegalStateException("snapshots not seeded; cannot tick the epoch");
    }
    if (rewardUpdate != null) {
      applyRewardUpdate(rewardUpdate);
    }
    if (afterRewardUpdate != null) {
      afterRewardUpdate.run();
    }
    // L-RWPP: NEWEPOCH-level like the reward application — the update just applied was the last
    // one that could need parameters staged at or before the epoch that just ended.
    promoteStagedRewardParams(snapshots.currentEpoch() + 1);
    if (dijkstraEpochRule) {
      tickEpochW36(enactedWithdrawals, enactedGovActionIds);
    } else {
      tickEpochW35(enactedGovActionIds);
    }
  }

  /**
   * Conway's EPOCH order — SNAP first, on the untouched pre-boundary state, then POOLREAP, the
   * deposit returns and the donation ({@code Conway/Rules/Epoch.hs:289-359}, unchanged between
   * bean's pin {@code 9edd1c664} and {@code 1587f21a}). Correct for every Conway network and for
   * {@link LeiosPrototype#NONE} magic-164, where Dijkstra reuses this very rule.
   *
   * <p>Statement-for-statement what {@code tickEpoch} executed before the W36 arm existed, with the
   * enacted-deposit return appended in the exact state position {@code
   * LedgerStateTracker.advanceEpochTo} used to call it from (immediately after the tick returned).
   */
  private void tickEpochW35(java.util.Collection<Governance.GovActionId> enactedGovActionIds) {
    recordedRotate(freezeLiveSnapshot());
    // sigma-7b: freeze ssFee WITH the mark (upstream SNAP records `ssFee = utxosFees` right after
    // applyRUpd debited the pot, Snap.hs:96-102) -- the residue in the pot at this instant is
    // exactly the fees accrued during the epoch that just ended, and it is what the reward update
    // computed at the NEXT boundary may consume. Journaled: a reorg across this boundary restores
    // the prior snapshot bit-for-bit, like the stake snapshots themselves.
    freezeRewardFeeSnapshot();
    rotateBlocks(); // this epoch's block counts become nesBprev for the next reward calculation
    reapRetiredPools(
        snapshots.currentEpoch(), false); // POOLREAP: drop pools retiring at ≤ the new epoch
    // #158: return expired gov-action deposits to their return accounts (the EPOCH rule runs this
    // AFTER SNAP, so the credit lands in the NEXT mark — not the one just frozen above).
    //
    // BEAN-AR2-20260818-10: the COMPLETED epoch, not the entering one. Upstream compares against
    // `reCurrentEpoch`, which is one behind the epoch being entered: the RATIFY inputs come from a
    // pulser created by `setFreshDRepPulsingState eNo` at the boundary INTO eNo (Conway/Rules/
    // Epoch.hs:372, `dpCurrentEpoch = epochNo`) and consumed at the NEXT boundary, where it
    // supplies
    // `reCurrentEpoch = dpCurrentEpoch` (DRepPulser.hs:404). Passing the entering epoch expired
    // every action, and returned every deposit, exactly one boundary early.
    refundExpiredProposalDeposits(snapshots.currentEpoch() - 1);
    // A-MED-17a: the EPOCH rule moves the epoch's accrued treasury donations into the treasury at
    // the same point (casTreasury <>~ utxosDonation; utxosDonation := 0).
    transferPendingTreasuryDonation();
    // #31: the enacted half of returnProposalDeposits. Under Conway's order it lands after SNAP
    // like the expiry half, so it reaches the NEXT mark — the exact position the tracker called it
    // from before this overload absorbed the call. Empty for every caller but the consensus path.
    returnEnactedProposalDeposits(enactedGovActionIds);
  }

  /**
   * Dijkstra's OWN EPOCH order at cardano-ledger {@code 1587f21a} — POOLREAP, enacted withdrawals,
   * {@code returnProposalDeposits}, the donation, HARDFORK, and only THEN SNAP ({@code
   * Dijkstra/Rules/Epoch.hs:169-236}). The mark frozen here includes every effect of the boundary
   * that froze it.
   *
   * <p>Step-for-step against {@code epochTransition}:
   *
   * <ol>
   *   <li>{@code :169} POOLREAP — {@link #reapRetiredPools}, <b>pre-rotate</b>, so the epoch being
   *       entered is {@code currentEpoch() + 1}.
   *   <li>{@code :179} {@code applyEnactedWithdrawals} — {@link #applyEnactedWithdrawals} with the
   *       withdrawals the caller supplies (WS58).
   *   <li>{@code :195} {@code returnProposalDeposits} over {@code allRemovedGovActions} — bean
   *       keeps the two halves apart: the enacted ids the caller supplies, then the expiry pass
   *       against the <b>completed</b> epoch, which pre-rotate is {@code currentEpoch()}. Enacted
   *       first so a doubly-qualifying action is consumed once (both paths drop the tracked entry).
   *   <li>{@code :213} the donation transfer — pots only, so it commutes with the freeze; kept here
   *       for one-to-one correspondence with the rule.
   *   <li>{@code :231} HARDFORK — bean has no EPOCH-level era migration in this class.
   *   <li>{@code :234} SNAP — {@link #freezeLiveSnapshot} + {@link #recordedRotate}, now reading
   *       post-reap, post-return state.
   *   <li>W49 only (cardano-ledger {@code 7e72138b4}, #6310): POOLUPDATE after SNAP — {@link
   *       #updatePoolsAfterSnap}; POOLREAP above then activates the retiring pools' staged rows
   *       only.
   * </ol>
   *
   * <p>Undo safety under the new order: every closure these steps record restores an ABSOLUTE prior
   * value captured at its own execution ({@code mergeReward}, {@code setPots}, {@code
   * recordedRotate}, and {@code reapRetiredPools}' per-map puts), and the journal replays in
   * reverse recording order — so permuting the forward steps cannot corrupt a rollback across the
   * boundary.
   */
  private void tickEpochW36(
      Map<Credential, Long> enactedWithdrawals,
      java.util.Collection<Governance.GovActionId> enactedGovActionIds) {
    // Epoch.hs:169 — POOLREAP. PRE-rotate: rotate() is what increments currentEpoch, so the epoch
    // being entered is currentEpoch() + 1 here, where the W35 arm (post-rotate) reads it straight
    // off currentEpoch(). Both arms reap at the same entered epoch; only the freeze moved.
    reapRetiredPools(snapshots.currentEpoch() + 1, true);
    // Epoch.hs:176-177 — applyEnactedWithdrawals (WS58), before the returns and before SNAP.
    applyEnactedWithdrawals(enactedWithdrawals);
    // Epoch.hs:195 — returnProposalDeposits, enacted half then expiry half.
    returnEnactedProposalDeposits(enactedGovActionIds);
    // PRE-rotate the COMPLETED epoch is currentEpoch() (post-rotate it is currentEpoch() - 1) —
    // the same epoch number either way. See BEAN-AR2-20260818-10 in the W35 arm for why the
    // completed epoch, and not the entering one, is what upstream's expiry compares against.
    refundExpiredProposalDeposits(snapshots.currentEpoch());
    // Epoch.hs:213 — utxosDonation folded into the treasury. Stake-neutral (the freeze reads
    // neither the pots nor the pending field), so this is placed for readability, not for effect.
    transferPendingTreasuryDonation();
    // Epoch.hs:234 — SNAP, last. The mark now carries the refunded pool deposit, the returned
    // proposal deposits, and NEITHER the reaped pool nor its orphaned delegators.
    recordedRotate(freezeLiveSnapshot());
    // ssFee is order-invariant: POOLREAP touches only utxosDeposited and the EPOCH body only the
    // donation/deposit pots, so the fee residue is identical under both arms. It stays with the
    // rotate, as in the W35 arm.
    freezeRewardFeeSnapshot();
    rotateBlocks(); // NEWEPOCH-level; order-invariant (nothing above reads the block counts)
    // Epoch.hs (7e72138b4): POOLUPDATE, after SNAP and HARDFORK. The mark above was frozen before
    // the staged re-registrations took effect; they take effect now and reach the NEXT mark.
    // currentEpoch() is the entered epoch after the rotate.
    if (leiosPrototype().atLeast(LeiosPrototype.W49)) {
      updatePoolsAfterSnap(snapshots.currentEpoch());
    }
  }

  /**
   * Freeze {@code ssFee} with the mark — see the call sites. Journaled, so a reorg across the
   * boundary restores the prior snapshot bit-for-bit, like the stake snapshots themselves.
   */
  private void freezeRewardFeeSnapshot() {
    long priorFeeSnapshot = rewardFeeSnapshot;
    noteScalar(Scalar.REWARD_FEE_SNAPSHOT);
    recordUndo(() -> rewardFeeSnapshot = priorFeeSnapshot);
    rewardFeeSnapshot = pots == null ? 0 : pots.fees();
  }

  /**
   * #158 — return the deposits of gov actions that have expired to their return accounts' reward
   * balances, and drop them from tracking. Called from {@link #tickEpoch}: under {@link
   * LeiosPrototype#NONE} after SNAP, so the return is reflected in the next frozen mark and never
   * the one frozen at this same boundary; under {@link LeiosPrototype#W42} before it, so it IS in
   * this boundary's own mark. Reversible either way.
   *
   * <p><b>{@code completedEpoch} is the epoch that just ENDED, not the one being entered</b>
   * (BEAN-AR2-20260818-10). Upstream's rule is {@code gasExpiresAfter < reCurrentEpoch} ({@code
   * Conway/Rules/Ratify.hs:357}), and {@code reCurrentEpoch} lags the entering epoch by one — see
   * the citation at the call site. Upstream's own end-to-end test pins both directions: with {@code
   * govActionLifetime = 4} a proposal submitted in epoch P is still present after {@code
   * passNEpochs 5} and gone only after one more ({@code Imp/EpochSpec.hs}, "Proposals survive
   * multiple epochs without any activity", whose comment reads {@code -- + 2 epochs to pass to get
   * the desired effect}). Removal is therefore at P + lifetime + 2, and bean previously did it at P
   * + lifetime + 1 — returning real deposits an epoch early, which moves σ.
   */
  private void refundExpiredProposalDeposits(long completedEpoch) {
    if (proposalDeposits.isEmpty()) {
      return;
    }
    List<Governance.GovActionId> expired = new ArrayList<>();
    for (Map.Entry<Governance.GovActionId, ProposalDeposit> e : proposalDeposits.entrySet()) {
      if (completedEpoch > e.getValue().expiresAfter()) {
        expired.add(e.getKey());
      }
    }
    for (Governance.GovActionId id : expired) {
      ProposalDeposit pd = proposalDeposits.get(id);
      noteKey(JField.PROPOSAL_DEPOSITS, id);
      recordUndo(() -> proposalDeposits.put(id, pd)); // reversible: re-table on rollback
      proposalDeposits.remove(id);
      // Return to the credential's reward half of σ if still registered, else to the treasury —
      // Epoch.hs returnProposalDepositsUMap unions the deposit only onto the registered-accounts
      // RewDepUView, so a deregistered return account receives no spendable reward.
      creditRewardOrTreasury(pd.returnCredential(), pd.deposit());
    }
  }

  /**
   * #31 (enacted-action return timing): return the deposits of gov actions <b>enacted</b> this
   * boundary to their return accounts' reward balances, and drop them from tracking. cardano-ledger
   * returns a removed action's deposit when it is <em>enacted</em>, not only when it expires;
   * without this an enacted action's deposit would instead return late, at its {@code expiresAfter}
   * epoch, via {@link #refundExpiredProposalDeposits}. Removing it here makes the two paths
   * mutually exclusive — <b>no double-return</b>. Like the expiry path it is ordered by the
   * network's generation: after SNAP under {@link LeiosPrototype#NONE} (the credit lands in the
   * next mark), before it under {@link LeiosPrototype#W42} (the credit is in this boundary's own
   * mark). Reversible. A non-tracked id (already returned, or never seeded/folded) is a no-op. The
   * same consumption is what stops a later expiry scan from paying an id this call already
   * returned, including a sibling removed because a competitor enacted.
   *
   * @param enactedIds gov-action ids removed by ratification this boundary: the enacted ids and,
   *     when the caller knows them, the siblings and descendants removed because of that enactment
   *     ({@code removedDueToEnactment}). A non-tracked id is a no-op, so listing an id twice does
   *     not pay it twice
   */
  public void returnEnactedProposalDeposits(
      java.util.Collection<Governance.GovActionId> enactedIds) {
    for (Governance.GovActionId id : enactedIds) {
      ProposalDeposit pd = proposalDeposits.get(id);
      if (pd == null) {
        continue; // not tracked (already returned, or never seeded/folded) — nothing to return
      }
      noteKey(JField.PROPOSAL_DEPOSITS, id);
      recordUndo(() -> proposalDeposits.put(id, pd)); // reversible: re-table on rollback
      proposalDeposits.remove(id);
      // Same registered-else-treasury routing as the expiry path (creditRewardOrTreasury): an
      // enacted action's deposit credits its return account's reward half only if still registered.
      creditRewardOrTreasury(pd.returnCredential(), pd.deposit());
    }
  }

  /**
   * BEAN-AR-20260818-26 — apply an ENACTED {@code TreasuryWithdrawals}: debit the treasury by the
   * total and route each withdrawal to its reward account.
   *
   * <p>bean tracked neither half. {@code RatifyLoop} treats the action as inert (it changes no
   * served pparam) and no boundary code touched {@link Pots#treasury} or the targets' reward
   * balances, so the tracked treasury overstated by every enacted withdrawal, permanently, and the
   * withdrawn ADA never reached anyone.
   *
   * <p>Upstream at bean's pinned rev {@code 9edd1c66} ({@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Enact.hs:97-103}):
   *
   * <pre>
   * TreasuryWithdrawals wdrls _ ->
   *   let wdrlsAmount = fold wdrls
   *       wdrlsNoNetworkId = Map.mapKeys (^. accountAddressCredentialL) wdrls
   *    in st { ensWithdrawals = Map.unionWith (&lt;&gt;) wdrlsNoNetworkId $ ensWithdrawals st
   *          , ensTreasury = ensTreasury st &lt;-&gt; wdrlsAmount }
   * </pre>
   *
   * <p>So the treasury is debited by the TOTAL, and the withdrawals are keyed by the account's
   * CREDENTIAL with the network id stripped — which is what {@code
   * Addresses.rewardAccountCredential} produces. Upstream accumulates them for payout rather than
   * crediting inline; both happen within the same boundary sequence, so the end state is the same
   * and this applies them directly, the way {@link #returnEnactedProposalDeposits} already applies
   * an enacted deposit return.
   *
   * <p>HC42: the payout itself is {@link #applyEnactedWithdrawals}, the one EPOCH rule both orders
   * share: a registered target is paid and the treasury is debited by exactly what was paid; an
   * unregistered target's coin never leaves the treasury (ADA stays conserved in bean's own books);
   * a treasury that has drifted below the payout floors and logs, or fails under {@link
   * #setStrictTreasury strict}. A coin or per-account sum beyond {@code long} range fails closed
   * ({@link #mergeEnactedWithdrawals}).
   *
   * <p>Reversible: the pots write and each reward credit record their inverse, so a reorg across
   * the boundary restores both.
   */
  public void applyEnactedTreasuryWithdrawals(List<byte[]> rewardAccounts, List<Long> coins) {
    if (rewardAccounts == null || coins == null || rewardAccounts.size() != coins.size()) {
      return; // structurally absent or malformed: nothing enacted, nothing to move
    }
    // HC42: one rule with the Dijkstra-order path. Upstream has a single applyEnactedWithdrawals
    // (Conway/Rules/Epoch.hs:213-246): it debits only what it pays to registered accounts, and it
    // honours this ledger's strictTreasury posture like that path does. The old total-first debit
    // threw on any drift (even for unclaimed targets) and silently skipped a total above 2^63.
    java.util.Map<Credential, Long> byCredential = new java.util.LinkedHashMap<>();
    mergeEnactedWithdrawals(byCredential, rewardAccounts, coins);
    applyEnactedWithdrawals(byCredential);
  }

  /**
   * Add one enacted {@code TreasuryWithdrawals}' targets into {@code into}, keyed by the account's
   * credential with the network id stripped (upstream's {@code ensWithdrawals}, {@code
   * Enact.hs:97-103}: {@code Map.unionWith (<>)} over the actions enacted at a boundary).
   *
   * <p>Fails closed, before the caller touches any ledger state, on a coin that reads negative (a
   * Word64 at or above {@code 2^63}) or a per-credential sum that leaves {@code long} range: RATIFY
   * bounds every enacted withdrawal by the treasury ({@code Ratify.hs:292-295}), so neither can
   * come from a ratified action.
   *
   * <p>A reward account that does not name a credential (wrong length or header) fails closed the
   * same way (HC43).
   *
   * @throws IllegalStateException on such a coin or account
   * @throws ArithmeticException on such a sum
   */
  public static void mergeEnactedWithdrawals(
      java.util.Map<Credential, Long> into, List<byte[]> rewardAccounts, List<Long> coins) {
    for (int i = 0; i < rewardAccounts.size(); i++) {
      long coin = coins.get(i) == null ? 0L : coins.get(i);
      if (coin < 0) {
        throw new IllegalStateException(
            "enacted treasury withdrawal of "
                + Long.toUnsignedString(coin)
                + " lovelace is beyond any treasury: RATIFY could not have enacted it");
      }
      Credential c = Addresses.rewardAccountCredential(rewardAccounts.get(i));
      if (c == null) {
        // HC43: upstream's keys are decoded RewardAccounts (Enact.hs:97-103) and cannot be
        // malformed. A null key used to be merged and then skipped as "unclaimed", stranding the
        // coin in the treasury with no signal: this state is not the chain's.
        byte[] account = rewardAccounts.get(i);
        throw new IllegalStateException(
            "enacted treasury withdrawal to a malformed reward account "
                + (account == null ? "null" : HEX.formatHex(account))
                + ": no ratified action names one");
      }
      into.merge(c, coin, Math::addExact); // a wrapped sum would credit the wrong amount
    }
  }

  /**
   * WS58: EPOCH's {@code applyEnactedWithdrawals} (cardano-ledger {@code a8202cd7f3}, {@code
   * Conway/Rules/Epoch.hs:213-246}; Dijkstra {@code Epoch.hs:176-177} runs the same function): each
   * enacted withdrawal whose account is registered is added to that account's balance, and the
   * treasury is debited by exactly what was added. A withdrawal to an unregistered account stays in
   * the treasury ("{@code unclaimed} withdrawals remain in the treasury", {@code :234}).
   *
   * <p>{@code withdrawals} is upstream's {@code ensWithdrawals}: keyed by credential (the network
   * id stripped, {@code Enact.hs:97-103}), each amount the sum over every TreasuryWithdrawals
   * action enacted at this boundary. Before this, the live σ never applied an enacted withdrawal:
   * the account's balance stayed short by it, so the account's later full withdrawal failed σ's
   * drain rule ({@code IncompleteWithdrawals}), and the treasury stayed high.
   *
   * <p>Journaled on the open block frame. RATIFY only enacts withdrawals that fit the treasury it
   * was handed, which is this treasury at the previous boundary, and the treasury does not shrink
   * between boundaries otherwise, so the debit cannot exceed it; if σ's treasury has drifted below
   * it anyway the treasury is floored at 0 and the drift is logged, unless {@link
   * #setStrictTreasury strict}, which fails instead.
   */
  public void applyEnactedWithdrawals(Map<Credential, Long> withdrawals) {
    if (withdrawals == null || withdrawals.isEmpty()) {
      return;
    }
    long credited = 0;
    for (Map.Entry<Credential, Long> e : withdrawals.entrySet()) {
      long coin = e.getValue() == null ? 0L : e.getValue();
      if (coin <= 0 || e.getKey() == null || !registeredStake.contains(e.getKey())) {
        continue; // unclaimed: it never left the treasury
      }
      mergeReward(e.getKey(), coin);
      credited = Math.addExact(credited, coin);
    }
    if (credited == 0 || pots == null) {
      return;
    }
    long treasury = pots.treasury() - credited;
    if (treasury < 0 && strictTreasury) {
      throw new IllegalStateException(
          "enacted treasury withdrawals of "
              + credited
              + " exceed the treasury "
              + pots.treasury()
              + ": the accounting state has diverged from the chain, and upstream never floors");
    }
    if (treasury < 0) {
      LOG.log(
          System.Logger.Level.WARNING,
          "WS58: enacted treasury withdrawals of "
              + credited
              + " exceed σ's treasury "
              + pots.treasury()
              + "; σ's treasury has drifted from the network's, floored at 0");
      treasury = 0;
    }
    setPots(new Pots(treasury, pots.reserves(), pots.fees()));
  }

  /** Roll the per-pool block counts at the boundary: {@code nesBprev ← nesBcur; nesBcur ← {}}. */
  private void rotateBlocks() {
    Map<String, Long> priorPrev = new HashMap<>(blocksPrevEpoch);
    Map<String, Long> priorThis = new HashMap<>(blocksThisEpoch);
    noteWhole(JField.BLOCKS_PREV_EPOCH);
    noteWhole(JField.BLOCKS_THIS_EPOCH);
    recordUndo(
        () -> {
          blocksPrevEpoch.clear();
          blocksPrevEpoch.putAll(priorPrev);
          blocksThisEpoch.clear();
          blocksThisEpoch.putAll(priorThis);
        });
    blocksPrevEpoch.clear();
    blocksPrevEpoch.putAll(blocksThisEpoch);
    blocksThisEpoch.clear();
  }

  private void recordedRotate(StakeSnapshot newMark) {
    StakeSnapshot priorMark = snapshots.mark();
    StakeSnapshot priorSet = snapshots.set();
    StakeSnapshot priorGo = snapshots.go();
    long priorEpoch = snapshots.currentEpoch();
    noteScalar(Scalar.SNAPSHOTS);
    recordUndo(() -> snapshots.restore(priorMark, priorSet, priorGo, priorEpoch));
    snapshots.rotate(newMark);
  }

  /**
   * #156 diagnostic: break down each self-frozen mark's total into its components. Off by default,
   * on its own property — it used to share {@code cardano.bean.header.diag} with the header
   * rejection diagnostics, so flipping that flag spammed the freeze log (P6).
   */
  public static final String FREEZE_DIAG_PROPERTY = "cardano.bean.ledger.freeze.diag";

  /** Whether {@link #FREEZE_DIAG_PROPERTY} opts the freeze-component diagnostic in (P6). */
  static boolean freezeDiagEnabled() {
    return Boolean.getBoolean(FREEZE_DIAG_PROPERTY);
  }

  /**
   * #162: dump each registered pool's frozen σ at every mark, for the reward-exactness oracle
   * cross-check (vs cardano-node {@code query stake-snapshot} / Koios per-pool active_stake). Off
   * by default + separate from {@link #freezeDiagEnabled()} (verbose: one line per pool per
   * boundary). Reads {@code cardano.bean.freeze.perpool}, live on magic-164 — untouched by P6.
   */
  private static final boolean PERPOOL_DIAG = Boolean.getBoolean("cardano.bean.freeze.perpool");

  /**
   * Freeze the live delegated stake into a {@link StakeSnapshot}: every delegating credential's
   * pool and its current <b>active</b> stake — UTxO-controlled lovelace plus its reward balance
   * (the two halves the bootstrap snapshot's stake folds together).
   */
  private StakeSnapshot freezeLiveSnapshot() {
    CredentialLongMap frozenStake = new CredentialLongMap(delegations.size());
    Map<Credential, byte[]> frozenDelegations = new HashMap<>(delegations.size());
    long sumUtxo = 0;
    long sumReward = 0; // #156: localise which component of the σ total drifts (10× across folds)
    for (Map.Entry<Credential, byte[]> d : delegations.entrySet()) {
      Credential c = stake.canonicalCredential(d.getKey());
      long u = stake.stakeOf(c);
      long r = rewardBalances.getOrDefault(c, 0L);
      frozenStake.put(c, u + r);
      frozenDelegations.put(c, d.getValue());
      sumUtxo += u;
      sumReward += r;
    }
    // LED13-2: pre-Conway pointer-address coin resolves through the registration pointers
    // (resolveShelleyInstantStake, Stake.hs:158-172): a pointer whose credential is registered
    // and delegated stakes its coin for that credential. Inert unless pointerStakeActive.
    if (pointerStakeActive) {
      for (Map.Entry<Addresses.StakePointer, Long> e : stake.byPointer().entrySet()) {
        Credential cred = stakePointers.get(e.getKey());
        if (cred != null && registeredStake.contains(cred) && delegations.containsKey(cred)) {
          frozenStake.add(stake.canonicalCredential(cred), e.getValue());
          sumUtxo += e.getValue();
        }
      }
    }
    if (freezeDiagEnabled()) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "[freeze-diag] mark for epoch %d: delegations=%d ΣutxoStake=%d Σrewards=%d"
                  + " total=%d",
              (snapshots == null ? -1 : snapshots.currentEpoch() + 1),
              delegations.size(),
              sumUtxo,
              sumReward,
              sumUtxo + sumReward));
    }
    // #162: per-pool σ dump for the reward-exactness oracle cross-check — diff each registered
    // pool's frozen σ against Koios pool_history.active_stake / cardano-node `query stake-snapshot`
    // to localise the reward drift to specific pools. Separate flag (off by default; verbose). Only
    // registered pools, matching StakeSnapshots.distributionOf's filter.
    if (PERPOOL_DIAG) {
      // UNFILTERED (sigma-7 oracle diff): every delegation target, whether or not bean holds a
      // VRF-keyed registration for it — the upstream ssTotalActiveStake sums them all, and a pool
      // missing from bean's registered set is exactly the signal the diff exists to expose. The
      // [reg]/[UNREG] marker says which side of the filter each pool sits on.
      Map<String, Long> perPool = new HashMap<>();
      long totalAll = 0;
      for (Map.Entry<Credential, byte[]> d : frozenDelegations.entrySet()) {
        String poolId = HEX.formatHex(d.getValue());
        long st = frozenStake.getOrDefault(d.getKey(), 0L);
        perPool.merge(poolId, st, Long::sum);
        totalAll += st;
      }
      long epoch = snapshots == null ? -1 : snapshots.currentEpoch() + 1;
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "[freeze-total] epoch %d totalActive=%d pools=%d", epoch, totalAll, perPool.size()));
      perPool.entrySet().stream()
          .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
          .forEach(
              e ->
                  LOG.log(
                      System.Logger.Level.WARNING,
                      String.format(
                          "[freeze-perpool] epoch %d pool %s σ=%d %s",
                          epoch,
                          e.getKey(),
                          e.getValue(),
                          registeredPools.containsKey(e.getKey()) ? "[reg]" : "[UNREG]")));
    }
    // WP12: freeze the pool set (pool id → VRF) WITH the stake — cardano-ledger's per-snapshot
    // ssStakePoolsSnapShot. nesPd (and thus the Leios committee) filters by THIS set, never by the
    // live registration map: a pool retiring after this freeze keeps its entry for the epochs this
    // snapshot governs.
    //
    // L-PPFREEZE: the pool PARAMETERS freeze with it — cardano-ledger's ssPoolParams, SNAP's
    // snapshot of psStakePools. The reward calculation two boundaries later pays from THESE, so a
    // pool that re-registers in between (new rewardAccount / margin / cost / pledge / owners) is
    // still paid under the parameters in force at this instant. The source is the CURRENT
    // registration state (currentPoolParams), exactly as the frozen pool set above is
    // registeredPools — not the reward-state map, which is itself a frozen row.
    return new StakeSnapshot(
        frozenStake.asMapView(),
        frozenDelegations,
        Map.copyOf(registeredPools),
        Map.copyOf(currentPoolParams));
  }

  /** The epoch this state operates in, or {@code -1} if the snapshots have not been seeded. */
  public long currentEpoch() {
    return snapshots == null ? -1 : snapshots.currentEpoch();
  }

  /**
   * The stake-pool distribution governing leader election in {@code epoch} — the aggregate of a
   * frozen stake snapshot, with each pool's VRF key from the snapshot's frozen pool set (or the
   * registered-pool map for legacy snapshots without frozen {@code poolVrfs}). Answers three
   * epochs:
   *
   * <ul>
   *   <li>{@code currentEpoch - 1} → the {@code go} snapshot (previous epoch's leadership
   *       distribution, rotated from {@code set} at the last boundary — needed when a peer rolls
   *       back into {@code currentEpoch - 1} or replays a late header from it after {@code
   *       tickEpoch} has already rotated {@code snapshots}), provided {@code go} carries its own
   *       frozen {@code poolVrfs} ({@code go.poolVrfs() != null}, W4-S302-2; a legacy {@code go}
   *       without frozen VRF keys returns {@link Optional#empty()} rather than binding to today's
   *       live {@code registeredPools});
   *   <li>{@code currentEpoch} → the {@code set} snapshot (this epoch's leadership distribution);
   *   <li>{@code currentEpoch + 1} → the {@code mark} snapshot. The boundary rotation is {@code set
   *       ← mark}, so the current {@code mark} <em>is</em> next epoch's {@code set}, i.e. next
   *       epoch's leadership distribution, already frozen. This lets a header validator that sees
   *       the first header of {@code currentEpoch + 1} <em>before</em> this tracker applies that
   *       epoch's first block (the header-check-before-block-apply order) still get the correct σ —
   *       closing the one-block gap at the boundary.
   * </ul>
   *
   * Empty for any other epoch, so a consumer falls back to its prior behaviour ({@link
   * PoolDistributionSource}) — including before the snapshots are seeded, or for an epoch outside
   * the {@code [currentEpoch - 1, currentEpoch + 1]} window.
   */
  public Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
    if (snapshots == null) {
      return Optional.empty();
    }
    long current = snapshots.currentEpoch();
    final StakeSnapshot snap;
    final CachedDistribution cached;
    if (epoch == current - 1) {
      StakeSnapshot go = snapshots.go();
      if (go == null || go.poolVrfs() == null) {
        return Optional.empty();
      }
      snap = go;
      cached = cachedGoDistribution;
    } else if (epoch == current) {
      snap = snapshots.set();
      cached = cachedSetDistribution;
    } else if (epoch == current + 1) {
      snap = snapshots.mark();
      cached = cachedMarkDistribution;
    } else {
      return Optional.empty();
    }
    if (snap == null) {
      return Optional.empty();
    }
    long version = snap.poolVrfs() != null ? 0L : registeredPoolsVersion;
    if (cached != null && cached.snapshot() == snap && cached.poolsVersion() == version) {
      return Optional.of(cached.distribution());
    }
    PoolDistribution computed = StakeSnapshots.distributionOf(snap, registeredPools);
    CachedDistribution fresh = new CachedDistribution(snap, version, computed);
    if (epoch == current - 1) {
      cachedGoDistribution = fresh;
    } else if (epoch == current) {
      cachedSetDistribution = fresh;
    } else {
      cachedMarkDistribution = fresh;
    }
    return Optional.of(computed);
  }

  /**
   * The Leios committee's <b>candidate</b> distribution governing {@code epoch} (L-CERT-SEATS) —
   * same two epochs as {@link #poolDistributionForEpoch} ({@code set} for {@code currentEpoch},
   * {@code mark} for {@code currentEpoch + 1}), but EVERY pool registered at the governing
   * snapshot's freeze instant, zero delegators and zero stake included — cardano-ledger {@code
   * d93c6546}'s {@code leiosCandidates (ssStakePoolsSnapShot ...)}, which carries no {@code
   * spssNumDelegators} filter unlike {@code calculatePoolDistr'} (the source of {@code
   * poolDistributionForEpoch}/{@code nesPd}; {@code
   * State/SnapShots.hs:506-516,600-605,619-631,654}). From {@link LeiosPrototype#V12_0} (and for an
   * unarmed {@code NONE} 12.0.0 follower) the candidate set is instead the {@code PoolDistr} itself
   * — cardano-ledger #6381 projects {@code leiosCandidates} from {@code calculatePoolDistr}, so a
   * pool with no delegator is not a candidate at all; see {@link
   * LeiosPrototype#selectsLeiosCommitteeFromPoolDistr()}. The one source both the certificate verifier
   * and the producer's vote committee must build from ({@link
   * com.zw3rk.bean.ledger.conway.StakeSnapshots#leiosCandidateDistributionOf}) — fixing it here
   * fixes both call sites.
   */
  public Optional<PoolDistribution> leiosCommitteeDistributionForEpoch(long epoch) {
    if (snapshots == null) {
      return Optional.empty();
    }
    long current = snapshots.currentEpoch();
    final StakeSnapshot snap;
    final boolean isSet;
    if (epoch == current) {
      snap = snapshots.set();
      isSet = true;
    } else if (epoch == current + 1) {
      snap = snapshots.mark();
      isSet = false;
    } else {
      return Optional.empty();
    }
    boolean fromPoolDistr = leiosPrototype().selectsLeiosCommitteeFromPoolDistr();
    CachedLeiosDistribution cached =
        isSet ? cachedLeiosSetDistribution : cachedLeiosMarkDistribution;
    if (cached != null
        && cached.snapshot() == snap
        && cached.poolsVersion() == registeredPoolsVersion
        && cached.fromPoolDistr() == fromPoolDistr) {
      return Optional.of(cached.distribution());
    }
    // cardano-ledger #6381 (cardano-node 12.0.0): from V12_0 the committee is selected from the
    // PoolDistr itself — pools with at least one delegator only (calculatePoolDistr's
    // spssNumDelegators > 0 guard, which is exactly distributionOf's membership: stakeByPool
    // aggregates every delegating credential, a zero-stake delegator included). W51A and below keep
    // the pre-#6381 candidate set of every registered pool (leiosCandidateDistributionOf).
    PoolDistribution computed =
        fromPoolDistr
            ? StakeSnapshots.distributionOf(snap, registeredPools)
            : StakeSnapshots.leiosCandidateDistributionOf(snap, registeredPools);
    CachedLeiosDistribution fresh =
        new CachedLeiosDistribution(snap, registeredPoolsVersion, fromPoolDistr, computed);
    if (isSet) {
      cachedLeiosSetDistribution = fresh;
    } else {
      cachedLeiosMarkDistribution = fresh;
    }
    return Optional.of(computed);
  }

  /**
   * One registered pool's absolute <b>active stake</b> in the live total-stake-fraction
   * distribution ({@code GetStakeDistribution2}): its 28-byte id, the live sum of its delegators'
   * UTxO + reward stake, its 32-byte VRF key hash, and (WS87) its registered BLS/Leios key, if any
   * — cardano-ledger {@code a8202cd7f3} {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/State/PoolDistr.hs:68-81} added {@code
   * individualPoolStakeBls :: StrictMaybe BlsKey} to {@code IndividualPoolStake} for Dijkstra. The
   * relative stake the query reports is {@code activeStake / circulation} (computed by the caller
   * from {@link #circulation}).
   */
  public record TotalStakePool(
      byte[] poolId, long activeStake, byte[] vrfKeyHash, Optional<byte[]> rawBlsKey) {
    public TotalStakePool {
      poolId = poolId.clone();
      vrfKeyHash = vrfKeyHash.clone();
      rawBlsKey = rawBlsKey == null ? Optional.empty() : rawBlsKey.map(byte[]::clone);
    }
  }

  /**
   * The <b>live total-stake-fraction</b> pool distribution that {@code GetStakeDistribution2}
   * serves — cardano-ledger {@code poolsByTotalStakeFraction} (Shelley {@code API/Wallet.hs}),
   * which (unlike the {@code set}/{@code mark} snapshot {@link #poolDistributionForEpoch} that VRF
   * leader election uses) is computed from the <em>current</em> ledger state, not a frozen
   * snapshot:
   *
   * <pre>
   *   currentSnapshot = incrementalStakeDistr (utxosStakeDistr) dstate pstate   -- live active stake
   *   poolStake(p)    = Σ over creds delegated to p of (incrementalStake[cred] + reward[cred])
   *   activeStake     = Σ poolStake                                            (sumAllStake)
   *   circulation     = maxLovelaceSupply − reserves                            (the denominator)
   *   relative(p)     = poolStake(p) / activeStake · activeStake / circulation = poolStake(p) / circulation
   * </pre>
   *
   * Only <b>registered</b> pools appear ({@code calculatePoolDistr'} intersects with {@code
   * poolParams}); a registered pool with zero active stake is included with a {@code 0} stake (the
   * ledger emits the {@code 0 % 1} ratio for it). The per-pool {@code activeStake} is exactly the
   * {@code individualTotalPoolStake} field and feeds the {@code poolStake / circulation} ratio. The
   * live incremental stake is maintained by {@link #applyTransaction}; for a snapshot-seeded {@link
   * LedgerState} it is seeded from {@code utxosStakeDistr} ({@link
   * SnapshotLoader#loadIncrementalStakeCredMap} via {@link #seedIncrementalStakeByCredential}).
   *
   * @return one entry per registered pool, in no particular order (the encoder sorts by id).
   */
  public List<TotalStakePool> totalStakeFractionDistribution() {
    // Aggregate each ACTIVE delegating credential's (incremental UTxO stake + reward balance) onto
    // its pool. cardano-ledger calculatePoolStake folds over the delegations and looks each
    // delegator
    // up in the snapshot Stake map: a pool appears in the result iff at least one of its delegators
    // is an active staking credential (registered + delegated → present in the incremental
    // stake/reward half). A registered pool with NO active delegator is absent from poolStakeMap,
    // so
    // the intersection with poolParams drops it — it is NOT emitted (not even with a 0 stake).
    // bean's
    // `delegations` map holds exactly the active (registered + delegated) credentials, so a pool is
    // emitted iff it has ≥ 1 entry here. (Pre-seeding every registered pool at 0 over-emitted the
    // zero-delegator pools — the #98 getStakeDistribution2 +45-pool divergence.)
    // The registered pools as binary keys, parsed once: the delegations loop probes this set
    // instead of formatting every delegation's pool id to hex for the membership test.
    Set<BytesKey> registered = HashSet.newHashSet(registeredPools.size());
    for (String poolHex : registeredPools.keySet()) {
      registered.add(BytesKey.fromHex(poolHex));
    }
    Map<BytesKey, long[]> perPool =
        HashMap.newHashMap(
            registeredPools.size()); // the encoder sorts by pool id, so order is moot

    for (Map.Entry<Credential, byte[]> e : delegations.entrySet()) {
      BytesKey pool = BytesKey.of(e.getValue());
      long[] acc = perPool.get(pool);
      if (acc == null) {
        if (!registered.contains(pool)) {
          continue; // delegated to an unregistered pool → not in the distribution
        }
        acc = new long[1];
        perPool.put(pool, acc);
      }
      acc[0] += stake.stakeOf(e.getKey()) + rewardBalances.getOrDefault(e.getKey(), 0L);
    }
    List<TotalStakePool> out = new ArrayList<>(perPool.size());
    for (Map.Entry<BytesKey, long[]> e : perPool.entrySet()) {
      String poolHex = e.getKey().toHex();
      byte[] vrf = registeredPools.get(poolHex);
      Optional<byte[]> blsKey =
          currentPoolParametersOf(poolHex).flatMap(PoolParameters::rawLeiosKey);
      out.add(new TotalStakePool(e.getKey().toBytes(), e.getValue()[0], vrf, blsKey));
    }
    return out;
  }

  /**
   * The current <b>circulation</b> ({@code maxLovelaceSupply − reserves}, cardano-ledger {@code
   * circulation}) — the denominator of every {@code GetStakeDistribution2} ratio. Empty until the
   * pots are seeded.
   *
   * @param maxLovelaceSupply the network's {@code maxLovelaceSupply} protocol constant (Preview /
   *     Preprod / Mainnet = 45 000 000 000 000 000).
   */
  public Optional<Long> circulation(long maxLovelaceSupply) {
    return pots == null ? Optional.empty() : Optional.of(maxLovelaceSupply - pots.reserves());
  }

  // ---- checkpoint serializer (plan from-genesis-accounting-and-checkpoint.md §W2a) ------------

  /**
   * An immutable, self-contained capture of the ledger-accounting state that CANNOT be re-derived
   * from the current UTxO — the settled checkpoint a persistent index backend restores on restart
   * instead of re-folding the σ / rewards / pots from genesis. Mirrors the {@code seedX} seeding
   * seam in reverse: {@link #snapshot()} bulk-reads it, {@link #restore} bulk-seeds it.
   *
   * <p><b>What is captured</b> (and why): the frozen mark/set/go {@link Snapshots} + operating
   * epoch (the σ <em>bulk</em> — irreducible, frozen at past boundaries), the per-credential {@code
   * rewardBalances} (the reward half of σ), {@code pots}, {@code rewardParams}, the reward-relevant
   * {@code poolParams}, the {@code registeredPools} VRF map, the live {@code delegations} + {@code
   * registeredStake}, and the {@code blocksThisEpoch}/{@code blocksPrevEpoch}/{@code
   * pendingRetirements} maps. Also — every non-UTxO-derivable accounting field a later epoch
   * boundary consumes or a query surface serves, previously omitted (a completeness bug): the
   * {@code stakeDeposits} + {@code bootstrapStakeDeposits} per-credential deposits (the {@code
   * GetStakeDelegDeposits} source), the current {@code currentPoolParams} (the {@code
   * GetStakePoolParams}/{@code GetPoolState} source <em>and</em> the pool a POOLREAP refund reads
   * its reward account from), the {@code poolDeposit} pparam (the POOLREAP refund amount — without
   * it a restored state crossing a retirement boundary reaps but refunds nothing, undercounting σ +
   * treasury), the {@code keyDeposit} pparam a tag-0 registration records (X38), and the
   * gov-action-deposit return accumulator {@code proposalDeposits} + its {@code govActionLifetime}
   * (an <em>evolving</em> set — proposals tabled/returned between boundaries — so it cannot be
   * reconstructed by re-seeding; a boundary's {@code refundExpiredProposalDeposits} credits an
   * expired proposal's deposit back to the σ reward half).
   *
   * <p><b>What is excluded (deliberately):</b>
   *
   * <ul>
   *   <li>the live <b>incremental (UTxO) stake</b> — a pure function of the current UTxO set, which
   *       the persisted index already holds, so the index rebuilds it on restore ({@link
   *       #seedIncrementalStakeByCredential}, plan §W2b) rather than carrying a redundant,
   *       ~UTxO-sized copy here;
   *   <li>the {@code poolRelays} map — best-effort P2P ledger-peer discovery hints, <em>not</em>
   *       reward/σ/pots-relevant and explicitly not rolled back; a stale or dropped relay only
   *       yields an unreachable peer that is discarded, so it is re-seeded from the snapshot rather
   *       than checkpointed (the reward-relevant relays inside {@code currentPoolParams}
   *       <em>are</em> captured).
   * </ul>
   *
   * <p><b>byte[] map values are shared references.</b> {@code registeredPools()} / {@code
   * delegations()} (and the {@link StakeSnapshot#delegations} inside {@link Snapshots}) hand out
   * maps whose {@code byte[]} values are defensive copies made at construction — but the accessor
   * returns those arrays directly; callers must not mutate them.
   *
   * <p>Serialize with {@link LedgerStateCheckpointCodec}.
   */
  public record Snapshot(
      Optional<Snapshots> snapshots,
      Map<Credential, Long> rewardBalances,
      Optional<Pots> pots,
      Optional<RewardParams> rewardParams,
      Map<String, PoolParameters> poolParams,
      Map<String, byte[]> registeredPools,
      Map<Credential, byte[]> delegations,
      Set<Credential> registeredStake,
      Map<String, Long> blocksThisEpoch,
      Map<String, Long> blocksPrevEpoch,
      Map<String, Long> pendingRetirements,
      // Added to close the completeness bug — non-UTxO-derivable accounting state the previous
      // serializer silently omitted (some of it feeds σ / pots / treasury at a later boundary).
      Map<Credential, Long> stakeDeposits,
      Map<Credential, Long> bootstrapStakeDeposits,
      Map<String, PoolParameters> currentPoolParams,
      long poolDeposit,
      long govActionLifetime,
      Map<Governance.GovActionId, ProposalDeposit> proposalDeposits,
      // Dijkstra tag-19 Leios voting keys (cardano-ledger#6048): pool id hex -> key + the epoch it
      // was registered in. Not derivable from anything else in the checkpoint, and the epoch stamp
      // is what activation and expiry are judged from, so it must travel with the state.
      Map<String, LeiosKeyState> poolLeiosKeys,
      // The treasury_donation (tx body key 22) accrued by valid transactions since the last epoch
      // boundary — upstream's UTxOState.utxosDonation. It reaches the treasury at the BOUNDARY, not
      // at the transaction, so a checkpoint cut mid-epoch must carry it: without it a resume
      // forgets
      // every donation accrued so far that epoch and the treasury comes up short by exactly that
      // sum
      // at the next boundary. Not derivable from anything else in the checkpoint.
      long pendingTreasuryDonation,
      // The fee pot FROZEN at the last boundary (upstream ssFee, see #rewardFeeSnapshot()), which
      // the next reward update consumes. It differs from pots.fees() by every fee accrued since
      // that boundary, so it cannot be re-derived from the pot (L-CKPT). Empty = not carried (a
      // checkpoint written before v8, or a construction site that predates the field): restore()
      // then falls back to pots.fees(), the pre-L-CKPT behaviour.
      OptionalLong rewardFeeSnapshot,
      // L-RWPP (v8): reward-formula params a governance ParameterChange put in force from a later
      // epoch than the one rewardParams covers — epoch in force -> params. Empty in every
      // checkpoint written before v8, and in every state no such enactment has touched.
      Map<Long, RewardParams> stagedRewardParams,
      // L-REFUND-DREPSEED (v9): each registered DRep's recorded deposit. Seeded from the snapshot's
      // VState and folded from tags 16/17, so it cannot be re-derived on restore. Empty in every
      // checkpoint written before v9 (the refund rule then falls back to the parameter bound).
      Map<Credential, Long> drepDeposits,
      // L-CERTFOLLOW C2 (v10): per pool, the epochs its registrations took effect (upstream
      // bksRegisteredIn). Expiry is judged from the latest of these at or before the freeze. Empty
      // in every checkpoint written before v10 — leiosKeyStampFor then answers unknown, which
      // callers treat as not expired.
      Map<String, List<Long>> poolRegistrationEpochs,
      // WS11 (v10): credentialed DRep → stake credentials in its drepDelegs. Empty in every
      // checkpoint written before v10. An empty map is unknown, not "nobody delegates" —
      // drepDelegationCleared is the only negative answer, and that set is not in the checkpoint.
      Map<Credential, Set<Credential>> drepDelegators,
      // POOLREAP (v11): pool id hex → the re-registration that takes effect at the next boundary
      // (upstream psFutureStakePoolParams). Empty before v11, and whenever field 2 was empty.
      // Applied by activateFutureStakePools, not at restore: SNAP must freeze the pre-activation
      // parameters first.
      Map<String, FutureStakePool> futureStakePools,
      // POOLREAP (v12): pool id hex → the spsDeposit this pool locked. Empty before v12, and
      // whenever the snapshot's StakePoolState did not carry a deposit uint. The reap then uses
      // poolDeposit. Not CertState.poolDeposits, which the projection fills with zeros.
      Map<String, Long> poolDeposits,
      // X38 (v13): the keyDeposit parameter a tag-0 registration records. -1 (unknown) in every
      // checkpoint written before v13: a resumed σ then records nothing at a tag-0 registration
      // and the refund falls back to the parameter of the day, the pre-bump behaviour.
      long keyDeposit,
      // W42-7 (v14): the live (key, bksRegisteredIn) pair. Empty before v14, and whenever this
      // fold is below W42. The v10 epoch set stays the snapshot-relative lookup.
      Map<String, W42BlsStamp> w42BlsStamps,
      // LED13-2 (v15): the certificate registration pointers (Ptr(slot, txIx, certIx) ->
      // credential) that pre-Conway pointer-address UTxO resolves through, and whether that coin
      // counts toward the frozen stake snapshots. Empty/cleared before v15, which is the
      // pre-bump behaviour (pointer stake ignored).
      Map<Addresses.StakePointer, Credential> stakePointers,
      boolean pointerStakeActive,
      // v16: current account pointers are independent of PV9 reverse memberships. Absent means
      // a legacy checkpoint; present-but-empty must never infer pointers from stale membership.
      Optional<Map<Credential, Credential>> stakeDRep,
      // DEBUG-EPOCHSTATE gate 1 (v16): each registered DRep's verbatim anchor item bytes
      // (absent key = SNothing). Empty in every checkpoint written before v16.
      Map<Credential, byte[]> drepAnchors) {

    /** Pre-v16 shape: current DRep pointers were absent and restore used reverse membership. */
    public Snapshot(
        Optional<Snapshots> snapshots,
        Map<Credential, Long> rewardBalances,
        Optional<Pots> pots,
        Optional<RewardParams> rewardParams,
        Map<String, PoolParameters> poolParams,
        Map<String, byte[]> registeredPools,
        Map<Credential, byte[]> delegations,
        Set<Credential> registeredStake,
        Map<String, Long> blocksThisEpoch,
        Map<String, Long> blocksPrevEpoch,
        Map<String, Long> pendingRetirements,
        Map<Credential, Long> stakeDeposits,
        Map<Credential, Long> bootstrapStakeDeposits,
        Map<String, PoolParameters> currentPoolParams,
        long poolDeposit,
        long govActionLifetime,
        Map<Governance.GovActionId, ProposalDeposit> proposalDeposits,
        Map<String, LeiosKeyState> poolLeiosKeys,
        long pendingTreasuryDonation,
        OptionalLong rewardFeeSnapshot,
        Map<Long, RewardParams> stagedRewardParams,
        Map<Credential, Long> drepDeposits,
        Map<String, List<Long>> poolRegistrationEpochs,
        Map<Credential, Set<Credential>> drepDelegators,
        Map<String, FutureStakePool> futureStakePools,
        Map<String, Long> poolDeposits,
        long keyDeposit,
        Map<String, W42BlsStamp> w42BlsStamps,
        Map<Addresses.StakePointer, Credential> stakePointers,
        boolean pointerStakeActive) {
      this(
          snapshots,
          rewardBalances,
          pots,
          rewardParams,
          poolParams,
          registeredPools,
          delegations,
          registeredStake,
          blocksThisEpoch,
          blocksPrevEpoch,
          pendingRetirements,
          stakeDeposits,
          bootstrapStakeDeposits,
          currentPoolParams,
          poolDeposit,
          govActionLifetime,
          proposalDeposits,
          poolLeiosKeys,
          pendingTreasuryDonation,
          rewardFeeSnapshot,
          stagedRewardParams,
          drepDeposits,
          poolRegistrationEpochs,
          drepDelegators,
          futureStakePools,
          poolDeposits,
          keyDeposit,
          w42BlsStamps,
          stakePointers,
          pointerStakeActive,
          Optional.empty(),
          Map.of());
    }

    /**
     * Without the key deposit and the pointer-stake table — the v12 shape. Kept so every
     * construction site written for it still means the same thing: the parameter is unknown and
     * pointer stake is inactive.
     */
    public Snapshot(
        Optional<Snapshots> snapshots,
        Map<Credential, Long> rewardBalances,
        Optional<Pots> pots,
        Optional<RewardParams> rewardParams,
        Map<String, PoolParameters> poolParams,
        Map<String, byte[]> registeredPools,
        Map<Credential, byte[]> delegations,
        Set<Credential> registeredStake,
        Map<String, Long> blocksThisEpoch,
        Map<String, Long> blocksPrevEpoch,
        Map<String, Long> pendingRetirements,
        Map<Credential, Long> stakeDeposits,
        Map<Credential, Long> bootstrapStakeDeposits,
        Map<String, PoolParameters> currentPoolParams,
        long poolDeposit,
        long govActionLifetime,
        Map<Governance.GovActionId, ProposalDeposit> proposalDeposits,
        Map<String, LeiosKeyState> poolLeiosKeys,
        long pendingTreasuryDonation,
        OptionalLong rewardFeeSnapshot,
        Map<Long, RewardParams> stagedRewardParams,
        Map<Credential, Long> drepDeposits,
        Map<String, List<Long>> poolRegistrationEpochs,
        Map<Credential, Set<Credential>> drepDelegators,
        Map<String, FutureStakePool> futureStakePools,
        Map<String, Long> poolDeposits) {
      this(
          snapshots,
          rewardBalances,
          pots,
          rewardParams,
          poolParams,
          registeredPools,
          delegations,
          registeredStake,
          blocksThisEpoch,
          blocksPrevEpoch,
          pendingRetirements,
          stakeDeposits,
          bootstrapStakeDeposits,
          currentPoolParams,
          poolDeposit,
          govActionLifetime,
          proposalDeposits,
          poolLeiosKeys,
          pendingTreasuryDonation,
          rewardFeeSnapshot,
          stagedRewardParams,
          drepDeposits,
          poolRegistrationEpochs,
          drepDelegators,
          futureStakePools,
          poolDeposits,
          -1L,
          Map.of(),
          Map.of(),
          false,
          Optional.empty(),
          Map.of());
    }

    /**
     * Without the recorded DRep deposits — the v8 shape. Kept so every construction site written
     * for it still means the same thing: no DRep deposit known.
     */
    public Snapshot(
        Optional<Snapshots> snapshots,
        Map<Credential, Long> rewardBalances,
        Optional<Pots> pots,
        Optional<RewardParams> rewardParams,
        Map<String, PoolParameters> poolParams,
        Map<String, byte[]> registeredPools,
        Map<Credential, byte[]> delegations,
        Set<Credential> registeredStake,
        Map<String, Long> blocksThisEpoch,
        Map<String, Long> blocksPrevEpoch,
        Map<String, Long> pendingRetirements,
        Map<Credential, Long> stakeDeposits,
        Map<Credential, Long> bootstrapStakeDeposits,
        Map<String, PoolParameters> currentPoolParams,
        long poolDeposit,
        long govActionLifetime,
        Map<Governance.GovActionId, ProposalDeposit> proposalDeposits,
        Map<String, LeiosKeyState> poolLeiosKeys,
        long pendingTreasuryDonation,
        OptionalLong rewardFeeSnapshot,
        Map<Long, RewardParams> stagedRewardParams) {
      this(
          snapshots,
          rewardBalances,
          pots,
          rewardParams,
          poolParams,
          registeredPools,
          delegations,
          registeredStake,
          blocksThisEpoch,
          blocksPrevEpoch,
          pendingRetirements,
          stakeDeposits,
          bootstrapStakeDeposits,
          currentPoolParams,
          poolDeposit,
          govActionLifetime,
          proposalDeposits,
          poolLeiosKeys,
          pendingTreasuryDonation,
          rewardFeeSnapshot,
          stagedRewardParams,
          Map.of(),
          Map.of(),
          Map.of(),
          Map.of(),
          Map.of());
    }

    /**
     * Without the frozen fee snapshot and the staged reward params — the pre-v8 shape. Kept so
     * every existing construction site (and every checkpoint written before the fields travelled)
     * still means the same thing: restore re-derives the frozen value from the live fee pot, and
     * nothing is staged.
     */
    public Snapshot(
        Optional<Snapshots> snapshots,
        Map<Credential, Long> rewardBalances,
        Optional<Pots> pots,
        Optional<RewardParams> rewardParams,
        Map<String, PoolParameters> poolParams,
        Map<String, byte[]> registeredPools,
        Map<Credential, byte[]> delegations,
        Set<Credential> registeredStake,
        Map<String, Long> blocksThisEpoch,
        Map<String, Long> blocksPrevEpoch,
        Map<String, Long> pendingRetirements,
        Map<Credential, Long> stakeDeposits,
        Map<Credential, Long> bootstrapStakeDeposits,
        Map<String, PoolParameters> currentPoolParams,
        long poolDeposit,
        long govActionLifetime,
        Map<Governance.GovActionId, ProposalDeposit> proposalDeposits,
        Map<String, LeiosKeyState> poolLeiosKeys,
        long pendingTreasuryDonation) {
      this(
          snapshots,
          rewardBalances,
          pots,
          rewardParams,
          poolParams,
          registeredPools,
          delegations,
          registeredStake,
          blocksThisEpoch,
          blocksPrevEpoch,
          pendingRetirements,
          stakeDeposits,
          bootstrapStakeDeposits,
          currentPoolParams,
          poolDeposit,
          govActionLifetime,
          proposalDeposits,
          poolLeiosKeys,
          pendingTreasuryDonation,
          OptionalLong.empty(),
          Map.of());
    }

    /**
     * Without the staged reward params (L-RWPP) — the L-CKPT v8 shape. Kept so every construction
     * site written for it still means the same thing: nothing staged.
     */
    public Snapshot(
        Optional<Snapshots> snapshots,
        Map<Credential, Long> rewardBalances,
        Optional<Pots> pots,
        Optional<RewardParams> rewardParams,
        Map<String, PoolParameters> poolParams,
        Map<String, byte[]> registeredPools,
        Map<Credential, byte[]> delegations,
        Set<Credential> registeredStake,
        Map<String, Long> blocksThisEpoch,
        Map<String, Long> blocksPrevEpoch,
        Map<String, Long> pendingRetirements,
        Map<Credential, Long> stakeDeposits,
        Map<Credential, Long> bootstrapStakeDeposits,
        Map<String, PoolParameters> currentPoolParams,
        long poolDeposit,
        long govActionLifetime,
        Map<Governance.GovActionId, ProposalDeposit> proposalDeposits,
        Map<String, LeiosKeyState> poolLeiosKeys,
        long pendingTreasuryDonation,
        OptionalLong rewardFeeSnapshot) {
      this(
          snapshots,
          rewardBalances,
          pots,
          rewardParams,
          poolParams,
          registeredPools,
          delegations,
          registeredStake,
          blocksThisEpoch,
          blocksPrevEpoch,
          pendingRetirements,
          stakeDeposits,
          bootstrapStakeDeposits,
          currentPoolParams,
          poolDeposit,
          govActionLifetime,
          proposalDeposits,
          poolLeiosKeys,
          pendingTreasuryDonation,
          rewardFeeSnapshot,
          Map.of());
    }

    /**
     * Without the pending treasury donation — the pre-v6 shape. Kept so every existing construction
     * site (and every checkpoint written before the accumulator travelled) still means the same
     * thing: a state with nothing accrued since the last boundary.
     */
    public Snapshot(
        Optional<Snapshots> snapshots,
        Map<Credential, Long> rewardBalances,
        Optional<Pots> pots,
        Optional<RewardParams> rewardParams,
        Map<String, PoolParameters> poolParams,
        Map<String, byte[]> registeredPools,
        Map<Credential, byte[]> delegations,
        Set<Credential> registeredStake,
        Map<String, Long> blocksThisEpoch,
        Map<String, Long> blocksPrevEpoch,
        Map<String, Long> pendingRetirements,
        Map<Credential, Long> stakeDeposits,
        Map<Credential, Long> bootstrapStakeDeposits,
        Map<String, PoolParameters> currentPoolParams,
        long poolDeposit,
        long govActionLifetime,
        Map<Governance.GovActionId, ProposalDeposit> proposalDeposits,
        Map<String, LeiosKeyState> poolLeiosKeys) {
      this(
          snapshots,
          rewardBalances,
          pots,
          rewardParams,
          poolParams,
          registeredPools,
          delegations,
          registeredStake,
          blocksThisEpoch,
          blocksPrevEpoch,
          pendingRetirements,
          stakeDeposits,
          bootstrapStakeDeposits,
          currentPoolParams,
          poolDeposit,
          govActionLifetime,
          proposalDeposits,
          poolLeiosKeys,
          0L);
    }

    /**
     * Without the Leios voting keys — the pre-#6048 shape. Kept so every existing construction site
     * (and every checkpoint written before the keys existed) still means the same thing: a state
     * with no registered Leios keys.
     */
    public Snapshot(
        Optional<Snapshots> snapshots,
        Map<Credential, Long> rewardBalances,
        Optional<Pots> pots,
        Optional<RewardParams> rewardParams,
        Map<String, PoolParameters> poolParams,
        Map<String, byte[]> registeredPools,
        Map<Credential, byte[]> delegations,
        Set<Credential> registeredStake,
        Map<String, Long> blocksThisEpoch,
        Map<String, Long> blocksPrevEpoch,
        Map<String, Long> pendingRetirements,
        Map<Credential, Long> stakeDeposits,
        Map<Credential, Long> bootstrapStakeDeposits,
        Map<String, PoolParameters> currentPoolParams,
        long poolDeposit,
        long govActionLifetime,
        Map<Governance.GovActionId, ProposalDeposit> proposalDeposits) {
      this(
          snapshots,
          rewardBalances,
          pots,
          rewardParams,
          poolParams,
          registeredPools,
          delegations,
          registeredStake,
          blocksThisEpoch,
          blocksPrevEpoch,
          pendingRetirements,
          stakeDeposits,
          bootstrapStakeDeposits,
          currentPoolParams,
          poolDeposit,
          govActionLifetime,
          proposalDeposits,
          Map.of(),
          0L);
    }

    /** The immutable mark/set/go triple + operating epoch — a capture of {@link StakeSnapshots}. */
    public record Snapshots(
        StakeSnapshot mark, StakeSnapshot set, StakeSnapshot go, long currentEpoch) {
      public Snapshots {
        mark = copyStakeSnapshot(mark);
        set = copyStakeSnapshot(set);
        go = copyStakeSnapshot(go);
      }
    }

    public Snapshot {
      snapshots = snapshots == null ? Optional.empty() : snapshots;
      rewardBalances = Map.copyOf(rewardBalances);
      pots = pots == null ? Optional.empty() : pots;
      rewardParams = rewardParams == null ? Optional.empty() : rewardParams;
      poolParams = Map.copyOf(poolParams);
      registeredPools = copyBytesMap(registeredPools);
      delegations = copyBytesMap(delegations);
      registeredStake = Set.copyOf(registeredStake);
      blocksThisEpoch = Map.copyOf(blocksThisEpoch);
      blocksPrevEpoch = Map.copyOf(blocksPrevEpoch);
      pendingRetirements = Map.copyOf(pendingRetirements);
      stakeDeposits = Map.copyOf(stakeDeposits);
      bootstrapStakeDeposits = Map.copyOf(bootstrapStakeDeposits);
      currentPoolParams = Map.copyOf(currentPoolParams);
      proposalDeposits = Map.copyOf(proposalDeposits);
      poolLeiosKeys = Map.copyOf(poolLeiosKeys);
      rewardFeeSnapshot = rewardFeeSnapshot == null ? OptionalLong.empty() : rewardFeeSnapshot;
      stagedRewardParams = stagedRewardParams == null ? Map.of() : Map.copyOf(stagedRewardParams);
      drepDeposits = drepDeposits == null ? Map.of() : Map.copyOf(drepDeposits);
      poolRegistrationEpochs = canonicalRegistrationEpochs(poolRegistrationEpochs);
      drepDelegators = canonicalDrepDelegators(drepDelegators);
      futureStakePools = futureStakePools == null ? Map.of() : Map.copyOf(futureStakePools);
      poolDeposits = poolDeposits == null ? Map.of() : Map.copyOf(poolDeposits);
      w42BlsStamps = w42BlsStamps == null ? Map.of() : Map.copyOf(w42BlsStamps);
      stakePointers = stakePointers == null ? Map.of() : Map.copyOf(stakePointers);
      stakeDRep = stakeDRep == null ? Optional.empty() : stakeDRep.map(Map::copyOf);
      drepAnchors = drepAnchors == null ? Map.of() : copyBytesMap(drepAnchors);
    }
  }

  /**
   * Bulk-read the settled ledger-accounting state into an immutable {@link Snapshot} (the reverse
   * of the {@code seedX} seam). Defensive copies throughout, so the returned value is decoupled
   * from subsequent live mutations. The live incremental UTxO stake is intentionally omitted
   * (§W2b).
   */
  public Snapshot snapshot() {
    Optional<Snapshot.Snapshots> snaps =
        snapshots == null
            ? Optional.empty()
            : Optional.of(
                new Snapshot.Snapshots(
                    snapshots.mark(), snapshots.set(), snapshots.go(), snapshots.currentEpoch()));
    return new Snapshot(
        snaps,
        rewardBalances,
        Optional.ofNullable(pots),
        Optional.ofNullable(rewardParams),
        poolParams,
        registeredPools,
        delegations,
        registeredStake,
        blocksThisEpoch,
        blocksPrevEpoch,
        pendingRetirements,
        stakeDeposits,
        bootstrapStakeDeposits,
        currentPoolParams,
        poolDeposit,
        govActionLifetime,
        proposalDeposits,
        poolLeiosKeys,
        pendingTreasuryDonation,
        // Carried with the pots it was frozen from: no pots, no frozen fee value.
        pots == null ? OptionalLong.empty() : OptionalLong.of(rewardFeeSnapshot),
        stagedRewardParams,
        drepDeposits,
        registrationEpochsForSnapshot(),
        // canonicalDrepDelegators filters null/empty entries and freezes the map and inner sets,
        // so no pre-copy is needed.
        drepDelegators,
        futureStakePools,
        poolDeposits,
        keyDeposit,
        w42BlsStampsForSnapshot(),
        Map.copyOf(stakePointers),
        pointerStakeActive,
        stakeDRep.isEmpty() && drepDelegators.isEmpty() ? Optional.empty() : Optional.of(stakeDRep),
        // Shared live arrays are never mutated after storing, so no copy is needed here
        // (same treatment as the deposit maps above); restore() clones on the way back in.
        drepAnchors);
  }

  /** Live W42 voting-key stamps, for {@link Snapshot#w42BlsStamps()}. */
  private Map<String, W42BlsStamp> w42BlsStampsForSnapshot() {
    return new HashMap<>(w42BlsStamps);
  }

  /** Pool id hex → ascending registration epochs, for {@link Snapshot#poolRegistrationEpochs()}. */
  private Map<String, List<Long>> registrationEpochsForSnapshot() {
    Map<String, List<Long>> out = new HashMap<>();
    poolRegistrationEpochs.forEach(
        (pool, epochs) -> {
          if (!epochs.isEmpty()) {
            out.put(pool, new ArrayList<>(epochs));
          }
        });
    return out;
  }

  /**
   * Bulk-seed this state from a decoded {@link Snapshot} (the restart path): clears any existing
   * accounting maps and installs the checkpointed σ / rewards / pots / pool / delegation / block
   * state. Intended for a fresh {@link LedgerState}; the incremental UTxO stake is left empty for
   * the caller to re-derive from the persisted UTxO ({@link #seedIncrementalStakeByCredential},
   * §W2b). Does not enable journaling — the caller brackets subsequent live blocks itself.
   */
  public void restore(Snapshot snap) {
    // Replaced from the checkpoint below. Cleared first so a failed decode cannot leave the
    // previous state's stamps or delegators in place.
    lastReapedPools = Set.of(); // #6379 (P2): a restored state carries no boundary reap
    poolRegistrationEpochs.clear();
    drepDelegators.clear();
    stakeDRep.clear();
    // Not checkpointed. Empty after every restore, including v10: the only negative answer, and a
    // missing checkpoint must not be read as "nobody delegates".
    clearedDrepDelegation.clear();
    snapshots =
        snap.snapshots()
            .map(s -> new StakeSnapshots(s.mark(), s.set(), s.go(), s.currentEpoch()))
            .orElse(null);
    cachedGoDistribution = null;
    cachedSetDistribution = null;
    cachedMarkDistribution = null;
    cachedLeiosSetDistribution = null;
    cachedLeiosMarkDistribution = null;
    rewardBalances.clear();
    snap.rewardBalances().forEach((k, v) -> rewardBalances.put(stake.canonicalCredential(k), v));
    bumpAccountsVersion();
    pots = snap.pots().orElse(null);
    // sigma-7b / L-CKPT: the frozen fee snapshot travels with the checkpoint (v8). A checkpoint
    // that does not carry it (pre-v8) re-derives it from the restored pot -- the same stand-in
    // seedPots uses, and exactly the pre-v8 behaviour. That stand-in overstates by the fees accrued
    // since the last boundary before the checkpoint was cut, until the next freeze.
    rewardFeeSnapshot = snap.rewardFeeSnapshot().orElse(pots == null ? 0 : pots.fees());
    rewardParams = snap.rewardParams().orElse(null);
    followRewardKeysIfHeld();
    stagedRewardParams.clear();
    stagedRewardParams.putAll(snap.stagedRewardParams());
    poolParams.clear();
    poolParams.putAll(snap.poolParams());
    registeredPools.clear();
    snap.registeredPools().forEach((k, v) -> registeredPools.put(k, v.clone()));
    registeredPoolsVersion++;
    delegations.clear();
    snap.delegations().forEach((k, v) -> delegations.put(stake.canonicalCredential(k), v.clone()));
    registeredStake.clear();
    snap.registeredStake().forEach(c -> registeredStake.add(stake.canonicalCredential(c)));
    blocksThisEpoch.clear();
    blocksThisEpoch.putAll(snap.blocksThisEpoch());
    blocksPrevEpoch.clear();
    blocksPrevEpoch.putAll(snap.blocksPrevEpoch());
    pendingRetirements.clear();
    pendingRetirements.putAll(snap.pendingRetirements());
    // v11. Empty from an older checkpoint: nothing activates at the next boundary, which is the
    // pre-bump behaviour (field 2 was never seeded).
    futureStakePools.clear();
    futureStakePools.putAll(snap.futureStakePools());
    // v12. Empty from an older checkpoint: the reap uses poolDeposit, the pre-bump behaviour.
    poolDeposits.clear();
    poolDeposits.putAll(snap.poolDeposits());
    // Completeness-bug fields: non-UTxO-derivable accounting state (some feeds a later boundary's σ
    // / pots / treasury). Restored verbatim so restore() == snapshot() exactly.
    stakeDeposits.clear();
    snap.stakeDeposits().forEach((k, v) -> stakeDeposits.put(stake.canonicalCredential(k), v));
    bootstrapStakeDeposits.clear();
    snap.bootstrapStakeDeposits()
        .forEach((k, v) -> bootstrapStakeDeposits.put(stake.canonicalCredential(k), v));
    currentPoolParams.clear();
    currentPoolParams.putAll(snap.currentPoolParams());
    poolDeposit = snap.poolDeposit();
    // v13 (X38). -1 from an older checkpoint: a tag-0 registration records nothing until the
    // parameter is known again, the pre-bump behaviour.
    keyDeposit = snap.keyDeposit();
    govActionLifetime = snap.govActionLifetime();
    proposalDeposits.clear();
    proposalDeposits.putAll(snap.proposalDeposits());
    poolLeiosKeys.clear();
    poolLeiosKeys.putAll(snap.poolLeiosKeys());
    // The mid-epoch donation accumulator. A v5-or-older checkpoint carries 0, which is exactly the
    // pre-bump behaviour, so an old checkpoint restores as it always did.
    pendingTreasuryDonation = snap.pendingTreasuryDonation();
    // v9 (L-REFUND-DREPSEED). Empty from an older checkpoint: every DRep then falls back to the
    // parameter bound, exactly the pre-bump behaviour.
    drepDeposits.clear();
    drepDeposits.putAll(snap.drepDeposits());
    drepAnchors.clear();
    snap.drepAnchors().forEach((k, v) -> drepAnchors.put(k, v.clone()));
    // v10 (L-CERTFOLLOW C2). Empty from an older checkpoint: every stamp is unknown, and unknown
    // counts as not expired — exactly the pre-bump behaviour.
    poolRegistrationEpochs.clear();
    snap.poolRegistrationEpochs()
        .forEach(
            (pool, epochs) -> {
              if (!epochs.isEmpty()) {
                poolRegistrationEpochs.put(pool, new java.util.TreeSet<>(epochs));
              }
            });
    // v15 (LED13-2). Empty and cleared from an older checkpoint: pointer stake is ignored,
    // the pre-bump behaviour. Both maps are rebuilt from the snapshot; pointerByCredential is the
    // inverse index, not its own checkpoint field.
    stakePointers.clear();
    pointerByCredential.clear();
    pointerStakeActive = snap.pointerStakeActive();
    snap.stakePointers()
        .forEach(
            (ptr, cred) -> {
              stakePointers.put(ptr, cred);
              pointerByCredential.put(cred, ptr);
            });
    // v14 (W42-7). Empty from an older checkpoint: no live BlsKeyState, and the v10 epoch set
    // remains the pre-W42 lookup.
    w42BlsStamps.clear();
    snap.w42BlsStamps()
        .forEach(
            (pool, stamp) -> {
              w42BlsStamps.put(pool, stamp);
              poolRegistrationEpochs
                  .computeIfAbsent(pool, k -> new java.util.TreeSet<>())
                  .add(stamp.registeredIn());
            });
    // v10 delegators. A pre-v10 snapshot carries none: the map stays empty, which is unknown, and
    // clearedDrepDelegation stays empty, so this is not "nobody delegates". Before v16 the
    // current pointer was not stored, so only legacy checkpoints use reverse membership as a
    // fallback. PV9 membership can be stale and cannot reconstruct a v16 account pointer.
    drepDelegators.clear();
    stakeDRep.clear();
    clearedDrepDelegation.clear();
    snap.drepDelegators()
        .forEach(
            (drep, members) -> {
              if (drep == null || members == null || members.isEmpty()) {
                return;
              }
              Set<Credential> copy = new HashSet<>(members);
              copy.remove(null);
              if (copy.isEmpty()) {
                return;
              }
              drepDelegators.put(drep, copy);
              if (snap.stakeDRep().isEmpty()) {
                for (Credential staker : copy) {
                  stakeDRep.put(staker, drep);
                }
              }
            });
    snap.stakeDRep().ifPresent(stakeDRep::putAll);
  }

  /**
   * Deep-copy a {@link StakeSnapshot} into unmodifiable maps (its {@code byte[]} delegations
   * cloned; the frozen pool set — when present — carried along, WP12, and likewise the frozen pool
   * parameters, L-PPFREEZE). {@link PoolParameters} is an immutable record, so the parameter map
   * needs a shallow copy only.
   */
  private static StakeSnapshot copyStakeSnapshot(StakeSnapshot s) {
    return new StakeSnapshot(
        CredentialLongMap.copyOf(s.stake()).asMapView(),
        copyBytesMap(s.delegations()),
        s.poolVrfs() == null ? null : copyBytesMap(s.poolVrfs()),
        s.poolParams() == null ? null : Map.copyOf(s.poolParams()));
  }

  /**
   * Sorted, unmodifiable copy of the registration-epoch map. A null or empty input is {@link
   * Map#of()}. Epoch lists are ascending, matching {@link java.util.TreeSet} iteration.
   */
  private static Map<String, List<Long>> canonicalRegistrationEpochs(Map<String, List<Long>> in) {
    if (in == null || in.isEmpty()) {
      return Map.of();
    }
    Map<String, List<Long>> out = new HashMap<>();
    for (Map.Entry<String, List<Long>> e : in.entrySet()) {
      if (e.getValue() == null || e.getValue().isEmpty()) {
        continue;
      }
      List<Long> sorted = new ArrayList<>(e.getValue());
      Collections.sort(sorted);
      out.put(e.getKey(), List.copyOf(sorted));
    }
    return out.isEmpty() ? Map.of() : Map.copyOf(out);
  }

  /** Unmodifiable copy of the DRep → delegators map. A null or empty input is {@link Map#of()}. */
  private static Map<Credential, Set<Credential>> canonicalDrepDelegators(
      Map<Credential, Set<Credential>> in) {
    if (in == null || in.isEmpty()) {
      return Map.of();
    }
    Map<Credential, Set<Credential>> out = new HashMap<>();
    for (Map.Entry<Credential, Set<Credential>> e : in.entrySet()) {
      if (e.getKey() == null || e.getValue() == null || e.getValue().isEmpty()) {
        continue;
      }
      Set<Credential> members = new HashSet<>(e.getValue());
      members.remove(null);
      if (!members.isEmpty()) {
        out.put(e.getKey(), Set.copyOf(members));
      }
    }
    return out.isEmpty() ? Map.of() : Map.copyOf(out);
  }

  /** An unmodifiable copy of a {@code byte[]}-valued map with each value cloned. */
  private static <K> Map<K, byte[]> copyBytesMap(Map<K, byte[]> m) {
    Map<K, byte[]> copy = new HashMap<>(Math.max(16, m.size() * 2));
    m.forEach((k, v) -> copy.put(k, v.clone()));
    return Collections.unmodifiableMap(copy);
  }

  // ---- HC21: typed journal and past-point views -----------------------------------------------

  /**
   * HC21: every field a past-point view reads. Each mutation of one of these during a journaled
   * block records the field's first-touch prior per key ({@link #noteKey}), beside the inverse
   * closure the rollback runs. {@link #SCALARS} holds the single-valued fields, keyed by {@link
   * Scalar}.
   */
  enum JField {
    DELEGATIONS,
    REGISTERED_STAKE,
    STAKE_DEPOSITS,
    BOOTSTRAP_STAKE_DEPOSITS,
    DREP_DEPOSITS,
    DREP_ANCHORS,
    REGISTERED_POOLS,
    POOL_PARAMS,
    CURRENT_POOL_PARAMS,
    POOL_LEIOS_KEYS,
    POOL_REGISTRATION_EPOCHS,
    W42_BLS_STAMPS,
    DREP_DELEGATORS,
    STAKE_DREP,
    CLEARED_DREP_DELEGATION,
    PENDING_RETIREMENTS,
    FUTURE_STAKE_POOLS,
    STAKE_POINTERS,
    POINTER_BY_CREDENTIAL,
    POOL_DEPOSITS,
    STAGED_REWARD_PARAMS,
    REWARD_BALANCES,
    BLOCKS_THIS_EPOCH,
    BLOCKS_PREV_EPOCH,
    PROPOSAL_DEPOSITS,
    STAKE_BY_CREDENTIAL,
    STAKE_BY_POINTER,
    SCALARS
  }

  /** HC21: the single-valued journaled fields (keys of {@link JField#SCALARS}). */
  enum Scalar {
    POINTER_STAKE_ACTIVE,
    DREP_DELEGATION_MAJOR,
    SNAPSHOTS,
    POTS,
    PENDING_TREASURY_DONATION,
    POOL_DEPOSIT,
    KEY_DEPOSIT,
    REWARD_PARAMS,
    GOV_ACTION_LIFETIME,
    REWARD_FEE_SNAPSHOT
  }

  /** The stake-snapshot triple as a value (the live {@link StakeSnapshots} is mutable). */
  private record SnapshotsValue(
      StakeSnapshot mark, StakeSnapshot set, StakeSnapshot go, long epoch) {}

  private void noteKey(JField f, Object key) {
    noteInto(current, f, key);
  }

  private void noteKeyOnNewestFrame(JField f, Object key) {
    noteInto(newestFrame(), f, key);
  }

  private void noteScalar(Scalar s) {
    noteInto(current, JField.SCALARS, s);
  }

  private void noteScalarOnNewestFrame(Scalar s) {
    noteInto(newestFrame(), JField.SCALARS, s);
  }

  private void noteWhole(JField f) {
    noteWholeInto(current, f);
  }

  private void noteWholeOnNewestFrame(JField f) {
    noteWholeInto(newestFrame(), f);
  }

  /** The frame {@link #recordUndoOnNewestFrame} writes to. */
  private BlockUndo newestFrame() {
    if (current != null) {
      return current;
    }
    return journalK > 0 && !history.isEmpty() ? history.peekLast() : null;
  }

  /** The DRep-delegation keys {@code moveDRepDelegator} / {@code dropStakeDelegator} change. */
  private void noteDRepDelegator(Credential staker, Credential priorDrep, Credential drep) {
    noteKey(JField.STAKE_DREP, staker);
    noteKey(JField.CLEARED_DREP_DELEGATION, staker);
    if (priorDrep != null) {
      noteKey(JField.DREP_DELEGATORS, priorDrep);
    }
    if (drep != null) {
      noteKey(JField.DREP_DELEGATORS, drep);
    }
  }

  private void noteInto(BlockUndo b, JField f, Object key) {
    if (b == null || !b.typed || b.wholes.containsKey(f)) {
      return;
    }
    Map<Object, Object> m = b.priors.get(f);
    if (m == null) {
      m = new HashMap<>();
      b.priors.put(f, m);
    }
    if (!m.containsKey(key)) {
      m.put(key, currentOf(f, key));
      b.notes++;
    }
  }

  private void noteWholeInto(BlockUndo b, JField f) {
    if (b == null || !b.typed || b.wholes.containsKey(f)) {
      return;
    }
    b.wholes.put(f, wholeOf(f));
    b.notes++;
  }

  private static Object orAbsent(Map<?, ?> m, Object key) {
    Object v = m.get(key);
    return v != null ? v : JournalOverlay.ABSENT;
  }

  /** The live value of {@code key} in {@code f}, as an immutable value a frame can keep. */
  private Object currentOf(JField f, Object key) {
    return switch (f) {
      case REGISTERED_STAKE -> registeredStake.contains(key) ? Boolean.TRUE : JournalOverlay.ABSENT;
      case CLEARED_DREP_DELEGATION ->
          clearedDrepDelegation.contains(key) ? Boolean.TRUE : JournalOverlay.ABSENT;
      case DREP_DELEGATORS -> {
        Set<Credential> members = drepDelegators.get(key);
        yield members == null ? JournalOverlay.ABSENT : Set.copyOf(members);
      }
      case POOL_REGISTRATION_EPOCHS -> {
        java.util.TreeSet<Long> epochs = poolRegistrationEpochs.get(key);
        yield epochs == null ? JournalOverlay.ABSENT : new java.util.TreeSet<>(epochs);
      }
      case SCALARS -> scalarOf((Scalar) key);
      default -> orAbsent(liveMap(f), key);
    };
  }

  /** The whole live field {@code f}, copied (sets as {@code key -> TRUE}). */
  private Map<Object, Object> wholeOf(JField f) {
    Map<Object, Object> w = new HashMap<>();
    switch (f) {
      case REGISTERED_STAKE -> registeredStake.forEach(k -> w.put(k, Boolean.TRUE));
      case CLEARED_DREP_DELEGATION -> clearedDrepDelegation.forEach(k -> w.put(k, Boolean.TRUE));
      case DREP_DELEGATORS -> drepDelegators.forEach((k, v) -> w.put(k, Set.copyOf(v)));
      case POOL_REGISTRATION_EPOCHS ->
          poolRegistrationEpochs.forEach((k, v) -> w.put(k, new java.util.TreeSet<>(v)));
      case SCALARS -> throw new IllegalArgumentException("scalars are journaled per key");
      default -> w.putAll(liveMap(f));
    }
    return w;
  }

  /** The live map behind a map-valued field. */
  private Map<?, ?> liveMap(JField f) {
    return switch (f) {
      case DELEGATIONS -> delegations;
      case STAKE_DEPOSITS -> stakeDeposits;
      case BOOTSTRAP_STAKE_DEPOSITS -> bootstrapStakeDeposits;
      case DREP_DEPOSITS -> drepDeposits;
      case DREP_ANCHORS -> drepAnchors;
      case REGISTERED_POOLS -> registeredPools;
      case POOL_PARAMS -> poolParams;
      case CURRENT_POOL_PARAMS -> currentPoolParams;
      case POOL_LEIOS_KEYS -> poolLeiosKeys;
      case POOL_REGISTRATION_EPOCHS -> poolRegistrationEpochs;
      case W42_BLS_STAMPS -> w42BlsStamps;
      case DREP_DELEGATORS -> drepDelegators;
      case STAKE_DREP -> stakeDRep;
      case PENDING_RETIREMENTS -> pendingRetirements;
      case FUTURE_STAKE_POOLS -> futureStakePools;
      case STAKE_POINTERS -> stakePointers;
      case POINTER_BY_CREDENTIAL -> pointerByCredential;
      case POOL_DEPOSITS -> poolDeposits;
      case STAGED_REWARD_PARAMS -> stagedRewardParams;
      case REWARD_BALANCES -> rewardBalances;
      case BLOCKS_THIS_EPOCH -> blocksThisEpoch;
      case BLOCKS_PREV_EPOCH -> blocksPrevEpoch;
      case PROPOSAL_DEPOSITS -> proposalDeposits;
      case STAKE_BY_CREDENTIAL -> stake.byCredential();
      case STAKE_BY_POINTER -> stake.byPointer();
      case REGISTERED_STAKE, CLEARED_DREP_DELEGATION, SCALARS ->
          throw new IllegalArgumentException(f + " is not a map field");
    };
  }

  private Object scalarOf(Scalar s) {
    Object v =
        switch (s) {
          case POINTER_STAKE_ACTIVE -> pointerStakeActive;
          case DREP_DELEGATION_MAJOR -> drepDelegationMajor;
          case SNAPSHOTS ->
              snapshots == null
                  ? null
                  : new SnapshotsValue(
                      snapshots.mark(), snapshots.set(), snapshots.go(), snapshots.currentEpoch());
          case POTS -> pots;
          case PENDING_TREASURY_DONATION -> pendingTreasuryDonation;
          case POOL_DEPOSIT -> poolDeposit;
          case KEY_DEPOSIT -> keyDeposit;
          case REWARD_PARAMS -> rewardParams;
          case GOV_ACTION_LIFETIME -> govActionLifetime;
          case REWARD_FEE_SNAPSHOT -> rewardFeeSnapshot;
        };
    return v == null ? JournalOverlay.ABSENT : v;
  }

  /**
   * HC21: name the point this state is at before its first journaled block (the snapshot or resume
   * point), so a past-point acquire of the journal's anchor resolves from the first block on.
   * Ignored once a block is journaled.
   */
  public void seedJournalAnchor(LedgerPoint point) {
    if (point != null && history.isEmpty() && current == null) {
      journalAnchor = point;
      journalAnchorKnown = true;
      publishPastPointAnchor();
    }
  }

  /**
   * HC21 R3-1: the length of the past-point window ({@code k}) whose anchor {@link
   * #pastPointAnchorSlot} publishes; {@code 0}, the default, publishes nothing.
   */
  private int pastPointWindow;

  /** HC21 R3-1: the slot of the window's anchor, or {@link Long#MAX_VALUE} when none. */
  private volatile long pastPointAnchorSlot = Long.MAX_VALUE;

  /**
   * HC21 R3-1: publish, after every commit, rollback and seed, the slot of the anchor of the
   * past-point window of length {@code k} (the {@code (k+1)}-th newest of {@link #retainedPoints}),
   * for a reader that must not take the writer monitor ({@link #pastPointAnchorSlot}). The caller
   * holds the writer monitor.
   */
  public void publishPastPointWindow(int k) {
    if (k <= 0) {
      throw new IllegalArgumentException("k must be positive: " + k);
    }
    pastPointWindow = k;
    publishPastPointAnchor();
  }

  /**
   * HC21 R3-1: the slot of the past-point window's anchor ({@link #publishPastPointWindow}), {@link
   * Long#MAX_VALUE} while there is none (nothing retained, typed priors off, or no window). A
   * volatile read. R4-2: monotone, it never moves back.
   */
  public long pastPointAnchorSlot() {
    return pastPointAnchorSlot;
  }

  private void publishPastPointAnchor() {
    int k = pastPointWindow;
    if (k <= 0) {
      return;
    }
    long slot = Long.MAX_VALUE;
    if (typedPriors) {
      if (history.size() > k) {
        java.util.Iterator<BlockUndo> it = history.descendingIterator();
        BlockUndo b = it.next();
        for (int i = 0; i < k; i++) {
          b = it.next();
        }
        slot = b.point.slot();
      } else if (journalAnchorKnown) {
        slot = journalAnchor.slot();
      } else if (!history.isEmpty()) {
        slot = history.peekFirst().point.slot();
      }
    }
    long prior = pastPointAnchorSlot;
    if (slot != Long.MAX_VALUE && prior != Long.MAX_VALUE && prior > slot) {
      // R4-2: the anchor never moves back, as upstream's immutable tip: a rollback that leaves the
      // chain shorter keeps it, and the window holds fewer points until the chain grows again.
      slot = prior;
    }
    pastPointAnchorSlot = slot;
  }

  /**
   * HC21: switch typed-prior recording off, for good. New frames then record none, the priors
   * already recorded are dropped, and no point can be pinned ({@link #retainedPoints} is empty):
   * the journal costs what it did before HC21. One-way, because a pin's rollback capture reads the
   * priors of frames below it, so typed and untyped frames must never mix while pins exist;
   * switching off while a pin is held is refused for the same reason. {@code on} is accepted only
   * while recording is still on (a no-op). The caller holds the writer monitor.
   *
   * @throws IllegalStateException when switching off while a pin is held, or on again after off
   */
  public void recordTypedPriors(boolean on) {
    if (on) {
      if (!typedPriors) {
        throw new IllegalStateException("typed priors cannot be switched back on");
      }
      return;
    }
    int diagnostic = selfCheckPins == null ? 0 : selfCheckPins.size();
    if (pins.size() > diagnostic) {
      throw new IllegalStateException(
          "typed priors cannot be switched off while "
              + (pins.size() - diagnostic)
              + " pin(s) are held");
    }
    if (selfCheckPins != null) {
      // The pin self-check's own diagnostic pins: nothing is verifiable once priors are off.
      while (!selfCheckPins.isEmpty()) {
        releasePin(selfCheckPins.removeFirst());
      }
      selfCheckRecorded.clear();
    }
    for (BlockUndo b : history) {
      b.dropPriors();
    }
    if (current != null) {
      current.dropPriors();
    }
    typedPriors = false;
    publishPastPointAnchor();
  }

  /** HC21: whether frames record typed priors. */
  public boolean recordsTypedPriors() {
    return typedPriors;
  }

  /**
   * HC21: the points a past-point view can be taken at, oldest first: the journal's anchor (when
   * known) and then every retained frame's point. Empty once typed priors are off ({@link
   * #recordTypedPriors}). The caller holds the writer monitor.
   */
  public List<LedgerPoint> retainedPoints() {
    if (!typedPriors) {
      return List.of();
    }
    List<LedgerPoint> out = new ArrayList<>(history.size() + 1);
    if (journalAnchorKnown) {
      out.add(journalAnchor);
    }
    for (BlockUndo b : history) {
      out.add(b.point);
    }
    return out;
  }

  /**
   * Fold-l0 S3: whether {@code point} is retained — the journal's anchor (when known) or an exact
   * retained frame — without the typed-priors gate ({@link #retainedPoints} returns empty with
   * priors off, but the frames are still journaled: only the per-field priors are dropped). The
   * default node posture runs with priors off, so retention gates that must work there (the live
   * adapter's {@code canRollbackTo}/{@code viewAt}) read this, not {@code retainedPoints}. The
   * caller holds the writer monitor.
   */
  public boolean retainsExactly(LedgerPoint point) {
    if (point == null) {
      return false;
    }
    if (journalAnchorKnown && point.equals(journalAnchor)) {
      return true;
    }
    return journalRetainsExactly(point);
  }

  /**
   * HC21: pin the state at {@code point}, an exact retained point ({@link #retainedPoints}). The
   * pin stays exact while the chain grows, when a rollback orphans its point, and after its frames
   * leave the journal: it keeps what it needs ({@link Pin}). Release it with {@link #releasePin}.
   * The caller holds the writer monitor.
   */
  public Optional<Pin> pinAt(LedgerPoint point) {
    if (point == null || journalK <= 0 || !typedPriors) {
      return Optional.empty();
    }
    boolean retained = journalAnchorKnown && point.equals(journalAnchor);
    for (BlockUndo b : history) {
      retained |= b.point.equals(point);
    }
    if (!retained) {
      return Optional.empty();
    }
    Pin pin = new Pin(this, point);
    pins.add(pin);
    return Optional.of(pin);
  }

  /** HC21: drop {@code pin}; its view must not be read afterwards. The caller holds the monitor. */
  public void releasePin(Pin pin) {
    for (java.util.Iterator<Pin> it = pins.iterator(); it.hasNext(); ) {
      if (it.next() == pin) {
        it.remove();
      }
    }
    pin.closed = true;
    pin.release();
  }

  /** HC21: the number of live pins. */
  public int pinCount() {
    return pins.size();
  }

  /**
   * HC21 F6: the keyed entries the merged prior overlays of the live pins' views copied (on top of
   * the journal's own priors and {@link Pin#heldEntries}). A lock-free read, for a gauge.
   */
  public long pinOverlayEntries() {
    return pinOverlayEntries;
  }

  /**
   * HC21: a read-only {@link LedgerState} answering exactly as this state did at {@code pin}'s
   * point. Valid only while the caller holds the writer monitor (it reads the live maps through an
   * overlay); build a fresh one per reply. Its own caches are empty, its journal is off, and its
   * UTxO stake index refuses reads (no query needs it at a past point).
   */
  public LedgerState viewOf(Pin pin) {
    if (pin.closed) {
      throw new IllegalStateException("pin at " + pin.point + " was released");
    }
    return new LedgerState(this, pin.combined());
  }

  /** One frame's typed priors, kept by the pins that still need it after it left the journal. */
  private record Layer(
      java.util.EnumMap<JField, Map<Object, Object>> keyed,
      java.util.EnumMap<JField, Map<Object, Object>> whole) {}

  /**
   * HC21: a held past point. Its state is {@code view(base) ⊕ fwd}, where {@code base} is a point
   * on the current chain and {@code fwd} holds the values at the pinned point of every key the
   * blocks between {@code base} and it changed (non-empty only after a rollback orphaned the
   * point). {@code view(base)} reads the live state overridden by the priors of every frame above
   * {@code base}: first the frames that already left the journal ({@code evicted}, oldest first),
   * then the retained ones. Memory is what the pin references: the evicted frames' priors (shared
   * between pins) and the captured {@code fwd} values.
   */
  public static final class Pin {
    private final LedgerState owner;
    private final LedgerPoint point;
    private LedgerPoint base;
    private final JournalOverlay fwd = new JournalOverlay();
    private final List<Layer> evicted = new ArrayList<>();
    private boolean closed;

    /** The merged overlay this pin builds for itself while it holds values of its own. */
    private final OverlayCache own = new OverlayCache();

    /**
     * F6: the overlay shared with every pin at the same base that holds nothing of its own ({@code
     * fwd} empty: they read the same state), or {@code null}.
     */
    private SharedOverlay shared;

    private Pin(LedgerState owner, LedgerPoint point) {
      this.owner = owner;
      this.point = point;
      this.base = point;
    }

    /** The pinned point. */
    public LedgerPoint point() {
      return point;
    }

    /** Entries this pin holds beyond the shared journal (captured and evicted priors). */
    public long heldEntries() {
      long n = fwd.entries();
      for (Layer l : evicted) {
        for (Map<Object, Object> m : l.keyed.values()) {
          n += m.size();
        }
        for (Map<Object, Object> m : l.whole.values()) {
          n += m.size();
        }
      }
      return n;
    }

    private boolean above(BlockUndo frame) {
      return frame.point.slot() > base.slot();
    }

    /** The journal dropped {@code frame}: keep its priors if they lie above the base. */
    private void evict(BlockUndo frame) {
      if (above(frame)) {
        evicted.add(new Layer(frame.priors, frame.wholes));
      }
    }

    /**
     * {@code frame} is about to be undone by a rollback to {@code target}. If it belongs to the
     * pinned chain (at or below the base, above the target), record the live value of every key it
     * changed: newer frames are already undone, so the live value is the value at the base.
     */
    private void beforeUndo(BlockUndo frame, LedgerPoint target) {
      if (frame.point.slot() > base.slot() || frame.point.slot() <= target.slot()) {
        return;
      }
      for (Map.Entry<JField, Map<Object, Object>> e : frame.priors.entrySet()) {
        JField f = e.getKey();
        if (fwd.whole.containsKey(f)) {
          continue;
        }
        Map<Object, Object> into = fwd.keyed.computeIfAbsent(f, x -> new HashMap<>());
        for (Object key : e.getValue().keySet()) {
          if (!into.containsKey(key)) {
            into.put(key, owner.currentOf(f, key));
          }
        }
      }
      for (JField f : frame.wholes.keySet()) {
        fwd.whole.putIfAbsent(f, owner.wholeOf(f));
      }
    }

    /** After a rollback to {@code target}: a base above it now lives on the orphaned branch. */
    private void afterRollback(LedgerPoint target) {
      if (base.slot() > target.slot()) {
        base = target;
      }
      dropCache();
    }

    /** Forget this pin's own merged overlay (rebuilt on the next view) and uncount it. */
    private void dropCache() {
      own.drop(owner);
    }

    /** The pin was released: forget its own overlay and stop using the shared one. */
    private void release() {
      dropCache();
      leaveShared();
    }

    private void leaveShared() {
      SharedOverlay s = shared;
      if (s != null) {
        shared = null;
        if (--s.users == 0) {
          s.cache.drop(owner);
          owner.sharedOverlays.remove(s.base);
        }
      }
    }

    /**
     * {@code fwd ⊕ evicted ⊕ retained frames above base}, revalidated against the journal. F6:
     * while {@code fwd} is empty the view depends on the base alone (every pin at a base saw the
     * same evictions: a frame above the base can leave the journal only after the base stopped
     * being pinnable), so the pins at one base share one overlay.
     */
    private JournalOverlay combined() {
      if (fwd.isEmpty()) {
        if (shared != null && !(shared.base.equals(base) && shared.sameEvictions(this))) {
          leaveShared(); // an empty-capture rollback moved the base
        }
        if (shared == null) {
          SharedOverlay s =
              owner.sharedOverlays.computeIfAbsent(base, b -> new SharedOverlay(b, this));
          if (s.sameEvictions(this)) {
            dropCache();
            shared = s;
            shared.users++;
          } else if (s.users == 0) {
            owner.sharedOverlays.remove(base); // R3-3: created for a pin it does not fit
          }
        }
        if (shared != null) {
          return shared.cache.get(this);
        }
      }
      leaveShared();
      return own.get(this);
    }
  }

  /** HC21 F6: the merged overlays shared by the pins at one base (see {@link Pin#combined}). */
  private final Map<LedgerPoint, SharedOverlay> sharedOverlays = new HashMap<>();

  /**
   * HC21 F6: one base's shared merged overlay and how many pins read it. R3-3: the overlay is built
   * from a user's evicted layers, so a pin shares it only while its own evicted layers are the same
   * frames' (by identity): two pins rebased onto one base by a rollback deeper than the journal
   * carry different evictions, and the second keeps its own overlay. The evictions since the
   * overlay was created are appended here as they are to every pin ({@link #commitBlock}).
   */
  private static final class SharedOverlay {
    final LedgerPoint base;
    final OverlayCache cache = new OverlayCache();
    final List<Map<JField, Map<Object, Object>>> evicted = new ArrayList<>();
    int users;

    SharedOverlay(LedgerPoint base, Pin first) {
      this.base = base;
      for (Layer l : first.evicted) {
        evicted.add(l.keyed);
      }
    }

    void evict(BlockUndo frame) {
      if (frame.point.slot() > base.slot()) {
        evicted.add(frame.priors);
      }
    }

    boolean sameEvictions(Pin pin) {
      if (pin.evicted.size() != evicted.size()) {
        return false;
      }
      for (int i = 0; i < evicted.size(); i++) {
        if (pin.evicted.get(i).keyed != evicted.get(i)) {
          return false;
        }
      }
      return true;
    }
  }

  /**
   * HC21: a pin's merged prior overlay ({@code fwd ⊕ evicted ⊕ retained frames above base}) and
   * what it was built against, extended in place while only new frames were appended. Counted into
   * {@link #pinOverlayEntries}. Under the writer monitor.
   */
  private static final class OverlayCache {
    private JournalOverlay cache;
    private BlockUndo top;
    private int topNotes;
    private long rollbacks = -1;

    /** The cache's entries as last counted into {@link LedgerState#pinOverlayEntries}. */
    private long counted;

    void drop(LedgerState owner) {
      cache = null;
      recount(owner);
    }

    /** Bring {@link LedgerState#pinOverlayEntries} in line with this cache. */
    private void recount(LedgerState owner) {
      long now = cache == null ? 0 : cache.copiedEntries();
      if (now != counted) {
        owner.pinOverlayEntries += now - counted;
        counted = now;
      }
    }

    /** The overlay for {@code pin}'s base, {@code fwd} and evicted layers. */
    JournalOverlay get(Pin pin) {
      LedgerState owner = pin.owner;
      if (cache != null && rollbacks == owner.rollbacks) {
        // Frames appended since the cache was built (and the cached top frame again if it gained
        // notes since: merging a frame twice is idempotent). They have the lowest precedence.
        List<BlockUndo> newer = new ArrayList<>();
        boolean found = false;
        for (java.util.Iterator<BlockUndo> it = owner.history.descendingIterator();
            it.hasNext(); ) {
          BlockUndo b = it.next();
          if (top != null && b == top) {
            found = true;
            if (b.notes != topNotes) {
              newer.add(b);
            }
            break;
          }
          if (!pin.above(b)) {
            found = top == null; // reached the base: complete only if nothing was cached
            break;
          }
          newer.add(b);
        }
        if (!found && top == null) {
          found = true; // every retained frame is above the base and none was cached
        }
        if (found) {
          for (int i = newer.size() - 1; i >= 0; i--) {
            cache.mergeUnder(newer.get(i).priors, newer.get(i).wholes);
          }
          retop(pin);
          recount(owner);
          return cache;
        }
      }
      JournalOverlay c = new JournalOverlay();
      c.mergeUnder(pin.fwd);
      for (Layer l : pin.evicted) {
        c.mergeUnder(l.keyed, l.whole);
      }
      for (BlockUndo b : owner.history) {
        if (pin.above(b)) {
          c.mergeUnder(b.priors, b.wholes);
        }
      }
      cache = c;
      rollbacks = owner.rollbacks;
      retop(pin);
      recount(owner);
      return cache;
    }

    private void retop(Pin pin) {
      LedgerState owner = pin.owner;
      BlockUndo t = owner.history.isEmpty() ? null : owner.history.peekLast();
      if (t != null && !pin.above(t)) {
        t = null;
      }
      if (t != null) {
        top = t;
        topNotes = t.notes;
      }
    }
  }

  /** HC21: the view constructor — see {@link #viewOf}. */
  @SuppressWarnings("unchecked")
  private LedgerState(LedgerState live, JournalOverlay o) {
    delegations = o.map(live.delegations, JField.DELEGATIONS);
    registeredStake = o.set(live.registeredStake, JField.REGISTERED_STAKE);
    stakeDeposits = o.map(live.stakeDeposits, JField.STAKE_DEPOSITS);
    bootstrapStakeDeposits = o.map(live.bootstrapStakeDeposits, JField.BOOTSTRAP_STAKE_DEPOSITS);
    drepDeposits = o.map(live.drepDeposits, JField.DREP_DEPOSITS);
    // DEBUG-EPOCHSTATE gate 1: past-point views read the retained anchors through the overlay
    // like every other journaled map; without this the view serves the live (post-drop) map.
    drepAnchors = o.map(live.drepAnchors, JField.DREP_ANCHORS);
    registeredPools = o.map(live.registeredPools, JField.REGISTERED_POOLS);
    seededStakePoolIds =
        live.seededStakePoolIds == null
            ? null
            : Collections.unmodifiableSet(live.seededStakePoolIds);
    poolParams = o.map(live.poolParams, JField.POOL_PARAMS);
    currentPoolParams = o.map(live.currentPoolParams, JField.CURRENT_POOL_PARAMS);
    poolLeiosKeys = o.map(live.poolLeiosKeys, JField.POOL_LEIOS_KEYS);
    poolRegistrationEpochs = o.map(live.poolRegistrationEpochs, JField.POOL_REGISTRATION_EPOCHS);
    w42BlsStamps = o.map(live.w42BlsStamps, JField.W42_BLS_STAMPS);
    drepDelegators = o.map(live.drepDelegators, JField.DREP_DELEGATORS);
    stakeDRep = o.map(live.stakeDRep, JField.STAKE_DREP);
    clearedDrepDelegation = o.set(live.clearedDrepDelegation, JField.CLEARED_DREP_DELEGATION);
    pendingRetirements = o.map(live.pendingRetirements, JField.PENDING_RETIREMENTS);
    futureStakePools = o.map(live.futureStakePools, JField.FUTURE_STAKE_POOLS);
    // Peer-discovery hints, not journaled and not part of the checkpoint: served live.
    poolRelays = Collections.unmodifiableMap(live.poolRelays);
    stake =
        new IncrementalStake(
            o.map(live.stake.byCredential(), JField.STAKE_BY_CREDENTIAL),
            o.map(live.stake.byPointer(), JField.STAKE_BY_POINTER));
    stakePointers = o.map(live.stakePointers, JField.STAKE_POINTERS);
    pointerByCredential = o.map(live.pointerByCredential, JField.POINTER_BY_CREDENTIAL);
    poolDeposits = o.map(live.poolDeposits, JField.POOL_DEPOSITS);
    stagedRewardParams =
        new java.util.TreeMap<>(o.map(live.stagedRewardParams, JField.STAGED_REWARD_PARAMS));
    rewardBalances = o.map(live.rewardBalances, JField.REWARD_BALANCES);
    blocksThisEpoch = o.map(live.blocksThisEpoch, JField.BLOCKS_THIS_EPOCH);
    blocksPrevEpoch = o.map(live.blocksPrevEpoch, JField.BLOCKS_PREV_EPOCH);
    proposalDeposits = o.map(live.proposalDeposits, JField.PROPOSAL_DEPOSITS);
    pointerStakeActive = (Boolean) o.scalar(Scalar.POINTER_STAKE_ACTIVE, live.pointerStakeActive);
    drepDelegationMajor =
        (Integer) o.scalar(Scalar.DREP_DELEGATION_MAJOR, live.drepDelegationMajor);
    Object snaps = o.scalar(Scalar.SNAPSHOTS, live.scalarOf(Scalar.SNAPSHOTS));
    snapshots =
        snaps == null || snaps == JournalOverlay.ABSENT
            ? null
            : new StakeSnapshots(
                ((SnapshotsValue) snaps).mark(),
                ((SnapshotsValue) snaps).set(),
                ((SnapshotsValue) snaps).go(),
                ((SnapshotsValue) snaps).epoch());
    pots = (Pots) o.scalar(Scalar.POTS, live.pots);
    pendingTreasuryDonation =
        (Long) o.scalar(Scalar.PENDING_TREASURY_DONATION, live.pendingTreasuryDonation);
    poolDeposit = (Long) o.scalar(Scalar.POOL_DEPOSIT, live.poolDeposit);
    keyDeposit = (Long) o.scalar(Scalar.KEY_DEPOSIT, live.keyDeposit);
    rewardParams = (RewardParams) o.scalar(Scalar.REWARD_PARAMS, live.rewardParams);
    govActionLifetime = (Long) o.scalar(Scalar.GOV_ACTION_LIFETIME, live.govActionLifetime);
    rewardFeeSnapshot = (Long) o.scalar(Scalar.REWARD_FEE_SNAPSHOT, live.rewardFeeSnapshot);
    registeredPoolsVersion = live.registeredPoolsVersion;
    accountsVersion = live.accountsVersion;
    leiosPrototype = live.leiosPrototype;
    strictTreasury = live.strictTreasury;
    withdrawalOverdrawals = live.withdrawalOverdrawals;
    withdrawalMismatches = live.withdrawalMismatches;
    withdrawalMismatchDelta = live.withdrawalMismatchDelta;
  }

  // ---- HC21: pin self-check (tests and diagnostics; default off) --------------------------------

  /**
   * HC21 self-check, {@code -Dcardano.bean.ledger.pinSelfCheck=true} (default off; tests turn it
   * on). Before each journaled block it records the state the block starts from; after each commit
   * it checks that a fresh pin at that point reads exactly that state (every mutation of a
   * journaled field left its typed prior), and keeps a bounded set of pins whose views it re-checks
   * after every commit and rollback (eviction, orphaning and cache revalidation). A mismatch is
   * recorded in {@link #pinSelfCheckFailures} and thrown as an {@link AssertionError}.
   */
  static volatile boolean pinSelfCheck = Boolean.getBoolean("cardano.bean.ledger.pinSelfCheck");

  /** HC21: test probe told the caller ({@code method:line}) of every undo record; null off. */
  static volatile java.util.function.Consumer<String> undoSiteProbe;

  static final java.util.concurrent.atomic.AtomicLong pinSelfChecks =
      new java.util.concurrent.atomic.AtomicLong();
  static final List<String> pinSelfCheckFailures = Collections.synchronizedList(new ArrayList<>());

  private static final int SELF_CHECK_PINS = 24;

  /** Self-check only: the anchor named for a journal whose first block's parent is unknown. */
  private static final LedgerPoint SELF_CHECK_ANCHOR =
      new LedgerPoint(Long.MIN_VALUE, new byte[32]);

  private Map<LedgerPoint, Fingerprint> selfCheckRecorded;
  private ArrayDeque<Pin> selfCheckPins;

  private static final StackWalker WALKER = StackWalker.getInstance();

  /**
   * Remember the caller ({@code method:line}) of an undo record on {@code frame}; the self-check
   * reports it to {@link #undoSiteProbe} once a pin verified the frame's typed priors.
   */
  private void probeUndoSite(BlockUndo frame) {
    if (undoSiteProbe == null || frame == null) {
      return;
    }
    String site =
        WALKER.walk(
            frames ->
                frames
                    .skip(2)
                    .findFirst()
                    .map(f -> f.getMethodName() + ":" + f.getLineNumber())
                    .orElse("?"));
    if (frame.sites == null) {
      frame.sites = new ArrayList<>();
    }
    frame.sites.add(site);
  }

  /** Report the sites of every frame above {@code slot}: a pin below them was just verified. */
  private void reportVerifiedSites(long slot) {
    java.util.function.Consumer<String> probe = undoSiteProbe;
    if (probe == null) {
      return;
    }
    for (BlockUndo b : history) {
      if (b.point.slot() > slot && b.sites != null) {
        b.sites.forEach(probe);
        b.sites.clear();
      }
    }
  }

  /** What a pin must reproduce: the checkpoint bytes and the stake maps the checkpoint omits. */
  private record Fingerprint(
      String checkpoint,
      Map<Credential, Long> byCredential,
      Map<Addresses.StakePointer, Long> byPointer) {}

  private static Fingerprint fingerprint(LedgerState s) {
    String checkpoint;
    try {
      checkpoint = HEX.formatHex(LedgerStateCheckpointCodec.encode(s.snapshot()));
    } catch (RuntimeException unencodable) {
      checkpoint =
          "unencodable: " + unencodable.getClass().getName() + ": " + unencodable.getMessage();
    }
    return new Fingerprint(
        checkpoint, new HashMap<>(s.stake.byCredential()), new HashMap<>(s.stake.byPointer()));
  }

  /** Self-check: mutations outside a journaled block (a fixture's direct tick or seed). */
  static final java.util.concurrent.atomic.AtomicLong pinSelfCheckInvalidations =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * A journaled field changed outside any block frame: no frame recorded it, so neither a rollback
   * nor a pin can reproduce the states recorded before it. The self-check forgets them (it asserts
   * only over fully journaled histories); production folds every mutation inside a frame.
   */
  private void selfCheckInvalidate() {
    if (selfCheckRecorded == null) {
      return;
    }
    pinSelfCheckInvalidations.incrementAndGet();
    selfCheckRecorded.clear();
    while (!selfCheckPins.isEmpty()) {
      releasePin(selfCheckPins.removeFirst());
    }
  }

  private void selfCheckRecord(LedgerPoint point) {
    if (selfCheckRecorded == null) {
      selfCheckRecorded = new HashMap<>();
      selfCheckPins = new ArrayDeque<>();
    }
    selfCheckRecorded.put(point, fingerprint(this));
  }

  private void selfCheckAfterCommit(LedgerPoint committed, LedgerPoint parent) {
    if (selfCheckRecorded == null || committed == null || parent == null) {
      return;
    }
    Optional<Pin> fresh = pinAt(parent);
    if (fresh.isPresent()) {
      try {
        selfCheckPin(fresh.get(), "fresh pin after the block at " + committed);
      } finally {
        releasePin(fresh.get());
      }
      Optional<Pin> held = pinAt(parent);
      held.ifPresent(selfCheckPins::addLast);
      while (selfCheckPins.size() > SELF_CHECK_PINS) {
        releasePin(selfCheckPins.removeFirst());
      }
    }
    selfCheckHeld("after the block at " + committed);
    long verifiedBelow = parent.slot();
    for (Pin pin : selfCheckPins) {
      verifiedBelow = Math.min(verifiedBelow, pin.base.slot());
    }
    if (fresh.isPresent()) {
      reportVerifiedSites(verifiedBelow);
    }
  }

  private void selfCheckAfterRollback(LedgerPoint target) {
    if (selfCheckRecorded == null) {
      return;
    }
    Fingerprint atTarget = selfCheckRecorded.get(target);
    if (atTarget != null && !atTarget.equals(fingerprint(this))) {
      selfCheckFail("the live state after the rollback to " + target + " differs from its record");
    }
    selfCheckHeld("after the rollback to " + target);
  }

  private void selfCheckHeld(String when) {
    for (Pin pin : selfCheckPins) {
      selfCheckPin(pin, "held pin " + when);
    }
  }

  private void selfCheckPin(Pin pin, String what) {
    Fingerprint expected = selfCheckRecorded.get(pin.point());
    if (expected == null) {
      return;
    }
    pinSelfChecks.incrementAndGet();
    Fingerprint actual = fingerprint(viewOf(pin));
    if (!expected.equals(actual)) {
      selfCheckFail(
          what
              + ": the view at "
              + pin.point()
              + " differs from the state recorded"
              + " there"
              + (expected.checkpoint().equals(actual.checkpoint()) ? " (stake maps)" : ""));
    }
  }

  private static void selfCheckFail(String message) {
    pinSelfCheckFailures.add(message);
    throw new AssertionError("HC21 pin self-check: " + message);
  }

  // ---- bounded per-block undo log (plan item 4) -----------------------------------------------

  /**
   * Enable the rollback undo log, keeping the last {@code k} blocks (the Praos maximum rollback).
   * Off by default — seeding and unit tests do not journal. Idempotent re-enabling just updates the
   * bound.
   */
  public void enableJournal(int k) {
    this.journalK = k;
  }

  /** Record the exact bootstrap point before opening any block frames. */
  public void seedHistoryPoint(LedgerPoint point) {
    if (current != null || !history.isEmpty()) {
      throw new IllegalStateException("Cannot seed the history point after journaling has started");
    }
    historyFloor = point;
    refreshHistoryBound();
  }

  private void refreshHistoryBound() {
    oldestRetainedSlot =
        historyFloor != null
            ? historyFloor.slot()
            : history.isEmpty() ? Long.MAX_VALUE : history.peekFirst().point.slot();
  }

  /**
   * A <b>savepoint inside the open block frame</b>: the number of inverse closures recorded so far,
   * or {@code -1} when no frame is open (journaling disabled — seeding / boot replay / unit tests).
   * Paired with {@link #undoToMark}, this lets a caller make one transaction's fold all-or-nothing
   * <em>within</em> a block without abandoning the whole block: the stake fold is best-effort per
   * transaction, and a transaction that throws <em>mid-mutation</em> would otherwise be committed
   * half-applied — strictly worse for σ than not applying it at all.
   */
  public int undoMark() {
    return current == null ? -1 : current.undos.size();
  }

  /**
   * Unwind the open block frame back to {@code mark} (LIFO, exactly as {@link #rollbackTo} unwinds
   * a whole block), discarding the reversed closures so the frame stays a faithful inverse of what
   * remains applied. Returns {@code true} when the unwind happened, {@code false} when it could not
   * (no open frame, or a {@code mark} that does not belong to the open frame) — the caller must
   * then treat the mutations as permanent and report them as such.
   */
  public boolean undoToMark(int mark) {
    if (current == null || mark < 0 || mark > current.undos.size()) {
      return false;
    }
    for (int i = current.undos.size() - 1; i >= mark; i--) {
      current.undos.get(i).run();
    }
    current.undos.subList(mark, current.undos.size()).clear();
    return true;
  }

  /**
   * The σ-fold census — how many transactions the stake folds (boot replay + live follow) failed to
   * apply and therefore dropped. It lives on the state itself so both folds share one running total
   * and the boot replay's drops stay visible on the live node's status lines. See {@link
   * SigmaFoldCensus} for what a dropped body actually costs σ.
   */
  public SigmaFoldCensus sigmaFoldCensus() {
    return sigmaFoldCensus;
  }

  /**
   * Open a new block's undo frame; all mutations until {@link #commitBlock} record their inverse
   * into it. A no-op when journaling is disabled. The caller (the follow loop) brackets each
   * block's mutations — including the epoch tick — with begin/commit.
   *
   * <p><b>A1/STATE-01:</b> a still-open frame here means a prior block's mutations were neither
   * committed nor rolled back — a decode/sink throw between {@code beginBlock} and {@link
   * #commitBlock} on the single-peer follow path. Silently overwriting it (the old behaviour) would
   * discard its inverse ops and make the partially-applied block impossible to undo. Reject it so
   * an abandoned frame is <em>unrepresentable</em>: the caller must {@link #commitBlock} or {@link
   * #rollbackTo} before opening the next block.
   */
  public void beginBlock(LedgerPoint point) {
    beginBlock(point, null);
  }

  /**
   * As {@link #beginBlock(LedgerPoint)}, naming the point the block is applied on, so the journal
   * knows its anchor (HC21: the oldest point a past-point view can be taken at).
   */
  public void beginBlock(LedgerPoint point, LedgerPoint parent) {
    if (journalK > 0 && current == null && history.isEmpty() && !journalAnchorKnown) {
      journalAnchor = parent;
      journalAnchorKnown = parent != null;
    }
    if (pinSelfCheck
        && journalK > 0
        && current == null
        && history.isEmpty()
        && !journalAnchorKnown) {
      // Self-check only: name the state before the first frame, so the first block is verified.
      journalAnchor = SELF_CHECK_ANCHOR;
      journalAnchorKnown = true;
    }
    LedgerPoint before =
        history.isEmpty() ? (journalAnchorKnown ? journalAnchor : null) : history.peekLast().point;
    if (pinSelfCheck && journalK > 0 && current == null && before != null) {
      selfCheckRecord(before);
    }
    beginFrame(point);
    if (current != null) {
      current.parent = parent != null ? parent : before;
    }
  }

  private void beginFrame(LedgerPoint point) {
    if (journalK > 0) {
      if (current != null) {
        throw new IllegalStateException(
            "beginBlock: an undo frame at "
                + current.point
                + " is still open (missing commitBlock/rollbackTo) — refusing to overwrite it");
      }
      current = new BlockUndo(point, typedPriors);
    } else {
      // A fold without inverse deltas cannot preserve the seeded historical state.
      historyFloor = null;
      refreshHistoryBound();
    }
  }

  /** Close the open block's undo frame and bound the history to the last {@code k} blocks. */
  public void commitBlock() {
    if (current != null) {
      history.addLast(current);
      while (history.size() > journalK) {
        BlockUndo evicted = history.removeFirst();
        historyFloor = evicted.point;
        for (Pin pin : pins) {
          pin.evict(evicted);
        }
        for (SharedOverlay shared : sharedOverlays.values()) {
          shared.evict(evicted);
        }
        journalAnchor = evicted.point;
        journalAnchorKnown = true;
      }
      LedgerPoint committed = current.point;
      LedgerPoint committedParent = current.parent;
      current = null;
      refreshHistoryBound();
      publishPastPointAnchor();
      if (pinSelfCheck) {
        selfCheckAfterCommit(committed, committedParent);
      }
    }
  }

  /**
   * Roll back precisely to {@code point}: undo every block strictly newer than it (and any open
   * frame), restoring the cert/stake/pots/reward/snapshot state bit-for-bit. Undoing within a block
   * runs its inverse closures LIFO, so a key touched several times in one block restores its
   * pre-block value. A rollback deeper than the kept {@code k} blocks undoes all it can (a deeper
   * reorg cannot occur under Praos).
   */
  public void rollbackTo(LedgerPoint point) {
    if (current != null) {
      undo(current);
      current = null;
    }
    boolean undone = false;
    BlockUndo oldestUndone = null;
    while (!history.isEmpty() && history.peekLast().point.slot() > point.slot()) {
      BlockUndo frame = history.peekLast();
      for (Pin pin : pins) {
        pin.beforeUndo(frame, point);
      }
      oldestUndone = history.removeLast();
      undo(oldestUndone);
      undone = true;
    }
    if (undone) {
      rollbacks++;
      for (Pin pin : pins) {
        pin.afterRollback(point);
      }
      for (SharedOverlay shared : sharedOverlays.values()) {
        shared.cache.drop(this); // stale: rebuilt by its next view
      }
      if (history.isEmpty()) {
        // F8.4: every frame is undone, so the state is at the oldest undone frame's parent. That is
        // the target unless the target lay below the journal (deeper than k), where naming the
        // target would label a state the journal is not at.
        LedgerPoint at = oldestUndone.parent;
        journalAnchor = at != null && at != SELF_CHECK_ANCHOR ? at : point; // unknown: as before
        journalAnchorKnown = true;
      }
      if (pinSelfCheck) {
        selfCheckAfterRollback(point);
      }
      publishPastPointAnchor();
    }
    refreshHistoryBound();
  }

  /** The point of the scratch frame {@link #dryRun} opens. It is never committed. */
  private static final LedgerPoint DRY_RUN_POINT = new LedgerPoint(Long.MAX_VALUE, new byte[0]);

  /**
   * Run {@code transition} on this state, evaluate {@code read} on the result, and undo the
   * transition: the state the caller gets back is the state it handed in. The transition runs
   * inside a scratch undo frame that is never committed. That frame is the same inverse log a reorg
   * and an aborted block use, so the code that crosses an epoch boundary during a fold can be run
   * here to read the state <em>after</em> the boundary without the state having moved (FS-J2: the
   * block judge needs that state for the first block of an epoch, which the fold ticks into only
   * while it applies that block).
   *
   * <p>Every answer must be copied out inside {@code read}: the state it reads is gone when this
   * method returns.
   *
   * <p><b>What is put back.</b> Everything the journal records, and the pool relay hints, which a
   * boundary writes outside the journal when it activates a staged re-registration ({@code
   * putPoolParams}; see {@link Snapshot} on why they are not rolled back elsewhere). <b>What is
   * not:</b> {@link #accountsVersion()}, by its own contract a transition counter that also
   * advances on the reverse transition. It is in no checkpoint, and nothing may use it as a gate.
   * {@code registeredPoolsVersion} is bumped by a view in the same way; both counters only
   * invalidate caches.
   *
   * <p>A throw from {@code transition} or {@code read} is rethrown after the undo.
   *
   * @return the value {@code read} returned; empty, with nothing run, when journaling is off (then
   *     nothing could be undone) or a block frame is open (then this is not between two blocks)
   */
  public <R> Optional<R> dryRun(Runnable transition, java.util.function.Supplier<R> read) {
    if (journalK <= 0 || current != null) {
      return Optional.empty();
    }
    Map<String, List<Relay>> priorRelays = new HashMap<>(poolRelays);
    // Q8: the diagnostic counter is not journalled; a closure folded by a view must not count.
    long priorOverdrawals = withdrawalOverdrawals;
    long priorMismatches = withdrawalMismatches;
    long priorMismatchDelta = withdrawalMismatchDelta;
    current = new BlockUndo(DRY_RUN_POINT, typedPriors);
    try {
      transition.run();
      return Optional.ofNullable(read.get());
    } finally {
      undo(current);
      current = null;
      withdrawalOverdrawals = priorOverdrawals;
      withdrawalMismatches = priorMismatches;
      withdrawalMismatchDelta = priorMismatchDelta;
      poolRelays.clear();
      poolRelays.putAll(priorRelays);
    }
  }

  /**
   * L-TRACK: does the undo journal <em>prove</em> that {@code point} was never folded? Every block
   * folded while journaling is on leaves a committed frame, and the journal keeps the newest {@code
   * k}; so strictly above the oldest retained frame the journal is complete, and a point absent
   * from it is novel. At or below that frame (or with journaling off, or before the first frame)
   * the evidence is gone and the answer is {@code false} — deep catch-up re-delivery and a novel
   * block look the same there. Mirrors {@code SnapshotUtxoLsm.withinRollbackWindow} plus {@code
   * alreadyApplied}.
   */
  public boolean journalProvesNovel(LedgerPoint point) {
    if (journalK <= 0 || history.isEmpty() || point.slot() <= history.peekFirst().point.slot()) {
      return false;
    }
    for (BlockUndo block : history) {
      if (block.point.equals(point)) {
        return false;
      }
    }
    return true;
  }

  /**
   * True while {@code point} is still inside the bounded undo journal's retained window — the same
   * condition {@link #lookupAt}/{@link #certStateAt} need to find it, without paying for their O(k)
   * walk. K-KPARAM / WS33 stale-pin review (reward/cert-history class): {@code
   * BlockValidator.captureParentFork} pins a reward or cert lookup at MONITOR hand-off, but the
   * async worker evaluates it later, well after the fold thread may have evicted that exact point —
   * this lets the caller ask BEFORE that lookup fails and gets mis-reported as a divergence,
   * exactly as {@code SnapshotUtxoLsm.parentPinStale} lets the UTxO pin ask before falling through
   * to a settled store that has moved on. The seed and newest evicted point are included: all
   * retained inverse deltas reconstruct that floor even though it has no frame of its own.
   */
  public boolean journalRetains(LedgerPoint point) {
    return point != null && point.slot() >= oldestRetainedSlot;
  }

  /**
   * WS57 L2b: the EXACT retention {@link #lookupAt}/{@link #certStateAt} actually need — {@code
   * point}'s (slot, hash) identity present in the journal, not merely its slot number inside the
   * window. {@link #journalRetains} above is a cheap slot-only pre-check that reads {@code true}
   * whenever {@code point}'s SLOT is in range even when a reorg replaced that exact block: {@code
   * rollbackTo} removes the reorged-away frame from {@link #history} (so the fast check's window
   * moves on with new content), but {@code oldestRetainedSlot} can still be at or below the old
   * point's slot once the replacement chain has committed enough blocks — the fast check then says
   * "retained" for a point that is not actually in {@link #history} any more. A caller that already
   * suspects the pin crossed a reorg (its point is no longer the live tip) must confirm with this
   * O(k) walk before trusting a "not stale" answer from the fast check; {@link #lookupAt} and
   * {@link #certStateAt} pay this walk unconditionally, so this agrees with what they will actually
   * find.
   */
  public boolean journalRetainsExactly(LedgerPoint point) {
    if (point == null) {
      return false;
    }
    if (point.equals(historyFloor)) {
      return true;
    }
    for (BlockUndo block : history) {
      if (block.point.equals(point)) {
        return true;
      }
    }
    return false;
  }

  private void undo(BlockUndo block) {
    for (int i = block.undos.size() - 1; i >= 0; i--) {
      block.undos.get(i).run();
    }
  }
}
