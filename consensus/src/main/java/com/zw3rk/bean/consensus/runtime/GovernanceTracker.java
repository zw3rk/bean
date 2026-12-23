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
package com.zw3rk.bean.consensus.runtime;

import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.DRepActivity;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.util.Set;

/**
 * A {@link BlockSink} that keeps the on-chain governance state current with the followed chain —
 * the first live-wiring step (increment 6a) of the live-pparams enactment milestone ({@code
 * lode/plan/conway-governance-pparam-enactment.md}). As each block is applied it folds every
 * <em>valid</em> transaction's governance ({@link Governance#fromTxBody} → {@link GovState}) and
 * vote-delegation certificates ({@link DelegationCerts#fromTxBody} → {@link VoteDelegationState})
 * into the running state, so the (already unit-tested) RATIFY/ENACT engine has live inputs.
 *
 * <p><b>One fold, every route the transactions take</b> (L-GOV). "Each block" means every block
 * bean parses — Conway <em>and</em> Dijkstra, whichever body shape it carries — and, on a Leios
 * net, the transaction closure of the Endorser Block a ranking block anchors or certifies. A
 * Conway-only era gate froze this view at the Conway tip while the UTxO and CertState folds kept
 * advancing across the fork, and an EB closure that never reached this sink left certified-EB
 * proposals and votes out of the view the node serves and ratifies from. See {@link
 * #applyBlock(LedgerPoint, byte[], java.util.List)} for both halves and for why the era gate alone
 * is not the fix.
 *
 * <p>Only {@code is_valid = true} transactions are folded: a phase-2-failed transaction has its
 * collateral consumed but its body's effects — including any proposals/votes/certificates — are not
 * applied.
 *
 * <p><b>Mutable state behind a synchronization contract</b> (mirroring the live UTxO state): the
 * follow loop applies blocks on one thread; queries may read on others, so every method is {@code
 * synchronized}. Application is idempotent per chain point — a re-fetch/re-apply after a transient
 * follow failure (the reconnect path) must not double-table a proposal or double-record a vote.
 *
 * <p><b>Precise rollback (Stage B2), delta-based (#28).</b> We keep a bounded history (the last
 * {@code maxHistory} blocks, ≥ {@code k}) of <em>undo deltas</em> — not full {@link
 * GovState}/{@link VoteDelegationState} snapshots. An earlier revision assumed a per-block
 * checkpoint was "just a pair of references — cheap", which missed that both types copy-on-write
 * their outer maps in full on every fold that touches them, so retaining {@code k} full snapshots
 * pinned {@code k} full copies of the state: a live mainnet heap histogram showed exactly this —
 * 2160 checkpoints (correctly bounded to {@code k}) but 50.6M retained {@code LinkedHashMap$Entry}
 * (~2GB), growing with the governance/delegation state forever. See {@link Checkpoint} for the fix.
 * A reorg's {@link #rollbackTo} replays the deltas above the target newest→oldest to reconstruct
 * the exact state at (or just before) the common ancestor, so a reorg reverts governance state
 * precisely — the gap that previously blocked serving from this state across a reorg (plan {@code
 * lode/plan/chain-selection-multi-peer.md} §B2). A rollback below the bounded history (a &gt;
 * {@code k} reorg, which the {@code ChainDb}/{@code ReorgCoordinator} already refuse) restores the
 * seed state. The DRep-stake and committee <em>membership</em> inputs to enactment come from
 * elsewhere (a snapshot's pulser, or the Conway genesis); this tracker owns the governance,
 * vote-delegation and committee hot-key accumulators — everything RATIFY needs that is folded off
 * the chain.
 */
public final class GovernanceTracker implements BlockSink {

  private static final System.Logger LOG = System.getLogger(GovernanceTracker.class.getName());

  /**
   * Reorgs never exceed {@code k} (2160); a history this deep always covers a coordinated reorg.
   */
  private static final int DEFAULT_HISTORY_DEPTH = 2160;

  /**
   * One checkpoint's <b>undo delta</b> (#28): for every governance id / staker / DRep credential
   * touched by the folds since the previous checkpoint, the value it held immediately before. This
   * is the undo-log idiom already used elsewhere for precise-but-bounded rollback — the nonce
   * engine ({@code FromGenesisEpochNonce.Step}) and the UTxO single-peer below-frontier rollback
   * ({@code SnapshotUtxoLsm.FoldUndo}) — applied here in place of retaining the full post-fold
   * {@link GovState}/{@link VoteDelegationState}. A delta only needs the keys TOUCHED by its
   * block(s), so retention is bounded by governance/delegation TRAFFIC across the retained window,
   * not by state size × {@code maxHistory} (see the class Javadoc for the mainnet evidence this
   * fixes).
   *
   * <p>{@code Optional.empty()} for a touched id/staker/DRep means it did not exist immediately
   * before this checkpoint's folds (undo ⇒ remove it); {@code Optional.of(v)} means undo restores
   * it to {@code v}. Votes use an already-copied, immutable {@code Map<Voter,Vote>} directly — an
   * empty map is the "did not exist" case, mirroring {@link GovState#votesFor} (which returns
   * {@code Map.of()} for an action with no votes).
   */
  private record Checkpoint(
      LedgerPoint point,
      java.util.Map<Governance.GovActionId, java.util.Optional<Governance.ProposalProcedure>>
          priorTabled,
      java.util.Map<Governance.GovActionId, java.util.Optional<GovState.ProposalMeta>> priorMeta,
      java.util.Map<Governance.GovActionId, java.util.Map<Governance.Voter, Governance.Vote>>
          priorVotes,
      java.util.Map<Credential, java.util.Optional<DelegationCerts.DRep>> priorDelegations,
      java.util.Map<Credential, Boolean> priorRegistered,
      java.util.Map<Credential, Set<Credential>> priorDrepDelegs,
      // NDC-4 committee: the entry immediately before this checkpoint's folds. The outer Optional
      // is "was there an entry": empty means the cold credential had never authorised (undo
      // removes it); present holds the entry itself, whose own Optional is the hot credential or,
      // when empty, the CommitteeMemberResigned marker.
      java.util.Map<Credential, java.util.Optional<java.util.Optional<Credential>>>
          priorCommitteeHot,
      // DEBUG-EPOCHSTATE: the resignation-anchor bytes immediately before this checkpoint's
      // folds (empty = it held no anchor; undo removes the entry). The anchor twin of
      // priorCommitteeHot.
      java.util.Map<Credential, java.util.Optional<byte[]>> priorCommitteeAnchors,
      // WS48 L2: the committee credentials folded by the ranking block AFTER the tick (the
      // post-tick side), as of this checkpoint. Only these are exempt from the epoch-boundary
      // committee prune: a pre-tick EB-closure authorization for a non-member must not shield
      // the key. The undo map above keeps the pre-block values for rollback.
      java.util.Set<Credential> postTickCommitteeHot,
      // #6379: the stake-pool votes folded by this checkpoint's block AFTER its epoch tick, per
      // action. Upstream EPOCH/POOLREAP runs before the crossing block's body, so these votes were
      // cast after the reap and the boundary prune must keep them (the postTickCommitteeHot twin).
      java.util.Map<Governance.GovActionId, java.util.Set<Governance.Voter>> postTickPoolVotes,

      // L-GOVPRUNE: the whole GovState immediately before a boundary prune at this point, or null.
      // The deltas above restore every pruned id's CONTENT; this restores its POSITION. GovState is
      // insertion-ordered and RATIFY breaks priority ties by tabling order, so a pruned proposal
      // re-appended at the end by a rollback would be ratified in the wrong order. Retained only
      // while this checkpoint is (at most one epoch boundary per k blocks), shared structure.
      GovState prePrune,
      // WS37 L1: the enacted major immediately before this checkpoint changed it, or null. A
      // rollback below this checkpoint restores it, as upstream restores the whole pre-EPOCH
      // state (the major is part of the pparams HARDFORK compares).
      Integer priorMajor,
      // The DRep expiries and the dormant-epoch counter immediately before this checkpoint's block
      // changed them, or null when it did not. The value is persistent (DRepActivity), so keeping
      // it costs what the block touched; a rollback below this checkpoint puts it back whole.
      DRepActivity priorDRepActivity) {}

  private final GovState seedGovState;
  private final VoteDelegationState seedDelegationState;
  private final int maxHistory;
  private final java.util.Deque<Checkpoint> history = new java.util.ArrayDeque<>();

  /**
   * The exact seeded anchor, advanced to the newest checkpoint dropped off the front of {@link
   * #history}, or null when no seed point is known and no checkpoint has been dropped. The oldest
   * retained undo delta holds the values its block replaced, so undoing every retained delta gives
   * the state at this point: a
   * rollback is exact down to it (N11: on mainnet the block exactly {@code k} below the tip, which
   * the chain store still allows) and no further.
   */
  private LedgerPoint historyFloor;

  // ---- Pending undo delta, accumulated since the last commitCheckpoint (#28) --------------------
  // First touch wins (computeIfAbsent): the captured value is the one as of the LAST checkpoint
  // even
  // when several applyBlock/applyTxBody folds land before the next commitCheckpoint — exactly the
  // fold-then-commit rhythm the unit tests below drive (several applyTxBody calls, one
  // commitCheckpoint), and within one applyBlock, one block's worth of transactions.
  private java.util.Map<Governance.GovActionId, java.util.Optional<Governance.ProposalProcedure>>
      pendingTabled = new java.util.LinkedHashMap<>();
  private java.util.Map<Governance.GovActionId, java.util.Optional<GovState.ProposalMeta>>
      pendingMeta = new java.util.LinkedHashMap<>();
  private java.util.Map<Governance.GovActionId, java.util.Map<Governance.Voter, Governance.Vote>>
      pendingVotes = new java.util.LinkedHashMap<>();
  private java.util.Map<Credential, java.util.Optional<DelegationCerts.DRep>> pendingDelegations =
      new java.util.LinkedHashMap<>();
  private java.util.Map<Credential, Boolean> pendingRegistered = new java.util.LinkedHashMap<>();

  /**
   * Pre-fold {@code drepDelegs} for each credentialed DRep this window touches. A rollback restores
   * these sets. It does not rebuild them from the account map: during major 9 a staker can sit in
   * more than one set.
   */
  private java.util.Map<Credential, Set<Credential>> pendingDrepDelegs =
      new java.util.LinkedHashMap<>();

  /**
   * K-ENACTSEED: the live committee <b>cold → hot</b> authorizations folded off the chain (tags 14
   * / 15). A snapshot boot seeds these from the snapshot's {@code VState}; a from-genesis boot has
   * no snapshot, and RATIFY counts a committee member's vote only through its hot credential — so
   * without this fold every genesis committee member is permanently "no hot credential", the
   * committee can never accept, and no committee-gated action can be ratified. Absent = the member
   * has never authorized a hot key. NDC-4 committee: a resigned member stays in the map with {@code
   * Optional.empty()} (upstream's {@code CommitteeMemberResigned}), because GOVCERT answers {@code
   * ConwayCommitteeHasPreviouslyResigned} for it and {@code ConwayCommitteeIsUnknown} for a cold
   * credential that is absent; RATIFY reads an empty value as "no hot credential", as before.
   */
  private java.util.Map<Credential, java.util.Optional<Credential>> committeeHotKeys;

  /**
   * The seeded authorizations {@link #rollbackTo} restores when a reorg is deeper than the retained
   * history — the committee twin of {@code seedGovState} / {@code seedDelegationState}.
   */
  private java.util.Map<Credential, java.util.Optional<Credential>> seedCommitteeHotKeys =
      java.util.Map.of();

  private java.util.Map<Credential, java.util.Optional<java.util.Optional<Credential>>>
      pendingCommitteeHot = new java.util.LinkedHashMap<>();

  /**
   * DEBUG-EPOCHSTATE live assembly: the verbatim resignation-anchor item bytes per cold
   * credential that resigned WITH an anchor (canonical {@code 82 url hash} form — the VState
   * committee map re-emits them). A resignation without an anchor ({@code SNothing}) and an
   * authorization both clear the entry (upstream overwrites the overlay in place, and
   * authorizing afterwards fails closed per {@code GovCert.hs:273-277}), so absence means "no
   * anchor", exactly like the provider fold's gate-2 map.
   */
  private java.util.Map<Credential, byte[]> committeeResignationAnchors =
      new java.util.LinkedHashMap<>();

  /**
   * The seeded resignation anchors {@link #rollbackTo} restores when a reorg is deeper than the
   * retained history — the anchor twin of {@link #seedCommitteeHotKeys}.
   */
  private java.util.Map<Credential, byte[]> seedCommitteeResignationAnchors = java.util.Map.of();

  /**
   * First-touch prior anchor bytes per cold credential the open window changed (empty = it held
   * no anchor). Committed into each {@link Checkpoint} for rollback, the anchor twin of {@link
   * #pendingCommitteeHot}.
   */
  private java.util.Map<Credential, java.util.Optional<byte[]>> pendingCommitteeAnchors =
      new java.util.LinkedHashMap<>();

  /**
   * WS48 L2: the committee credentials the open window folded AFTER the tick (the ranking-block
   * side). Committed into each {@link Checkpoint} as {@code postTickCommitteeHot}; the
   * epoch-boundary prune exempts only these. Pre-tick EB-closure touches (folded with {@link
   * #inPreTickClosure} set) are recorded in {@link #pendingCommitteeHot} for rollback but NOT here.
   */
  private java.util.Set<Credential> pendingPostTickCommitteeHot = new java.util.LinkedHashSet<>();

  /** #6379: the open window's post-tick stake-pool votes, per action (see {@link Checkpoint}). */
  private java.util.Map<Governance.GovActionId, java.util.Set<Governance.Voter>>
      pendingPostTickPoolVotes = new java.util.LinkedHashMap<>();

  /** WS48 L2: whether the open window is currently folding the pre-tick EB closure. */
  private boolean inPreTickClosure = false;

  /** The major before this window's first {@link #setProtocolMajor} changed it, or null. */
  private Integer pendingMajor;

  /** The DRep activity before this window first changed it, or null (see {@link Checkpoint}). */
  private DRepActivity pendingDRepActivity;

  /**
   * Supplies the {@code dRepActivity} parameter in force at fold time: a DRep's registration,
   * update and vote set its expiry to {@code epoch + dRepActivity - dormant epochs} (cardano-ledger
   * {@code a8202cd7f3} {@code Conway/Rules/GovCert.hs:294-306}, {@code Conway/Rules/Certs.hs:
   * 281-300}), read from the parameters the transaction is applied under. A supplier, like {@link
   * #govActionLifetime}, because an enacted {@code ParameterChange} moves it. A value below 0 means
   * none is known: the expiries then cannot be folded and the state stops tracking them.
   */
  private java.util.function.LongSupplier dRepActivity = () -> -1L;

  /** Read {@code dRepActivity} from {@code source} from now on (see the field). */
  public synchronized void setDRepActivity(java.util.function.LongSupplier source) {
    this.dRepActivity = java.util.Objects.requireNonNull(source, "source");
  }

  /**
   * Set once a transaction of the open window was dropped ({@link #recordDrop}): its votes and DRep
   * certificates are unknown, so the expiries folded from here on would be a guess.
   */
  private boolean activityHole;

  /**
   * X18: run at the Conway translation by a tracker armed with {@link
   * #trackDRepActivityFromConwayTranslation}; null when this tracker is not armed.
   */
  private Runnable onConwayTranslation;

  /**
   * X18: the first block an armed tracker folded, where it decided whether its chain was translated
   * into Conway; null before that block, and again after an exact rollback below it.
   */
  private LedgerPoint conwayEntry;

  /**
   * X18: whether {@link #conwayEntry} is the Conway translation. From there on the DRep rules fold
   * at major 9 or the enacted major, whichever is higher ({@link #dRepRulesMajor}).
   */
  private boolean translatedIntoConway;

  /**
   * X18: track the DRep expiries of a chain folded from genesis from its Conway translation on.
   *
   * <p>Upstream builds the Conway certificate state from {@code def} at the translation
   * (cardano-ledger {@code a8202cd7f3} {@code Conway/Translation.hs:156-163}; the relays' {@code
   * cardano-ledger-conway-1.22.1.0} {@code :153-160}): no DRep, {@code vsNumDormantEpochs = 0}
   * ({@code State/VState.hs:75-76} in both). The hard-fork combinator translates and then ticks in
   * the new era, so the Conway EPOCH rule counts the entry boundary ({@code Rules/Epoch.hs:201-205}
   * at {@code :345}; relays {@code :204-208} at {@code :348}). The era begins at protocol major 9,
   * the bootstrap phase ({@code Conway/Era.hs:257-258}; relays {@code :175-176}), in which a {@code
   * reg_drep} does not subtract the dormant counter ({@code Rules/GovCert.hs:278-292}; relays
   * {@code :281-295}).
   *
   * <p>This tracker folds Conway and later blocks only, and the follow does not deliver the blocks
   * of earlier eras, so the first block it folds is the chain's first Conway block. When that block
   * is past epoch 0, the chain was translated into Conway at the boundary into its epoch: before
   * anything of that block is folded (the Endorser Block closure and the epoch tick included), the
   * DRep activity becomes {@link DRepActivity#EMPTY} in that block's undo record and {@code
   * onTranslation} runs; from then on the DRep rules fold at major 9 or the enacted major,
   * whichever is higher. The tick then counts the entry boundary on the empty state. A first block
   * in epoch 0 is a chain that starts in Conway, and nothing changes. A tracked seed is left alone.
   * A rollback below the translation block puts the untracked state back, and the block's re-fold
   * translates again.
   *
   * <p>Call before the first fold, on a fold from genesis only: a snapshot boot whose seed did not
   * decode is untracked too and must stay so.
   *
   * @param onTranslation run once per translation, inside that block's fold before its tick; it
   *     must not throw
   */
  public synchronized void trackDRepActivityFromConwayTranslation(Runnable onTranslation) {
    this.onConwayTranslation = java.util.Objects.requireNonNull(onTranslation, "onTranslation");
  }

  /** X18: the first block an armed tracker folds decides whether it is the Conway translation. */
  private void enterConway(LedgerPoint point) {
    conwayEntry = point;
    DRepActivity before = govState.drepActivity();
    long epoch = activityEpoch(point.slot());
    translatedIntoConway = !before.tracked() && epoch > 0;
    if (!translatedIntoConway) {
      return;
    }
    putDRepActivity(before, DRepActivity.EMPTY);
    LOG.log(
        System.Logger.Level.INFO,
        "governance: the chain enters Conway at slot "
            + point.slot()
            + " (epoch "
            + epoch
            + "): DRep expiries are tracked from this block on, at protocol major "
            + VoteDelegationState.CONWAY_GENESIS_MAJOR
            + " or later");
    try {
      onConwayTranslation.run();
    } catch (RuntimeException e) { // never stall the fold on it
      LOG.log(System.Logger.Level.WARNING, "governance: the Conway translation hook failed: " + e);
    }
  }

  /**
   * The protocol major the DRep expiry rules fold at: the enacted one, and from a Conway
   * translation on at least 9 (see {@link #trackDRepActivityFromConwayTranslation}). A fold from
   * genesis learns no pre-Conway update, so without this it kept the Shelley genesis major there.
   */
  private int dRepRulesMajor() {
    return translatedIntoConway
        ? Math.max(protocolMajor, VoteDelegationState.CONWAY_GENESIS_MAJOR)
        : protocolMajor;
  }

  /**
   * WS39: where this LIVE tracker reports the prune and major it is told after its fold, so the
   * settled checkpointer's own tracker is told the same at the same point. Null elsewhere.
   */
  private RatifyDecisionLog decisionLog;

  /**
   * Receives how long the parts of one fold took (fast-sync plan W0). The node installs one only
   * under {@code -Dcardano.bean.sync.timers=true}; without one a fold pays a single reference test
   * and reads no clock. {@link #mark} starts a measurement on the calling thread, and each {@link
   * #lap} attributes what passed since the previous mark or lap to one part. Both are called under
   * this tracker's monitor.
   */
  public interface FoldTimer {
    /**
     * The timed parts of a fold. Block decode, the epoch tick and the commit are not among them.
     */
    enum Part {
      /** The first-touch undo delta ({@code recordPendingGovTouches}, {@code -DelTouches}). */
      UNDO_CAPTURE,
      /** {@link GovState#applyAll}, and the votes an unregistered DRep takes with it. */
      GOV_STATE_APPLY,
      /** {@link VoteDelegationState#applyAll}. */
      VOTE_DELEGATION_APPLY
    }

    void mark();

    void lap(Part part);
  }

  /** Where a fold reports its parts, or null (the default): not timed. */
  private FoldTimer foldTimer;

  /** Report the parts of every later fold to {@code timer}; {@code null} stops it. */
  public synchronized void setFoldTimer(FoldTimer timer) {
    this.foldTimer = timer;
  }

  /** Whether a {@link FoldTimer} is installed. False unless {@link #setFoldTimer} was called. */
  public synchronized boolean foldTimed() {
    return foldTimer != null;
  }

  /** WS39: report this tracker's non-fold inputs to {@code log} (the live tracker only). */
  public synchronized void recordDecisionsInto(RatifyDecisionLog log) {
    this.decisionLog = log;
  }

  /**
   * WS39: read {@code govActionLifetime} from {@code source} from now on. The settled
   * checkpointer's tracker reads the value the live tracker read at the same block, not the served
   * value at the later instant it folds that block.
   */
  public synchronized void setGovActionLifetime(java.util.function.LongSupplier source) {
    this.govActionLifetime = java.util.Objects.requireNonNull(source, "source");
  }

  /**
   * task #27 — every transaction whose governance/delegation certs {@link #applyBlock}/{@link
   * #applyTxBody} failed to decode and skipped. Each drop is a <b>permanent</b> hole: the block
   * still commits, {@code currentPoint} advances past it, and it is never revisited — so {@link
   * #govState()}/{@link #delegationState()} (and every {@link #commitCheckpoint} taken afterward)
   * silently serve a plausible-but-incomplete view from that point on. A single stderr line at the
   * failure site scrolls away; this counter (and {@link #lastDropReason()}) is the one place that
   * fact survives, so any caller — a health check, a diagnostic, a human — can ask "has this
   * tracker's view ever been degraded?" instead of just trusting a clean-looking {@link GovState}.
   * Deliberately NOT rolled back on reorg (mirrors {@code SigmaFoldCensus}, the sibling fix for the
   * identical swallow shape in {@code LedgerStateTracker}): a decode failure is evidence of a bug
   * in this tracker's own decode path, which stays true even if the specific block that triggered
   * it is later rolled back.
   */
  private final java.util.concurrent.atomic.AtomicLong droppedTxCount =
      new java.util.concurrent.atomic.AtomicLong();

  /**
   * The most recently dropped transaction's cause ({@code ""} while {@link #droppedTxCount} is 0).
   */
  private volatile String lastDropReason = "";

  /**
   * Maps a block's slot to its epoch ({@code gasProposedIn}) so a followed-block proposal is
   * recorded with the byte-exact {@code GovActionState} meta. {@code null} disables meta capture
   * (the legacy fold; post-snapshot proposals then stay out of the {@code GetProposals} reply, as
   * before).
   */
  private final java.util.function.LongUnaryOperator slotToEpoch;

  /**
   * Supplies the <em>currently-enacted</em> {@code govActionLifetime} pparam at fold time — {@code
   * gasExpiresAfter = gasProposedIn + govActionLifetime} (cardano-ledger {@code Gov.addAction},
   * where {@code pp} is the CURRENT protocol params at the action, not a frozen snapshot value). It
   * is a supplier, not a captured {@code long}, because {@code govActionLifetime} is itself
   * governance-updatable: a {@code ParameterChange} enacted between the snapshot point and a
   * later-tabled proposal makes the snapshot value stale. Reading it through this supplier each
   * fold uses the live effective value the enactment engine already produced ({@link
   * GovernanceEnactor} writes the enacted PParams CBOR through to the served state; the production
   * supplier reads {@code govActionLifetime} back from that same authoritative CBOR — no parallel
   * pparams source). A supplied value {@code < 0} disables meta capture (with {@link
   * #slotToEpoch}).
   */
  private java.util.function.LongSupplier govActionLifetime;

  private GovState govState;
  private VoteDelegationState delegationState;
  // Volatile: written only under this monitor (commit / rollback), read lock-free by
  // lastFoldedPoint() so the Leios vote pulse never waits for a fold.
  private volatile LedgerPoint currentPoint;

  /**
   * Mithril boot stall (2026-11-18): the point the SEEDED governance state is exactly at — the
   * verified snapshot's AnnTip — while nothing has been folded ({@link #currentPoint} {@code
   * null}). {@link #govStateAt} and {@link #committeeHotAuthorizationsAt} answer it from the live
   * state, as upstream answers a lookup at the LedgerDB anchor from the snapshot state
   * (ouroboros-consensus 0ce94ef21: Storage/LedgerDB/V2.hs:90-99, V2/LedgerSeq.hs:508-510). The same
   * point initializes {@link #historyFloor}, so it remains reconstructible after a child
   * is folded until the bounded journal advances past it.
   */
  private volatile LedgerPoint seedAnchor;

  /** Record the point the seeded state is at (the snapshot AnnTip); call before the first fold. */
  public synchronized void seedAnchor(LedgerPoint point) {
    this.seedAnchor = point;
    this.historyFloor = point;
  }

  /** The point the live state is exactly at: the last fold, else the seed anchor, else null. */
  private LedgerPoint liveStatePoint() {
    return currentPoint != null ? currentPoint : seedAnchor;
  }

  /**
   * The TRUST-resume seed point (the checkpoint's settled point) this tracker was seeded from, or
   * null. Before the first fold ({@code currentPoint == null}) the pre-tick EB closure's epoch is
   * attributed to this seeded parent epoch instead of the incoming child block's epoch (a slot
   * below 0 counts as origin — no seeded parent).
   */
  private LedgerPoint seedPoint;

  /**
   * HC21: the point the seed state is at ({@link #seedPointStateAnchor}), or null — what {@link
   * #pointState} names while no checkpoint has been dropped. Kept apart from {@link #seedAnchor}
   * (the mithril-boot-stall seed for {@link #govStateAt} before the first fold), which a TRUST
   * resume deliberately leaves unset; both name the snapshot point on a fresh snapshot boot.
   */
  private LedgerPoint pointStateAnchor;

  /**
   * The snapshot's forced {@code RatifyState}, for the one boundary after the snapshot. Not updated
   * from followed blocks. A from-genesis boot leaves this null: freezing epoch 0 before its first
   * block would change {@code Regression_kenactseed_from_genesis_returns_enacted_deposit}, which is
   * an existing test and is not edited here.
   */
  private com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.DecodedRatifyState snapshotRatify;

  /**
   * WS87 (supervisor review 2026-10-02): the snapshot DRep pulser's own epoch + verbatim {@code
   * GovActionState} map — the two values {@link GovState}'s {@code proposalMeta} alone cannot stand
   * in for, needed to serve {@code GetProposals} while the chain is still in the snapshot's own
   * epoch (before any RATIFY boundary; see {@code GovStateCheckpointCodec}'s format-3 javadoc).
   * {@code -1} means none seeded. Not part of {@link GovState} itself (which has no notion of "the
   * snapshot"): kept here so EVERY tracker instance — the live one {@code GovernanceBoot} builds
   * and the independent settled-lag one {@code LedgerStage.settledGovernance} builds — can carry it
   * forward from whichever source seeded it (a fresh snapshot boot's {@code snapshotStateBytes}, or
   * a TRUST-resumed checkpoint's own format-3 fields) to whatever LATER re-checkpoints that same
   * tracker, without each writer re-deriving it independently.
   */
  private long snapshotPulserEpoch = -1;

  private java.util.Map<Governance.GovActionId, byte[]> snapshotPulserRaw = java.util.Map.of();

  /** Start from empty governance state (e.g. a fresh chain). */
  public GovernanceTracker() {
    this(GovState.EMPTY, VoteDelegationState.EMPTY);
  }

  /**
   * Seed from a snapshot's governance state (the resume case — increment 6b will populate these).
   */
  public GovernanceTracker(GovState govState, VoteDelegationState delegationState) {
    this(govState, delegationState, DEFAULT_HISTORY_DEPTH);
  }

  /**
   * Seed from a snapshot, also capturing the byte-exact {@code GovActionState} meta ({@code
   * gasProposedIn}/{@code gasExpiresAfter} + verbatim procedure) for proposals tabled by followed
   * blocks — so the N2C {@code GetProposals} reply can serve a post-snapshot proposal byte-exactly
   * (residual 2). {@code slotToEpoch} converts a block's slot to its epoch; {@code
   * govActionLifetime} supplies the <em>currently-enacted</em> lifetime pparam used for the expiry
   * (read each fold, so a governance {@code ParameterChange} to {@code govActionLifetime} is
   * reflected in the expiry of any proposal tabled after the change — see the field Javadoc).
   * Production wiring path (FullNodeMain).
   */
  public GovernanceTracker(
      GovState govState,
      VoteDelegationState delegationState,
      java.util.function.LongUnaryOperator slotToEpoch,
      java.util.function.LongSupplier govActionLifetime) {
    this(govState, delegationState, DEFAULT_HISTORY_DEPTH, slotToEpoch, govActionLifetime);
  }

  /**
   * A tracker for a <b>monotonic</b> replay that never rolls back (the from-genesis certification
   * driver): minimal checkpoint history, so it retains only the last fold's undo delta instead of
   * {@code k} of them. Even after #28 bounded a checkpoint's retention to the ids it TOUCHES (not
   * the whole state), a delta-heavy replay epoch still costs something per retained checkpoint;
   * since forward folding needs no history at all — only {@code rollbackTo} consumes it, which a
   * monotonic replay never calls — there is no reason to keep more than one.
   */
  public static GovernanceTracker forMonotonicReplay() {
    return new GovernanceTracker(GovState.EMPTY, VoteDelegationState.EMPTY, 1);
  }

  /**
   * A {@code govActionLifetime} supplier that disables meta capture (the legacy / no-meta path).
   */
  private static final java.util.function.LongSupplier META_DISABLED = () -> -1L;

  /** As above, with an explicit rollback-history depth (for tests; production uses {@code k}). */
  GovernanceTracker(GovState govState, VoteDelegationState delegationState, int maxHistory) {
    this(govState, delegationState, maxHistory, null, META_DISABLED);
  }

  /** Full constructor: explicit history depth + the byte-exact GovActionState meta capture. */
  GovernanceTracker(
      GovState govState,
      VoteDelegationState delegationState,
      int maxHistory,
      java.util.function.LongUnaryOperator slotToEpoch,
      java.util.function.LongSupplier govActionLifetime) {
    this.seedGovState = govState;
    this.seedDelegationState = delegationState;
    this.govState = govState;
    this.delegationState = delegationState;
    this.maxHistory = maxHistory;
    this.slotToEpoch = slotToEpoch;
    this.govActionLifetime = govActionLifetime;
    this.committeeHotKeys = new java.util.LinkedHashMap<>();
  }

  /**
   * Seed the committee cold→hot authorizations a boot already knows (the snapshot's {@code
   * VState}); the fold then adds every later {@code auth_committee_hot} / removes every {@code
   * resign_committee_cold} on top: an {@code auth_committee_hot} rebinds the cold credential's hot
   * key, a {@code resign_committee_cold} records the resigned marker ({@code Optional.empty()}),
   * which is kept. A from-genesis boot seeds nothing and folds everything.
   *
   * <p>Call before the first {@link #applyBlock}: this is a seed, not a fold, so it takes no undo
   * delta and a rollback below the retained history restores the empty map rather than this seed.
   */
  public synchronized void seedCommitteeHotAuthorizations(
      java.util.Map<Credential, java.util.Optional<Credential>> authorizations) {
    // A resigned entry (empty) is kept: it is the CommitteeMemberResigned marker, not an absence.
    committeeHotKeys = new java.util.LinkedHashMap<>(authorizations);
    seedCommitteeHotKeys = java.util.Map.copyOf(committeeHotKeys);
  }

  /**
   * Seed the resignation anchors a boot already knows (the snapshot's {@code VState}, via {@code
   * SnapshotGovStateLoader#decodeCommitteeResignationAnchors}); the fold then stores every later
   * anchored resignation and clears on anchorless resignations and authorizations. A from-genesis
   * boot seeds nothing and folds everything.
   *
   * <p>Call before the first {@link #applyBlock}, alongside {@link #seedCommitteeHotAuthorizations}:
   * this is a seed, not a fold, so it takes no undo delta; a rollback below the retained
   * history restores the seeded map.
   */
  public synchronized void seedCommitteeResignationAnchors(
      java.util.Map<Credential, byte[]> anchors) {
    committeeResignationAnchors = new java.util.LinkedHashMap<>(anchors);
    seedCommitteeResignationAnchors = java.util.Map.copyOf(committeeResignationAnchors);
  }

  /**
   * DEBUG-EPOCHSTATE: whether {@link #committeeResignationAnchors} is complete. Sticky false
   * once a TRUST resume starts without them (the sidecar never carried anchors): the VState
   * committee map is then unservable and tag 8 refuses. A snapshot boot seeds them and a
   * from-genesis boot folds every certificate, so both stay complete.
   */
  private boolean committeeAnchorsKnown = true;

  /** See {@link #committeeAnchorsKnown}. */
  public synchronized void markCommitteeAnchorsUnknown() {
    committeeAnchorsKnown = false;
  }

  /** See {@link #committeeAnchorsKnown}. */
  public synchronized boolean committeeAnchorsKnown() {
    return committeeAnchorsKnown;
  }

  /**
   * NDC-B11: whether {@link #committeeHotAuthorizations} carries every resigned member's marker.
   * False only after a TRUST resume from a sidecar that predates the marker ({@link
   * #markCommitteeMarkersUnknown}): its hot keys are exact, but a member that resigned before the
   * checkpoint reads as "never authorised", so GOVCERT could not tell a re-authorisation from a
   * first one. Sticky for the life of the process: only a fresh fold or a snapshot boot restores
   * the markers, and the checkpoint this tracker feeds records the flag, so the next boot does not
   * mistake the keys for complete either.
   */
  private boolean committeeMarkersKnown = true;

  /**
   * Record that the seeded committee authorizations lack the resigned markers (an older sidecar).
   * The committee view built from this tracker is then not a committee state ({@code
   * ConstitutionalCommitteeState.UNKNOWN}) and RATIFY, which reads an absent and a resigned member
   * alike, is unaffected.
   */
  public synchronized void markCommitteeMarkersUnknown() {
    committeeMarkersKnown = false;
  }

  /** Whether the committee authorizations carry every resigned marker; see the field. */
  public synchronized boolean committeeMarkersKnown() {
    return committeeMarkersKnown;
  }

  /**
   * NDC-B12: the committee authorizations at an exact retained canonical point, without changing
   * the live tracker or consuming rollback history: the live map at the applied tip, otherwise the
   * live map with the undo deltas of every checkpoint above {@code point} put back (the committee
   * twin of {@link #govStateAt}). Empty when {@code point} is not the tip and is not retained.
   */
  public synchronized java.util.Optional<java.util.Map<Credential, java.util.Optional<Credential>>>
      committeeHotAuthorizationsAt(LedgerPoint point) {
    if (point == null) {
      return java.util.Optional.empty();
    }
    LedgerPoint live = liveStatePoint();
    if (live != null && live.equals(point)) {
      return java.util.Optional.of(new java.util.LinkedHashMap<>(committeeHotKeys));
    }
    java.util.Map<Credential, java.util.Optional<java.util.Optional<Credential>>> overrides =
        new java.util.LinkedHashMap<>();
    // All retained inverse deltas reach the floor even though it has no checkpoint of its own.
    boolean found = point.equals(historyFloor);
    for (java.util.Iterator<Checkpoint> it = history.descendingIterator(); it.hasNext(); ) {
      Checkpoint checkpoint = it.next();
      if (checkpoint.point().equals(point)) {
        found = true;
        break;
      }
      if (checkpoint.point().slot() <= point.slot()) {
        break;
      }
      overrides.putAll(checkpoint.priorCommitteeHot());
    }
    if (!found) {
      return java.util.Optional.empty();
    }
    java.util.Map<Credential, java.util.Optional<Credential>> at =
        new java.util.LinkedHashMap<>(committeeHotKeys);
    overrides.forEach(
        (cold, entry) -> {
          if (entry.isPresent()) {
            at.put(cold, entry.get());
          } else {
            at.remove(cold);
          }
        });
    return java.util.Optional.of(at);
  }

  /**
   * The live committee cold → hot authorizations, in the {@code Optional}-valued shape {@code
   * SnapshotGovStateLoader.buildInputs} consumes: a hot credential, or {@link
   * java.util.Optional#empty()} for a member that RESIGNED (upstream's {@code
   * CommitteeMemberResigned}). A cold credential that never authorised is absent; every consumer
   * reads an absent and an empty entry alike as "no hot credential", and only GOVCERT tells them
   * apart (NDC-4 committee). A defensive copy.
   */
  public synchronized java.util.Map<Credential, java.util.Optional<Credential>>
      committeeHotAuthorizations() {
    return new java.util.LinkedHashMap<>(committeeHotKeys);
  }

  /**
   * DEBUG-EPOCHSTATE live assembly: the live resignation-anchor bytes per cold credential that
   * resigned WITH an anchor (canonical {@code 82 url hash} form), seeded from the snapshot's
   * {@code VState} and folded off every later tag-15 certificate. Absent for anchorless
   * resignations and authorizations. A defensive copy (arrays cloned).
   */
  public synchronized java.util.Map<Credential, byte[]> committeeResignationAnchors() {
    java.util.Map<Credential, byte[]> out = new java.util.LinkedHashMap<>();
    committeeResignationAnchors.forEach((cold, anchor) -> out.put(cold, anchor.clone()));
    return out;
  }

  @Override
  public synchronized void applyBlock(LedgerPoint point, byte[] rawBlock) {
    applyBlock(point, rawBlock, java.util.List.of());
  }

  /**
   * Fold a ranking block's governance <b>together with the transaction closure of the Endorser
   * Block it anchors</b> (Linear Leios) — the governance twin of the UTxO and σ EB folds (#167).
   * The EB entries are folded INSIDE the same checkpoint as the RB's own transactions — before them
   * and before the block's epoch tick, in the parent's epoch (WS94, WS95; {@link #foldAtTick}) — so
   * {@link #rollbackTo} unwinds a block's RB-tabled and EB-tabled governance as one unit, exactly
   * as the UTxO sink's undo frame does. Empty off the Leios path, so this is the RB-only fold
   * there.
   *
   * <p>The default {@link BlockSink#applyCertifiedBlock} routes a quorum-certified closure here
   * unchanged, which is right for this sink: the governance fold owns no local verdict that could
   * refuse a certified block, so there is nothing to suppress (see {@code
   * BlockSink#applyCertifiedBlock}).
   *
   * <p><b>Era (L-GOV).</b> The gate is {@link BlockView#isParsed()}, not {@code isConway()}: after
   * the Conway→Dijkstra fork a Conway-only gate returns before folding anything, so every
   * ranking-block proposal, vote and DRep certificate on magic-164 was skipped while the UTxO and
   * CertState folds advanced — the served proposal/committee view froze at the Conway tip and
   * {@link com.zw3rk.bean.consensus.runtime.GovernanceTracker#govState()} (which {@code
   * GovernanceEnactor} ratifies from) could never see a post-fork ParameterChange or
   * HardForkInitiation. The identical Conway-only gate in {@code LedgerStateTracker} froze
   * CertState the same way, and was flipped for the same reason.
   *
   * <p><b>The flip alone is not the fix.</b> A CIP-176 Dijkstra body is ONE {@code block_body}
   * element, so {@code ConwayBlockBody.decode(block.bodySegments())} indexes segment 1 and throws
   * {@code IndexOutOfBounds} — a flipped gate over that decode either wedges the follow loop or,
   * behind a catch, folds nothing while looking fixed. The body therefore goes through {@link
   * ConwayShapedBody#of}, the one seam that dispatches all three shapes (Conway segregated, legacy
   * six-segment Leios RB, CIP-176 non-segregated), exactly as the UTxO and σ folds already do.
   */
  @Override
  public synchronized void applyBlock(
      LedgerPoint point, byte[] rawBlock, java.util.List<byte[]> endorserBlockTxBodies) {
    Runnable tick = armedTick;
    armedTick = null;
    foldRunningTickOnce(tick, once -> fold(point, rawBlock, endorserBlockTxBodies, once));
  }

  /**
   * Run {@code body} with {@code tick} wrapped so it runs at most once, and run it here if {@code
   * body} throws before reaching it (a decode failure ahead of the tick point). The armed tick was
   * already taken off {@link #armedTick}, so without this a throwing fold would drop the boundary
   * tick that {@link #foldAtTick} promises to run exactly once (ZD118). A tick that itself threw
   * counts as run and is not retried.
   */
  private static void foldRunningTickOnce(
      Runnable tick, java.util.function.Consumer<Runnable> body) {
    if (tick == null) {
      body.accept(null);
      return;
    }
    boolean[] ran = {false};
    Runnable once =
        () -> {
          if (!ran[0]) {
            ran[0] = true;
            tick.run();
          }
        };
    try {
      body.accept(once);
    } catch (Throwable t) {
      if (!ran[0]) {
        try {
          once.run();
        } catch (Throwable tickFailure) {
          t.addSuppressed(tickFailure);
        }
      }
      throw t;
    }
  }

  /**
   * Fast-restart parallel-replay seam (part 3): fold a block whose view and body were precomputed
   * off the fold thread. A {@code decoded} carrier reuses its shared {@link BlockView} + {@code
   * ConwayBlockBody} without re-decoding; a {@code !decoded} carrier (or one with no view)
   * re-decodes via {@link #applyBlock}, reproducing the serial path exactly.
   */
  @Override
  public synchronized void applyDecoded(PreDecodedBlock pre) {
    if (!pre.decoded() || pre.view() == null) {
      applyBlock(pre.point(), pre.rawBlock(), pre.endorserBlockTxBodies());
      return;
    }
    Runnable tick = armedTick;
    armedTick = null;
    foldRunningTickOnce(
        tick,
        once ->
            foldDecoded(pre.point(), pre.view(), pre.body(), pre.endorserBlockTxBodies(), once));
  }

  /**
   * The epoch tick of the next block this tracker folds, armed by {@link #foldAtTick}; {@code null}
   * when no caller marked the tick.
   */
  private Runnable armedTick;

  /**
   * Run {@code fold} (which reaches this tracker's {@link #applyBlock(LedgerPoint, byte[],
   * java.util.List)} through any decorator, e.g. the certified-EB one that resolves the closure)
   * with {@code tick} armed for that block: the tracker runs it after the Endorser Block closure
   * and before the block's own transactions, where upstream ticks. If the fold never reaches the
   * tracker, or throws first, {@code tick} runs afterwards, so it runs exactly once.
   *
   * <p><b>WS94 (the governance twin of WS92 A).</b> Upstream applies the closure of the EB a CertRB
   * certifies onto the parent's UNTICKED ledger state, then {@code tickThenApply}s the CertRB
   * (ouroboros-consensus {@code 27fa649} {@code Storage/LedgerDB/Forker.hs:651-662}). The closure
   * runs the LEDGER rule under {@code mkMempoolEnv nes (tip slot of the parent)} ({@code
   * Shelley/Ledger/Leios.hs:160-197}): {@code ledgerEpochNo = Nothing} and the unticked {@code
   * curPParams} (cardano-ledger {@code d93c6546} {@code Shelley/API/Mempool.hs:363-376}), so the
   * epoch is the parent slot's ({@code Dijkstra/Rules/Ledger.hs:416}) and GOV stamps a closure
   * proposal with that epoch and that epoch's {@code govActionLifetime} ({@code
   * Conway/Rules/Gov.hs:401-417,561-563}). When the CertRB opens an epoch, the closure therefore
   * belongs to the epoch that ends, and its proposals, votes and delegations are in the state the
   * boundary's EPOCH rule starts the new DRep pulser from. The follow composite arms the RATIFY
   * monitor's pre-block capture as {@code tick} ({@code PreFoldGovernanceSink}); that capture also
   * puts the new epoch's lifetime in force (WS68), so the closure must fold before it.
   *
   * <p>WS95 (owner approval 2026-10-02): the placement does not depend on the tick. A fold with no
   * armed tick (a caller that drives this tracker directly) also folds the closure first, in the
   * parent's epoch; it only has no tick to run.
   */
  public void foldAtTick(Runnable tick, Runnable fold) {
    synchronized (this) {
      armedTick = java.util.Objects.requireNonNull(tick, "tick");
    }
    try {
      fold.run();
    } finally {
      Runnable unrun;
      synchronized (this) {
        unrun = armedTick;
        armedTick = null;
      }
      if (unrun != null) {
        unrun.run();
      }
    }
  }

  /**
   * Fold one block: the EB closure first, in the parent's epoch under the lifetime in force before
   * the tick, then {@code tick} (nullable: the armed epoch tick, see {@link #foldAtTick}), then the
   * RB's own transactions in this block's epoch.
   */
  private void fold(
      LedgerPoint point,
      byte[] rawBlock,
      java.util.List<byte[]> endorserBlockTxBodies,
      Runnable tick) {
    Runnable atTick = tick != null ? tick : () -> {};
    BlockView block = BlockView.decode(rawBlock);
    if (!block.isParsed()) {
      atTick.run();
      return; // skip eras bean does not parse; fold Conway AND Dijkstra (the Leios RB era)
    }
    if (skipFolded(point, atTick)) {
      return;
    }
    wrongEra.check(point, block); // CN2: before any mutation
    ConwayBlockBody body = ConwayShapedBody.of(block);
    try {
      foldChecked(point, body, endorserBlockTxBodies, atTick);
      wrongEra.recordFolded(point, block);
    } catch (Throwable t) {
      // CON5-1: a fold that dies before commitCheckpoint must not leave its uncommitted
      // mutations behind — unwind the open window and rethrow, so the compensating
      // rollbackTo(parent) finds a clean parent state.
      unwindPendingChanges();
      throw t;
    }
  }

  /**
   * {@link #fold} over a precomputed view and body: no {@code BlockView.decode} or {@code
   * ConwayShapedBody.of} re-parse. A {@code null} body is a genuine era no-op (see {@link
   * PreDecodedBlock}), folded as the serial path folds an unparsed era: tick, no mutations.
   */
  private void foldDecoded(
      LedgerPoint point,
      BlockView block,
      ConwayBlockBody body,
      java.util.List<byte[]> endorserBlockTxBodies,
      Runnable tick) {
    Runnable atTick = tick != null ? tick : () -> {};
    if (!block.isParsed() || body == null) {
      atTick.run();
      return;
    }
    if (skipFolded(point, atTick)) {
      return;
    }
    wrongEra.check(point, block); // CN2: before any mutation
    try {
      foldChecked(point, body, endorserBlockTxBodies, atTick);
      wrongEra.recordFolded(point, block);
    } catch (Throwable t) {
      unwindPendingChanges();
      throw t;
    }
  }

  /**
   * The idempotency guard of {@link #fold} (K-GOVGUARD, mirror of LedgerStateTracker's DEF-3,
   * itself a mirror of SnapshotUtxoLsm.applyDiff): ignore a block at or before the point already
   * folded — this also guards the EB fold, whose governance must never double-apply. A DIFFERENT
   * block at the CURRENT slot with no intervening rollbackTo is a same-slot fork folded without a
   * switch: fail loud instead of silently discarding it (the losing side of the fork would stay
   * unseen). The same re-delivered point and an earlier slot stay legitimate skips (G1), unless the
   * retained history proves the earlier block was never folded ({@link #historyProvesNovel}, HC53),
   * which fails loud the same way.
   *
   * @return true when the caller must return without folding.
   */
  private boolean skipFolded(LedgerPoint point, Runnable atTick) {
    if (currentPoint != null && point.slot() <= currentPoint.slot()) {
      atTick.run();
      if (point.slot() == currentPoint.slot() && !point.equals(currentPoint)) {
        throw new IllegalStateException(
            "applyBlock: a different block at the current slot ("
                + point
                + " vs already-applied "
                + currentPoint
                + ") with no intervening rollbackTo — same-slot fork folded without a switch");
      }
      // HC53: the twin of σ's L-TRACK guard (LedgerStateTracker, journalProvesNovel) and the UTxO
      // store's. An earlier slot is normally re-delivery, but inside the retained history every
      // block this tracker folded has a checkpoint, so a point absent from it is a block it never
      // folded: skipping it would leave the governance view on the losing branch with no signal.
      if (point.slot() < currentPoint.slot() && historyProvesNovel(point)) {
        throw new IllegalStateException(
            "applyBlock: a block at an earlier slot ("
                + point
                + ", current "
                + currentPoint
                + ") that this tracker never applied — not re-delivery but governance loss; a fork"
                + " switch must call rollbackTo before its blocks fold");
      }
      return true;
    }
    return false;
  }

  /**
   * HC53: does the retained checkpoint history <em>prove</em> that {@code point} was never folded?
   * Every block {@link #foldChecked} folds commits a checkpoint, and {@link #history} keeps the
   * newest {@code maxHistory}, so strictly above the oldest retained checkpoint the history is
   * complete and an absent point is novel. At or below it (or with no history) the evidence is gone
   * and the answer is {@code false}. Mirrors {@code LedgerState.journalProvesNovel}.
   */
  private boolean historyProvesNovel(LedgerPoint point) {
    if (history.isEmpty() || point.slot() <= history.peekFirst().point().slot()) {
      return false;
    }
    for (Checkpoint c : history) {
      if (c.point().equals(point)) {
        return false;
      }
    }
    return true;
  }

  /**
   * CON5-1: the post-guard half of {@link #fold} — the EB closure, the tick, and the RB body —
   * folded into the open undo window and committed as one checkpoint. Anything this throws before
   * {@link #commitCheckpoint} completes is unwound by the caller.
   */
  private void foldChecked(
      LedgerPoint point,
      ConwayBlockBody body,
      java.util.List<byte[]> endorserBlockTxBodies,
      Runnable atTick) {
    if (onConwayTranslation != null && conwayEntry == null) {
      enterConway(point); // X18: before the closure and the tick, like the translation upstream
    }
    // Collect the valid-tx governance + delegations, then fold them in a SINGLE batched copy of the
    // backing maps (GovState/VoteDelegationState.applyAll) rather than one copy per tx — once per
    // side of the tick. The per-tx copy is O(map) per tx → O(map·txs) per epoch, which OOMs the
    // from-genesis replay via floating garbage in a gov/delegation-surge epoch (the retained state
    // is tiny — the cost is churn). Batching is result-identical (tx order preserved) and cuts the
    // allocation by the transactions-per-block factor.
    java.util.List<GovState.TxGov> govs = new java.util.ArrayList<>();
    java.util.List<DelegationCerts.TxDelegations> dels = new java.util.ArrayList<>();
    // What each transaction does to the DRep expiries, in transaction order (the two lists above
    // are folded one after the other; the expiry rules need both halves of one transaction).
    java.util.List<DRepActivity.TxActivity> acts = new java.util.ArrayList<>();
    // Where, among govs, each transaction that unregisters a DRep ends: that DRep's votes go then.
    java.util.List<DRepVoteCleanup> cleanups = new java.util.ArrayList<>();
    if (endorserBlockTxBodies != null && !endorserBlockTxBodies.isEmpty()) {
      // WS94/WS95: the closure before the tick, in the PARENT's epoch (this tracker's current
      // point; with none yet — the first fold after a seed — the seeded parent point's epoch, the
      // seeded snapshot-pulser epoch, or the block's own epoch, in that order).
      long ebLifetime = govActionLifetime.getAsLong();
      long ebDRepActivity = dRepActivity.getAsLong();
      long closureMetaEpoch;
      long closureActivityEpoch;
      if (currentPoint != null) {
        closureMetaEpoch = metaEpoch(currentPoint.slot(), ebLifetime);
        closureActivityEpoch = activityEpoch(currentPoint.slot());
      } else if (seedPoint != null && seedPoint.slot() >= 0) {
        closureMetaEpoch = metaEpoch(seedPoint.slot(), ebLifetime);
        closureActivityEpoch = activityEpoch(seedPoint.slot());
      } else if (snapshotPulserEpoch >= 0) {
        closureMetaEpoch = (slotToEpoch != null && ebLifetime >= 0) ? snapshotPulserEpoch : -1L;
        closureActivityEpoch = slotToEpoch != null ? snapshotPulserEpoch : -1L;
      } else {
        closureMetaEpoch = metaEpoch(point.slot(), ebLifetime);
        closureActivityEpoch = activityEpoch(point.slot());
      }
      if (decisionLog != null) {
        // WS95: the settled governance folds the same closure under the same lifetime (and the
        // same dRepActivity).
        decisionLog.govClosure(point, endorserBlockTxBodies, ebLifetime, ebDRepActivity);
      }
      // WS48 L2: the closure runs pre-tick — its committee touches must not count as
      // ranking-block touches for the epoch-boundary prune below.
      inPreTickClosure = true;
      try {
        collectClosure(
            govs, dels, acts, cleanups, point, endorserBlockTxBodies, closureMetaEpoch, ebLifetime);
        foldPending(govs, dels, acts, cleanups, closureActivityEpoch, ebDRepActivity);
      } finally {
        inPreTickClosure = false;
      }
      govs.clear();
      dels.clear();
      acts.clear();
      cleanups.clear();
    }
    // CN18: the tick runs inside this block's open undo window, so an enacted major it adopts
    // (setProtocolMajor) is undone with THIS block, not with its parent.
    tickMajor = null;
    inTick = true;
    tickPoint = point;
    try {
      atTick.run();
    } finally {
      inTick = false;
      tickPoint = null;
    }
    // The epoch this block is in (gasProposedIn) — for the byte-exact GovActionState meta of a
    // proposal this block tables. Read the CURRENTLY-ENACTED govActionLifetime now (this block's
    // epoch), so a ParameterChange that has already enacted a new lifetime is reflected in the
    // expiry of a proposal this block tables (cardano-ledger Gov.addAction uses the current pp, not
    // a frozen snapshot value). -1 (no slotToEpoch / lifetime) ⇒ no meta capture (legacy fold).
    long lifetime = govActionLifetime.getAsLong();
    // dRepActivity as the block's transactions see it: after the tick, like the lifetime.
    long activityParam = dRepActivity.getAsLong();
    if (decisionLog != null) {
      decisionLog.govLifetime(point, lifetime);
      decisionLog.govDRepActivity(point, activityParam);
    }
    long epoch = metaEpoch(point.slot(), lifetime);
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (!bt.valid()) {
        continue;
      }
      if (!bt.decoded()
          && !TxLevelProjection.active().claimsRawParts(bt.bodyBytes(), bt.witnessBytes())) {
        // The block carried a transaction this era's decoder refused, and the level projection
        // does not claim it. ConwayBlockBody CONTAINS that refusal so chain adoption does not
        // wedge on it, and the containment must stop short of hiding it here too: reading keys 19
        // and 20 off a body bean could not decode would table governance out of bytes it does not
        // understand. Count the hole instead — the same posture, and the same reasoning, as the σ
        // fold's census. A body the projection folds (keys 23 to 27) is NOT this case: the Conway
        // decoder refuses it, but the level projection reads it, and collectTxGovernance reads its
        // governance level by level (T15). Nor is a single-level transaction whose only novelty is
        // a guarding redeemer (from W36) or a Plutus V4 witness (from W41): its body is
        // Conway-shaped and read as one level.
        // This source is the census drop. It is not the Conway probe line.
        recordDrop(
            "RB tx (Conway refused the body; the level projection did not claim it)",
            "slot " + point.slot(),
            bt.decodeFailure());
        continue;
      }
      collectTxGovernance(
          govs,
          dels,
          acts,
          cleanups,
          bt.bodyBytes(),
          bt.decoded() ? bt.tx() : null,
          "RB tx at slot " + point.slot(),
          epoch,
          lifetime);
    }
    foldPending(govs, dels, acts, cleanups, activityEpoch(point.slot()), activityParam);
    commitCheckpoint(point);
  }

  /** Whether the open window holds any uncommitted change (every {@code pending*} field). */
  private boolean hasPendingChanges() {
    return !(pendingTabled.isEmpty()
        && pendingMeta.isEmpty()
        && pendingVotes.isEmpty()
        && pendingDelegations.isEmpty()
        && pendingRegistered.isEmpty()
        && pendingDrepDelegs.isEmpty()
        && pendingCommitteeHot.isEmpty()
        && pendingCommitteeAnchors.isEmpty()
        && pendingPostTickCommitteeHot.isEmpty()
        && pendingPostTickPoolVotes.isEmpty()
        && pendingMajor == null
        && pendingDRepActivity == null);
  }

  /**
   * CON5-1: apply the uncommitted {@code pending*} undo delta, restoring {@link #govState}, {@link
   * #delegationState}, {@link #committeeHotKeys}, {@link #committeeResignationAnchors}, and {@link
   * #protocolMajor} to their pre-window values and clearing the window. The merge is the same
   * newest-first absolute assignment {@link #rollbackTo} uses for committed checkpoints — only the
   * source differs (the open window instead of retained history). A no-op with no open window.
   */
  private void unwindPendingChanges() {
    if (!hasPendingChanges()) {
      return;
    }
    govState =
        reconstructGovState(govState, pendingTabled, pendingMeta, pendingVotes)
            .withDRepActivity(
                pendingDRepActivity != null ? pendingDRepActivity : govState.drepActivity());
    delegationState =
        reconstructDelegationState(pendingDelegations, pendingRegistered, pendingDrepDelegs);
    pendingCommitteeHot.forEach(
        (cold, hot) -> {
          if (hot.isPresent()) {
            committeeHotKeys.put(cold, hot.get());
          } else {
            committeeHotKeys.remove(cold);
          }
        });
    pendingCommitteeAnchors.forEach(
        (cold, anchor) -> {
          if (anchor.isPresent()) {
            committeeResignationAnchors.put(cold, anchor.get().clone());
          } else {
            committeeResignationAnchors.remove(cold);
          }
        });
    if (pendingMajor != null) {
      protocolMajor = pendingMajor;
      delegationState = delegationState.withEnactedMajor(pendingMajor);
    }
    pendingTabled = new java.util.LinkedHashMap<>();
    pendingMeta = new java.util.LinkedHashMap<>();
    pendingVotes = new java.util.LinkedHashMap<>();
    pendingDelegations = new java.util.LinkedHashMap<>();
    pendingRegistered = new java.util.LinkedHashMap<>();
    pendingDrepDelegs = new java.util.LinkedHashMap<>();
    pendingCommitteeHot = new java.util.LinkedHashMap<>();
    pendingCommitteeAnchors = new java.util.LinkedHashMap<>();
    pendingPostTickCommitteeHot = new java.util.LinkedHashSet<>();
    pendingPostTickPoolVotes = new java.util.LinkedHashMap<>();
    pendingMajor = null;
    pendingDRepActivity = null;
    activityHole = false;
  }

  /**
   * #167 twin: collect the governance carried by the Endorser Block(s) this RB anchors / certifies.
   * An EB entry arrives either as a bare transaction_body map (bean's own forge, the #167 vectors)
   * or as a standalone Conway transaction array — StandaloneTxEnvelope is the same structural
   * opener the σ fold uses, so the two folds can never disagree about what an EB entry is.
   *
   * <p><b>Q15.</b> Both forms are typed before their governance is read. The array form is, inside
   * {@link TxEnvelope#read(byte[])}; the bare body was handed to the lenient governance reader as
   * it came, the one path on which a {@code ParameterChange} was tabled with an update {@link
   * TxPartGrammar} had never typed (an RB transaction is typed when its block is decoded). Such an
   * update could carry a {@code committeeMaxTermLength} that is no {@code EpochInterval}, which no
   * Haskell decoder reads (a {@code Word32}: cardano-ledger {@code a8202cd7f3} {@code
   * Conway/PParams.hs:751}, {@code Binary/Decoding/DecCBOR.hs:669}) and which RATIFY then added to
   * the current epoch as the bound of a committee term. The bare body is now read at the same
   * decoder version as the array form's, 12: a closure exists only on a Leios net, whose
   * transactions are Dijkstra's. A body the reader refuses is a dropped transaction.
   */
  private void collectClosure(
      java.util.List<GovState.TxGov> govs,
      java.util.List<DelegationCerts.TxDelegations> dels,
      java.util.List<DRepActivity.TxActivity> acts,
      java.util.List<DRepVoteCleanup> cleanups,
      LedgerPoint point,
      java.util.List<byte[]> endorserBlockTxBodies,
      long epoch,
      long lifetime) {
    if (endorserBlockTxBodies == null) {
      return;
    }
    for (byte[] payload : endorserBlockTxBodies) {
      if (LeiosPrototype.active().atLeast(LeiosPrototype.W42)) {
        collectW42ClosureEntry(govs, dels, acts, cleanups, point, payload, epoch, lifetime);
        continue;
      }
      byte[] ebBody;
      boolean valid;
      try {
        // One envelope opening per pre-W42 EB entry: the tryOpen parse yields the body bytes and
        // the is_valid flag together, replacing the body + isValid double parse.
        StandaloneTxEnvelope.Opened opened = StandaloneTxEnvelope.tryOpen(payload);
        ebBody = opened == null ? null : opened.rawBody();
        valid = opened != null && opened.valid();
      } catch (RuntimeException e) {
        recordDrop("EB tx envelope", "slot " + point.slot(), e);
        continue;
      }
      if (ebBody == null) {
        recordDrop(
            "EB tx envelope",
            "slot " + point.slot(),
            new IllegalStateException("payload is neither a transaction body nor a transaction"));
        continue;
      }
      if (!valid) {
        continue; // phase-2-invalid: collateral moves, the body's governance does not
      }
      if (!StandaloneTxEnvelope.isCborArray(payload)) {
        try {
          TxPartGrammar.check(ebBody, TxPartGrammar.Part.BODY, TxEnvelope.DIJKSTRA_DECODER_VERSION);
        } catch (RuntimeException e) {
          recordDrop("EB tx body", "slot " + point.slot(), e);
          continue;
        }
      }
      collectTxGovernance(
          govs,
          dels,
          acts,
          cleanups,
          ebBody,
          null,
          "EB tx at slot " + point.slot(),
          epoch,
          lifetime);
    }
  }

  /**
   * One W42 closure entry for governance. A valid {@code block_transaction} is tabled from its body
   * bytes. {@code is_valid = false} tables nothing: collateral moves in the UTxO and σ folds, and
   * certificates, withdrawals, and governance do not. An entry that is not a 4-element {@code
   * block_transaction} throws, the same refusal {@link LedgerStateTracker}'s closure fold and
   * {@code UtxoBlockDiff.applyEndorserTx} already make. The throw leaves this method before
   * anything is appended, and {@link #fold} has not committed the block, so a later entry is not
   * tabled either. Below W42 the mempool envelope is still a drop, not a refusal.
   */
  private void collectW42ClosureEntry(
      java.util.List<GovState.TxGov> govs,
      java.util.List<DelegationCerts.TxDelegations> dels,
      java.util.List<DRepActivity.TxActivity> acts,
      java.util.List<DRepVoteCleanup> cleanups,
      LedgerPoint point,
      byte[] payload,
      long epoch,
      long lifetime) {
    ConwayBlockBody.BlockTransaction bt =
        ConwayBlockBody.decodeBlockTransaction(payload, TxLevelProjection.active());
    if (!bt.valid()) {
      return;
    }
    collectTxGovernance(
        govs,
        dels,
        acts,
        cleanups,
        bt.bodyBytes(),
        bt.decoded() ? bt.tx() : null,
        "EB tx at slot " + point.slot(),
        epoch,
        lifetime);
  }

  /** The epoch of {@code slot} for proposal meta, or -1 when meta capture is off. */
  private long metaEpoch(long slot, long lifetime) {
    return (slotToEpoch != null && lifetime >= 0) ? slotToEpoch.applyAsLong(slot) : -1;
  }

  /** The epoch of {@code slot} for the DRep expiry rules, or -1 when this tracker has no epochs. */
  private long activityEpoch(long slot) {
    return slotToEpoch != null ? slotToEpoch.applyAsLong(slot) : -1;
  }

  /**
   * Fold one batch into the open checkpoint window. The undo delta (#28) is captured BEFORE the
   * fold — every touched id/staker/DRep's value as of right now — and merged into the pending
   * checkpoint ({@code computeIfAbsent}, so a second batch in the same block keeps the pre-block
   * value).
   */
  private void foldPending(
      java.util.List<GovState.TxGov> govs,
      java.util.List<DelegationCerts.TxDelegations> dels,
      java.util.List<DRepActivity.TxActivity> acts,
      java.util.List<DRepVoteCleanup> cleanups,
      long epoch,
      long activityParam) {
    FoldTimer timer = foldTimer;
    if (timer != null) { // -Dcardano.bean.sync.timers=true; unset, this test is all a fold pays
      foldPendingTimed(timer, govs, dels, cleanups);
    } else {
      recordPendingTouches(govs, dels);
      foldGovernance(govs, cleanups);
      delegationState = delegationState.applyAll(dels, protocolMajor);
      foldCommitteeCerts(dels);
    }
    foldDRepActivity(acts, epoch, activityParam);
  }

  /**
   * Fold one batch's DRep expiry rules ({@link DRepActivity#applyTx}) into the open window, in
   * transaction order, under the protocol major this window folds delegations at (at least 9 from a
   * Conway translation on, {@link #dRepRulesMajor}). The state from before the window's first
   * change is the window's undo.
   *
   * <p>A tracked state stops tracking, loudly, when the batch cannot be folded exactly: a
   * transaction of the window was dropped, or the batch moves an expiry and this tracker has no
   * epoch or no {@code dRepActivity} for it. An expiry that is too early drops a DRep's No from a
   * later tally, so a guess is worse than saying none is known.
   */
  private void foldDRepActivity(
      java.util.List<DRepActivity.TxActivity> acts, long epoch, long activityParam) {
    DRepActivity before = govState.drepActivity();
    if (!before.tracked()) {
      activityHole = false;
      return;
    }
    DRepActivity after = before;
    if (activityHole) {
      activityHole = false;
      after = DRepActivity.UNTRACKED;
      LOG.log(
          System.Logger.Level.WARNING,
          "governance: a transaction was dropped, so DRep expiries are no longer tracked; RATIFY"
              + " falls back to its conservative tally until the node refolds");
    } else if (!acts.isEmpty()) {
      if (epoch < 0 || activityParam < 0) {
        after = DRepActivity.UNTRACKED;
        LOG.log(
            System.Logger.Level.WARNING,
            "governance: no epoch or no dRepActivity for a fold that moves a DRep expiry (epoch "
                + epoch
                + ", dRepActivity "
                + activityParam
                + "); DRep expiries are no longer tracked");
      } else {
        int major = dRepRulesMajor();
        for (DRepActivity.TxActivity act : acts) {
          after = after.applyTx(act, epoch, activityParam, major);
        }
      }
    }
    putDRepActivity(before, after);
  }

  /** Put {@code after} in force, keeping {@code before} as the open window's undo. */
  private void putDRepActivity(DRepActivity before, DRepActivity after) {
    if (after == before) {
      return;
    }
    if (pendingDRepActivity == null) {
      pendingDRepActivity = before;
    }
    govState = govState.withDRepActivity(after);
  }

  /**
   * Count one dormant epoch: the boundary this tracker is about to cross left no proposal to vote
   * on (cardano-ledger {@code a8202cd7f3} {@code Conway/Rules/Epoch.hs:199-205}, called at {@code
   * :345}; {@link DRepActivity#boundaryIsDormant} is the test). The caller is the RATIFY monitor,
   * at the epoch tick of the block that opens the epoch ({@link #foldAtTick}): upstream runs EPOCH
   * before that block's transactions, and a proposal in the block adds the counter, this boundary
   * included, to every DRep's expiry ({@code Conway/Rules/Certs.hs:317-338}).
   *
   * <p>The count goes into the open window, so it is part of that block's undo record and a
   * rollback below the block takes it back. A no-op on a state that tracks no expiry.
   */
  public synchronized void countDormantEpoch() {
    if (decisionLog != null) {
      decisionLog.govDormantEpoch(currentPoint);
    }
    DRepActivity before = govState.drepActivity();
    putDRepActivity(before, before.afterDormantEpoch());
  }

  /** {@link #foldPending} with each part reported to {@code timer}; the same four steps. */
  private void foldPendingTimed(
      FoldTimer timer,
      java.util.List<GovState.TxGov> govs,
      java.util.List<DelegationCerts.TxDelegations> dels,
      java.util.List<DRepVoteCleanup> cleanups) {
    timer.mark();
    recordPendingTouches(govs, dels);
    timer.lap(FoldTimer.Part.UNDO_CAPTURE);
    foldGovernance(govs, cleanups);
    timer.lap(FoldTimer.Part.GOV_STATE_APPLY);
    delegationState = delegationState.applyAll(dels, protocolMajor);
    timer.lap(FoldTimer.Part.VOTE_DELEGATION_APPLY);
    foldCommitteeCerts(dels);
  }

  /**
   * The DReps one transaction of a batch unregisters, and where that transaction ends in the
   * batch's governance list: the first {@code afterGovs} entries are folded when its {@code
   * unreg_drep} certificates take those DReps' votes away ({@link #foldGovernance}).
   */
  private record DRepVoteCleanup(int afterGovs, java.util.List<Credential> dreps) {}

  /**
   * Fold one batch's proposals and votes into {@link #govState}, and remove the votes of every DRep
   * a transaction of the batch unregisters at the point upstream removes them: GOV runs once per
   * transaction, adds that transaction's votes, and then drops from every proposal the DRep votes
   * of each {@code UnRegDRepTxCert} among its certificates (cardano-ledger {@code a8202cd7f3}
   * {@code Conway/Rules/Gov.hs:610-625}, {@code cleanupProposalVotes}; LEDGER calls it per
   * transaction, after CERTS, {@code Conway/Rules/Ledger.hs:410-433}). So a vote of an earlier
   * transaction, or of the unregistering transaction itself, goes, and a vote a later transaction
   * casts (the DRep registered again) stands. Left in place, a removed vote counted again in RATIFY
   * as soon as the DRep was registered and had stake delegated to it.
   *
   * <p>A batch that unregisters no DRep is one {@link GovState#applyAll}, as before. Otherwise the
   * batch is folded in runs that end at each unregistering transaction; {@code applyAll} then
   * judges "the action a vote names is tabled" per run and not over the whole batch, which is the
   * same answer on a valid chain (a vote never precedes its action there).
   */
  private void foldGovernance(
      java.util.List<GovState.TxGov> govs, java.util.List<DRepVoteCleanup> cleanups) {
    int folded = 0;
    for (DRepVoteCleanup cleanup : cleanups) {
      govState = govState.applyAll(govs.subList(folded, cleanup.afterGovs()));
      folded = cleanup.afterGovs();
      dropDRepVotes(cleanup.dreps());
    }
    govState = govState.applyAll(folded == 0 ? govs : govs.subList(folded, govs.size()));
  }

  /**
   * Remove the votes of {@code dreps} from every tabled action ({@link GovState#withoutDRepVotes}).
   * The removal reaches actions the open window never voted on, so each action it changes first
   * gets its votes into the window's undo delta (first touch wins, as in {@link
   * #recordPendingGovTouches}): a rollback below this block puts them back.
   */
  private void dropDRepVotes(java.util.Collection<Credential> dreps) {
    for (Governance.GovActionId id : govState.actionsWithDRepVotes(dreps)) {
      pendingVotes.computeIfAbsent(id, govState::votesFor);
    }
    govState = govState.withoutDRepVotes(dreps);
  }

  /**
   * Remove the stake-pool votes of {@code poolIds} from every tabled action ({@link
   * GovState#withoutStakePoolVotes}): Dijkstra POOLREAP's cleanup for the pools retiring at the
   * epoch boundary just crossed (cardano-ledger #6379). Called by the boundary wiring beside {@link
   * #pruneRatified} with the pools {@code LedgerState}'s reap retired at that boundary; the caller
   * gates it on the generation ({@code W51A}).
   *
   * <p>Reorg-exact and point-aware, like {@link #pruneRatified} and {@link
   * #pruneCommitteeHotKeys}: the boundary block at {@code point} has normally just been folded and
   * committed by this tracker (the follow composite folds governance before the boundary sinks) —
   * or, pre-commit, its fold is still the open window — so each changed action's pre-prune votes go
   * into THAT checkpoint's undo delta (or the open window's), never into the next block's. A
   * rollback below {@code point} therefore restores the retired pools' votes, and an intra-epoch
   * rollback to {@code point} itself keeps them pruned. A {@code point} this tracker is already
   * past is refused (nothing removed).
   *
   * <p>Upstream applies the crossing block after EPOCH/POOLREAP, so a pool that retired at the
   * boundary and re-registered in that block may legally vote in it: the block's own post-tick
   * stake-pool votes (see {@link Checkpoint#postTickPoolVotes}) are exempt, per (action, voter) —
   * the pool's older votes on other actions are still removed.
   *
   * @param point the boundary (crossing) block
   * @param poolIds the retiring pools' key hashes
   */
  public synchronized void dropRetiredStakePoolVotes(
      LedgerPoint point, java.util.Collection<byte[]> poolIds) {
    java.util.Objects.requireNonNull(point, "point");
    java.util.Objects.requireNonNull(poolIds, "poolIds");
    if (decisionLog != null) {
      java.util.List<byte[]> copy = new java.util.ArrayList<>(poolIds.size());
      for (byte[] id : poolIds) {
        copy.add(id == null ? null : id.clone());
      }
      decisionLog.govRetiredPoolPrune(currentPoint, point, copy);
    }
    if (poolIds.isEmpty()) {
      return;
    }
    boolean atNewestCheckpoint =
        currentPoint != null
            && currentPoint.equals(point)
            && !history.isEmpty()
            && history.peekLast().point().equals(point);
    if (!atNewestCheckpoint && currentPoint != null && point.slot() <= currentPoint.slot()) {
      LOG.log(
          System.Logger.Level.WARNING,
          "governance: refusing to drop retired stake-pool votes at "
              + point
              + " — the tracker is at "
              + currentPoint
              + "; the votes stay tabled");
      return;
    }
    Checkpoint newest = atNewestCheckpoint ? history.peekLast() : null;
    // The crossing block's own post-tick votes: from its checkpoint when it was just committed,
    // else from the open window when this call lands pre-commit. With neither (a boundary block
    // this tracker did not fold) nothing is exempt.
    java.util.Map<Governance.GovActionId, java.util.Set<Governance.Voter>> keep =
        newest != null ? newest.postTickPoolVotes() : pendingPostTickPoolVotes;
    GovState pruned = govState.withoutStakePoolVotesExcept(poolIds, keep);
    if (pruned == govState) {
      return;
    }
    // Whether a fold is in flight in the open window (this call landed pre-commit): then the
    // priors below simply join that window, which seals with the crossing block. Captured before
    // the priors are added, which would themselves make the window non-empty.
    boolean openWindow = hasPendingChanges();
    java.util.Map<Governance.GovActionId, java.util.Map<Governance.Voter, Governance.Vote>> votes =
        newest != null ? newest.priorVotes() : pendingVotes;
    for (Governance.GovActionId id : govState.actionsWithStakePoolVotes(poolIds)) {
      votes.computeIfAbsent(id, govState::votesFor);
    }
    govState = pruned;
    if (newest != null) {
      // HC54: swap the newest checkpoint in place only once the work above has succeeded. The
      // prior-votes map above is the checkpoint's own (mutated in place, as in pruneRatified).
      history.removeLast();
      history.addLast(
          new Checkpoint(
              newest.point(),
              newest.priorTabled(),
              newest.priorMeta(),
              votes,
              newest.priorDelegations(),
              newest.priorRegistered(),
              newest.priorDrepDelegs(),
              newest.priorCommitteeHot(),
              newest.priorCommitteeAnchors(),
              newest.postTickCommitteeHot(),
              newest.postTickPoolVotes(),
              newest.prePrune(),
              newest.priorMajor(),
              newest.priorDRepActivity()));
    } else if (!openWindow) {
      // No open fold window and no committed checkpoint at the boundary (a boundary block this
      // tracker did not fold, e.g. the settled replay): seal the undo at the boundary so a
      // rollback below it restores the votes.
      commitCheckpoint(point);
    }
  }

  /**
   * Pre-block twin of {@link #dropRetiredStakePoolVotes}: drop the retired pools' stake-pool votes
   * BEFORE the crossing block folds, recording each changed action's prior votes into the open
   * window ({@code pendingVotes}) and mutating {@link #govState} WITHOUT sealing a checkpoint —
   * matching {@link #countDormantEpoch}. The priors therefore undo with the crossing block's own
   * checkpoint when its fold commits, and the crossing block's own (post-tick) votes, folded
   * afterwards, stand. No {@code LedgerPoint} is taken: the crossing block has not folded yet, so
   * there is no point to seal at (a synthetic point here would collide with the real block's
   * same-slot point in {@code skipFolded}).
   *
   * @param poolIds the retiring pools' key hashes
   * @return how many stake-pool votes were dropped
   */
  public synchronized int dropRetiredStakePoolVotesInOpenWindow(
      java.util.Collection<byte[]> poolIds) {
    java.util.Objects.requireNonNull(poolIds, "poolIds");
    if (poolIds.isEmpty()) {
      return 0;
    }
    GovState pruned = govState.withoutStakePoolVotesExcept(poolIds, pendingPostTickPoolVotes);
    if (pruned == govState) {
      return 0;
    }
    int dropped = 0;
    for (Governance.GovActionId id : govState.actionsWithStakePoolVotes(poolIds)) {
      pendingVotes.computeIfAbsent(id, govState::votesFor);
      dropped += govState.votesFor(id).size() - pruned.votesFor(id).size();
    }
    govState = pruned;
    return dropped;
  }

  /** The undo delta of one batch, captured before the batch is folded. */
  private void recordPendingTouches(
      java.util.List<GovState.TxGov> govs, java.util.List<DelegationCerts.TxDelegations> dels) {
    for (GovState.TxGov t : govs) {
      recordPendingGovTouches(t.txId(), t.gov());
    }
    for (DelegationCerts.TxDelegations d : dels) {
      recordPendingDelTouches(d);
    }
  }

  /** K-ENACTSEED: the live cold → hot committee authorizations of one batch. */
  private void foldCommitteeCerts(java.util.List<DelegationCerts.TxDelegations> dels) {
    for (DelegationCerts.TxDelegations d : dels) {
      applyCommitteeCerts(d);
    }
  }

  /**
   * Read one transaction body's governance (proposals + votes) and vote-delegation certificates
   * into the block's pending batch. Identical for an RB transaction and an EB-carried one — the
   * only difference is {@code where}, which names the fold a drop came from so the counter is
   * actionable. A failure is caught and counted per side, never propagated: the governance view
   * feeds future enactment, not block validity, so a counted hole beats a wedged follower.
   *
   * <p><b>A Dijkstra {@code sub_transactions} hierarchy is read level by level</b> (T15): each sub
   * level in wire order, then the parent, each under its own body's id — the order and the ids the
   * armed {@link TxLevelProjection} gives the σ and UTxO folds. From {@code prototype-2026w36} on
   * the network applies a sub level's proposals, votes and DRep / vote-delegation / committee
   * certificates before the next level and the parent run: SUBLEDGERS is a sequential fold whose
   * SUBLEDGER runs SUBCERTS and SUBGOV, the latter in a {@code GovEnv} carrying the sub level's own
   * {@code txIdTxBody}, and the parent's GOV starts from the proposals SUBLEDGERS leaves
   * (cardano-ledger {@code d93c6546} and {@code a8202cd7f3}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubLedgers.hs:138-140}, {@code
   * Rules/SubLedger.hs:261-301}, {@code Rules/Ledger.hs:401-467}; {@code
   * cardano-ledger-conway-1.22.1.0}, {@code Rules/SubLedger.hs:266-306}, {@code
   * Rules/Ledger.hs:421-424}). A hierarchy the projection refuses to fold (a {@code
   * prototype-2026w35} sub level with a withdrawal, certificates or governance) is read at the
   * parent alone, as before.
   */
  private void collectTxGovernance(
      java.util.List<GovState.TxGov> govs,
      java.util.List<DelegationCerts.TxDelegations> dels,
      java.util.List<DRepActivity.TxActivity> acts,
      java.util.List<DRepVoteCleanup> cleanups,
      byte[] bodyBytes,
      Transaction preDecoded,
      String where,
      long epoch,
      long lifetime) {
    TxLevelProjection projection = TxLevelProjection.active();
    if (preDecoded != null && !projection.foldsAsLevels(bodyBytes)) {
      collectSingleGovernance(
          govs, dels, acts, cleanups, bodyBytes, preDecoded, where, epoch, lifetime);
      return;
    }
    // No intermediate body list: a non-folded body is read once directly; a hierarchy's levels
    // stream from the projection in fold order (a refused hierarchy reads the parent alone).
    if (!projection.foldsAsLevels(bodyBytes)) {
      collectLevelGovernance(govs, dels, acts, cleanups, bodyBytes, where, epoch, lifetime);
      return;
    }
    java.util.List<TxLevelProjection.TxLevel> levels;
    try {
      levels = projection.levelsOf(bodyBytes);
    } catch (RuntimeException refused) {
      collectLevelGovernance(govs, dels, acts, cleanups, bodyBytes, where, epoch, lifetime);
      return;
    }
    for (TxLevelProjection.TxLevel level : levels) {
      collectLevelGovernance(govs, dels, acts, cleanups, level.rawBody(), where, epoch, lifetime);
    }
  }

  /**
   * {@link #collectTxGovernance} for a single-level body whose transaction is already decoded: a
   * body the transaction says carries no governance or certificates contributes the empty values
   * without scanning the body bytes; anything it does carry scans exactly as before.
   */
  private void collectSingleGovernance(
      java.util.List<GovState.TxGov> govs,
      java.util.List<DelegationCerts.TxDelegations> dels,
      java.util.List<DRepActivity.TxActivity> acts,
      java.util.List<DRepVoteCleanup> cleanups,
      byte[] bodyBytes,
      Transaction preDecoded,
      String where,
      long epoch,
      long lifetime) {
    Governance.TxGovernance gov = Governance.TxGovernance.EMPTY;
    DelegationCerts.TxDelegations certs = DelegationCerts.TxDelegations.EMPTY;
    if (preDecoded.hasGovernanceActions() || !preDecoded.governance().isEmpty()) {
      try {
        Governance.TxGovernanceWithRaw gw = Governance.fromTxBodyWithRaw(bodyBytes);
        gov = gw.gov();
        if (!gov.isEmpty()) {
          govs.add(
              epoch >= 0
                  ? new GovState.TxGov(
                      ConwayTx.txId(bodyBytes), gov, gw.rawProcedures(), epoch, lifetime)
                  : new GovState.TxGov(ConwayTx.txId(bodyBytes), gov));
        }
      } catch (RuntimeException e) {
        recordDrop("proposals/votes", where, e);
      }
    }
    if (!preDecoded.certificates().isEmpty()) {
      try {
        DelegationCerts.TxDelegations d = DelegationCerts.fromTxBody(bodyBytes);
        certs = d;
        if (!d.isEmpty()) {
          dels.add(d);
        }
        if (!d.dRepUnregistrations().isEmpty()) {
          cleanups.add(new DRepVoteCleanup(govs.size(), d.dRepUnregistrations()));
        }
      } catch (RuntimeException e) {
        recordDrop("delegation certs", where, e);
      }
    }
    DRepActivity.TxActivity act = DRepActivity.TxActivity.of(gov, certs);
    if (!act.isEmpty()) {
      acts.add(act);
    }
  }

  /** One level of {@link #collectTxGovernance}: the governance and certificates of one body. */
  private void collectLevelGovernance(
      java.util.List<GovState.TxGov> govs,
      java.util.List<DelegationCerts.TxDelegations> dels,
      java.util.List<DRepActivity.TxActivity> acts,
      java.util.List<DRepVoteCleanup> cleanups,
      byte[] bodyBytes,
      String where,
      long epoch,
      long lifetime) {
    Governance.TxGovernance gov = Governance.TxGovernance.EMPTY;
    DelegationCerts.TxDelegations certs = DelegationCerts.TxDelegations.EMPTY;
    try {
      // Capture the verbatim proposal_procedure CBOR too, so a post-snapshot proposal serialises
      // byte-exactly over GetProposals (31). When meta capture is on, table it with proposedIn =
      // this epoch and the raw procedures; otherwise fold meta-less (the legacy TxGov).
      Governance.TxGovernanceWithRaw gw = Governance.fromTxBodyWithRaw(bodyBytes);
      gov = gw.gov();
      if (!gov.isEmpty()) {
        govs.add(
            epoch >= 0
                ? new GovState.TxGov(
                    ConwayTx.txId(bodyBytes), gov, gw.rawProcedures(), epoch, lifetime)
                : new GovState.TxGov(ConwayTx.txId(bodyBytes), gov));
      }
    } catch (RuntimeException e) {
      recordDrop("proposals/votes", where, e);
    }
    try {
      DelegationCerts.TxDelegations d = DelegationCerts.fromTxBody(bodyBytes);
      certs = d;
      if (!d.isEmpty()) {
        dels.add(d);
      }
      if (!d.dRepUnregistrations().isEmpty()) {
        // After this transaction's own governance, which is in govs by now (Gov.hs:611-613).
        cleanups.add(new DRepVoteCleanup(govs.size(), d.dRepUnregistrations()));
      }
    } catch (RuntimeException e) {
      recordDrop("delegation certs", where, e);
    }
    // The DRep expiry rules of this transaction: its proposals and DRep votes, then its DRep
    // certificates. A half that failed to decode was counted as a drop above, which already stops
    // the expiry tracking (activityHole).
    DRepActivity.TxActivity act = DRepActivity.TxActivity.of(gov, certs);
    if (!act.isEmpty()) {
      acts.add(act);
    }
  }

  /**
   * Seal the pending undo delta (#28) — everything touched since the previous checkpoint — as the
   * checkpoint for {@code point}, so a later reorg can restore the exact state at this point, and
   * advance {@code currentPoint}. Package-visible so tests can drive the fold-then-commit rhythm
   * without assembling a full block (cf. {@code applyTxBody}).
   */
  synchronized void commitCheckpoint(LedgerPoint point) {
    commitCheckpoint(point, null);
  }

  private void commitCheckpoint(LedgerPoint point, GovState prePrune) {
    history.addLast(
        new Checkpoint(
            point,
            pendingTabled,
            pendingMeta,
            pendingVotes,
            pendingDelegations,
            pendingRegistered,
            pendingDrepDelegs,
            pendingCommitteeHot,
            pendingCommitteeAnchors,
            pendingPostTickCommitteeHot,
            pendingPostTickPoolVotes,
            prePrune,
            pendingMajor,
            pendingDRepActivity));
    while (history.size() > maxHistory) {
      historyFloor = history.removeFirst().point();
    }
    pendingTabled = new java.util.LinkedHashMap<>();
    pendingMeta = new java.util.LinkedHashMap<>();
    pendingVotes = new java.util.LinkedHashMap<>();
    pendingDelegations = new java.util.LinkedHashMap<>();
    pendingRegistered = new java.util.LinkedHashMap<>();
    pendingDrepDelegs = new java.util.LinkedHashMap<>();
    pendingCommitteeHot = new java.util.LinkedHashMap<>();
    pendingCommitteeAnchors = new java.util.LinkedHashMap<>();
    pendingPostTickCommitteeHot = new java.util.LinkedHashSet<>();
    pendingPostTickPoolVotes = new java.util.LinkedHashMap<>();
    pendingMajor = null;
    pendingDRepActivity = null;
    currentPoint = point;
  }

  /**
   * Test-only observability (#28): the total number of undo-delta entries retained across the whole
   * bounded {@link #history} — the quantity the fix bounds to governance/delegation TRAFFIC across
   * the retained window, not to state size × {@code maxHistory}. Package-visible so a regression
   * test can pin it directly instead of reaching into the private {@link Checkpoint} fields via
   * reflection (cf. {@code commitCheckpoint}, also a test seam).
   */
  synchronized int retainedDeltaEntryCount() {
    int total = 0;
    for (Checkpoint c : history) {
      total +=
          c.priorTabled().size()
              + c.priorMeta().size()
              + c.priorVotes().size()
              + c.priorDelegations().size()
              + c.priorRegistered().size()
              + c.priorDrepDelegs().size()
              + c.priorCommitteeHot().size()
              + c.priorCommitteeAnchors().size();
    }
    return total;
  }

  /**
   * Merge the ids one fold is ABOUT to touch into the pending undo delta (#28), capturing each id's
   * CURRENT (pre-fold) value the first time it is touched since the last {@link #commitCheckpoint}
   * ({@code computeIfAbsent}, so a later fold in the same pending window does not clobber the value
   * as of the last checkpoint with an intermediate one). Must run with the OLD {@link #govState}
   * still in place — call before folding this {@code TxGovernance} in.
   */
  private void recordPendingGovTouches(byte[] txId, Governance.TxGovernance gov) {
    for (int i = 0; i < gov.proposals().size(); i++) {
      Governance.GovActionId id = new Governance.GovActionId(txId, i);
      pendingTabled.computeIfAbsent(id, govState::proposal);
      pendingMeta.computeIfAbsent(id, govState::proposalMeta);
    }
    gov.votes()
        .values()
        .forEach(
            perAction ->
                perAction
                    .keySet()
                    .forEach(id -> pendingVotes.computeIfAbsent(id, govState::votesFor)));
    if (!inPreTickClosure) {
      // #6379: a stake-pool vote folded after the tick (the ranking block's own transactions, not
      // the pre-tick EB closure) stands against the boundary's retired-pool prune.
      for (java.util.Map.Entry<
              Governance.Voter, java.util.Map<Governance.GovActionId, Governance.Vote>>
          byVoter : gov.votes().entrySet()) {
        if (byVoter.getKey().role() != Governance.Role.POOL_KEY) {
          continue;
        }
        for (Governance.GovActionId id : byVoter.getValue().keySet()) {
          pendingPostTickPoolVotes
              .computeIfAbsent(id, k -> new java.util.LinkedHashSet<>())
              .add(byVoter.getKey());
        }
      }
    }
  }

  /** As {@link #recordPendingGovTouches}, for a fold's touched stakers / DRep credentials. */
  private void recordPendingDelTouches(DelegationCerts.TxDelegations d) {
    for (DelegationCerts.VoteDelegation vd : d.voteDelegations()) {
      pendingDelegations.computeIfAbsent(vd.staker(), delegationState::delegationOf);
      Credential neu = credentialOf(vd.target());
      touchDrepSet(neu);
      java.util.Optional<DelegationCerts.DRep> prior = delegationState.delegationOf(vd.staker());
      Credential old = prior.isPresent() ? credentialOf(prior.get()) : null;
      boolean insertOnly =
          neu != null
              && (prior.isEmpty() || protocolMajor < VoteDelegationState.POST_BOOTSTRAP_MAJOR);
      if (!insertOnly && old != null && !old.equals(neu)) {
        touchDrepSet(old);
      }
    }
    for (Credential cred : d.dRepRegistrations()) {
      pendingRegistered.computeIfAbsent(cred, delegationState::isRegistered);
    }
    for (Credential cred : d.dRepUnregistrations()) {
      pendingRegistered.computeIfAbsent(cred, delegationState::isRegistered);
      touchDrepSet(cred);
      // Unreg clears every staker still in this DRep's set. Snapshot them first or a reorg
      // cannot put the account delegation back.
      for (Credential staker : delegationState.delegatorsOf(cred)) {
        pendingDelegations.computeIfAbsent(staker, delegationState::delegationOf);
      }
    }
    for (Credential staker : d.stakeDeregistrations()) {
      pendingDelegations.computeIfAbsent(staker, delegationState::delegationOf);
      delegationState.delegationOf(staker).ifPresent(drep -> touchDrepSet(credentialOf(drep)));
    }
    for (DelegationCerts.CommitteeCert c : d.committeeCerts()) {
      pendingCommitteeHot.computeIfAbsent(
          c.cold(), cold -> java.util.Optional.ofNullable(committeeHotKeys.get(cold)));
      pendingCommitteeAnchors.computeIfAbsent(
          c.cold(), cold -> java.util.Optional.ofNullable(committeeResignationAnchors.get(cold)));
      if (!inPreTickClosure) {
        // Post-tick ranking-block touch: the epoch-boundary prune exempts exactly these.
        pendingPostTickCommitteeHot.add(c.cold());
      }
    }
  }

  /** First-touch snapshot of {@code drep}'s member set, before this window changes it. */
  private void touchDrepSet(Credential drep) {
    if (drep == null) {
      return;
    }
    pendingDrepDelegs.computeIfAbsent(drep, delegationState::delegatorsOf);
  }

  private static Credential credentialOf(DelegationCerts.DRep drep) {
    return drep instanceof DelegationCerts.DRep.Credentialed c ? c.credential() : null;
  }

  /**
   * L-GOVPRUNE: remove what the epoch boundary at {@code point} removes from the proposal set — the
   * {@code enacted} and {@code expired} ids RATIFY decided, plus the siblings and descendants
   * upstream's {@code proposalsApplyEnactment} drops with them ({@link
   * GovState#idsRemovedByEnactment}). Without this nothing ever left the tabled set on the live
   * path: an enacted {@code TreasuryWithdrawals} or {@code InfoAction} (no prev-action chain to
   * stop it) stayed eligible to be ratified again every boundary, and N2C {@code GetProposals}
   * served actions the network removed epochs ago.
   *
   * <p>Reorg-exact. The removal is recorded in the checkpoint of {@code point} — the block the
   * boundary fires on, which this tracker has normally just committed — as the same first-touch
   * undo delta a fold records, plus the pre-prune state for ordering (see {@link
   * Checkpoint#prePrune}); a rollback below {@code point} restores every removed proposal, its
   * votes and meta, at its original position. A {@code point} this tracker is already past is
   * refused (nothing removed): pruning out of order could not be undone precisely.
   *
   * @return the ids actually removed
   */
  public synchronized java.util.Set<Governance.GovActionId> pruneRatified(
      LedgerPoint point,
      java.util.List<Governance.GovActionId> enacted,
      java.util.Collection<Governance.GovActionId> expired) {
    if (decisionLog != null) {
      decisionLog.govPrune(currentPoint, point, enacted, expired);
    }
    java.util.Set<Governance.GovActionId> removed =
        govState.idsRemovedByEnactment(enacted, expired);
    if (removed.isEmpty()) {
      return removed;
    }
    boolean atNewestCheckpoint =
        currentPoint != null
            && currentPoint.equals(point)
            && !history.isEmpty()
            && history.peekLast().point().equals(point);
    if (!atNewestCheckpoint && currentPoint != null && point.slot() <= currentPoint.slot()) {
      LOG.log(
          System.Logger.Level.WARNING,
          "governance: refusing to prune ratified proposals at "
              + point
              + " — the tracker is at "
              + currentPoint
              + "; the proposals stay tabled");
      return java.util.Set.of();
    }
    GovState before = govState;
    // HC54: stage against the newest checkpoint in place and swap it only once the work below has
    // succeeded; unlinking it first lost the block's whole undo delta on a throw in between.
    Checkpoint newest = atNewestCheckpoint ? history.peekLast() : null;
    java.util.Map<Governance.GovActionId, java.util.Optional<Governance.ProposalProcedure>> tabled =
        newest != null ? newest.priorTabled() : pendingTabled;
    java.util.Map<Governance.GovActionId, java.util.Optional<GovState.ProposalMeta>> meta =
        newest != null ? newest.priorMeta() : pendingMeta;
    java.util.Map<Governance.GovActionId, java.util.Map<Governance.Voter, Governance.Vote>> votes =
        newest != null ? newest.priorVotes() : pendingVotes;
    for (Governance.GovActionId id : removed) {
      tabled.computeIfAbsent(id, govState::proposal);
      meta.computeIfAbsent(id, govState::proposalMeta);
      votes.computeIfAbsent(id, govState::votesFor);
    }
    govState = govState.removeProposals(removed);
    if (newest != null) {
      history.removeLast();
      history.addLast(
          new Checkpoint(
              newest.point(),
              tabled,
              meta,
              votes,
              newest.priorDelegations(),
              newest.priorRegistered(),
              newest.priorDrepDelegs(),
              newest.priorCommitteeHot(),
              newest.priorCommitteeAnchors(),
              newest.postTickCommitteeHot(),
              newest.postTickPoolVotes(),
              newest.prePrune() != null ? newest.prePrune() : before,
              newest.priorMajor(),
              newest.priorDRepActivity()));
    } else {
      commitCheckpoint(point, before); // a boundary block this tracker did not fold (see javadoc)
    }
    return removed;
  }

  /**
   * WS48: drop the hot key of every cold credential that is not a member of the committee the
   * boundary at {@code point} put in force. Upstream EPOCH sets the committee to the enacted one
   * and then intersects the committee state with its members (cardano-ledger {@code a8202cd7f3}
   * {@code Conway/Rules/Epoch.hs:325,345-347}, {@code updateCommitteeState} at {@code :423-427};
   * Dijkstra {@code Rules/Epoch.hs:185,205}). A member is any cold credential in that committee,
   * including one whose term has expired; after a {@code NoConfidence} there is none, so {@code
   * members} is empty and every key goes. A removed member that a later {@code UpdateCommittee}
   * re-adds, or a proposed member whose {@code UpdateCommittee} was not enacted at this boundary,
   * must authorize again.
   *
   * <p>Upstream applies the block that crosses the boundary after EPOCH, so that block's own {@code
   * auth_committee_hot} / {@code resign_committee_cold} certificates are not pruned here. This
   * tracker has already folded that block when the boundary sink runs, so a credential the block
   * touched keeps its folded value: that equals pruning the state before the block and then
   * applying the block.
   *
   * <p>Reorg-exact, like {@link #pruneRatified}: each removed key goes into the undo delta of the
   * checkpoint at {@code point}, so a rollback below it restores the key. A {@code point} this
   * tracker is already past is refused (nothing removed).
   *
   * @return the cold credentials whose key was removed
   */
  public synchronized java.util.Set<Credential> pruneCommitteeHotKeys(
      LedgerPoint point, java.util.Set<Credential> members) {
    java.util.Objects.requireNonNull(members, "members");
    if (decisionLog != null) {
      decisionLog.govCommitteePrune(currentPoint, point, members);
    }
    boolean atNewestCheckpoint =
        currentPoint != null
            && currentPoint.equals(point)
            && !history.isEmpty()
            && history.peekLast().point().equals(point);
    if (!atNewestCheckpoint && currentPoint != null && point.slot() <= currentPoint.slot()) {
      LOG.log(
          System.Logger.Level.WARNING,
          "governance: refusing to prune committee hot keys at "
              + point
              + " — the tracker is at "
              + currentPoint
              + "; the keys stay");
      return java.util.Set.of();
    }
    Checkpoint newest = atNewestCheckpoint ? history.peekLast() : null;
    java.util.Map<Credential, java.util.Optional<java.util.Optional<Credential>>> undo =
        newest != null ? newest.priorCommitteeHot() : pendingCommitteeHot;
    // The credentials the crossing block's own post-tick certificates wrote. With no newest
    // checkpoint the block was not folded here, so nothing is exempt. Pre-tick EB-closure touches
    // are deliberately NOT exempt: upstream prunes them with every other non-member key.
    java.util.Set<Credential> crossingBlock =
        newest != null ? java.util.Set.copyOf(newest.postTickCommitteeHot()) : java.util.Set.of();
    java.util.Set<Credential> removed = new java.util.LinkedHashSet<>();
    for (java.util.Map.Entry<Credential, java.util.Optional<Credential>> e :
        committeeHotKeys.entrySet()) {
      Credential cold = e.getKey();
      if (!members.contains(cold) && !crossingBlock.contains(cold)) {
        removed.add(cold);
      }
    }
    java.util.Map<Credential, java.util.Optional<byte[]>> anchorUndo =
        newest != null ? newest.priorCommitteeAnchors() : pendingCommitteeAnchors;
    for (Credential cold : removed) {
      undo.computeIfAbsent(cold, c -> java.util.Optional.ofNullable(committeeHotKeys.get(c)));
      anchorUndo.computeIfAbsent(
          cold, c -> java.util.Optional.ofNullable(committeeResignationAnchors.get(c)));
      committeeHotKeys.remove(cold);
      // The prune intersects the committee state with the enacted members; an anchor belongs to
      // a resignation entry, so a pruned member's anchor goes with it (a re-added member must
      // authorize — and resign — again).
      committeeResignationAnchors.remove(cold);
    }
    if (newest == null && !removed.isEmpty()) {
      commitCheckpoint(point, null); // a boundary block this tracker did not fold (see javadoc)
    }
    return removed;
  }

  /**
   * Fold one transaction's committee certificates into {@link #committeeHotKeys}, in certificate
   * order: an {@code auth_committee_hot} binds (or rebinds) the cold credential's hot key, a {@code
   * resign_committee_cold} records the resigned marker ({@code Optional.empty()}), exactly
   * upstream's {@code Map.insert coldCred (CommitteeHotCredential hot | CommitteeMemberResigned)}.
   */
  private void applyCommitteeCerts(DelegationCerts.TxDelegations d) {
    for (DelegationCerts.CommitteeCert c : d.committeeCerts()) {
      committeeHotKeys.put(c.cold(), c.hot());
      // Gate-2 overlay rule, live: a resignation stores its anchor verbatim (canonical 82 form
      // from the decoder); an authorization and an anchorless resignation clear the entry, so
      // the map never serves a stale anchor after the member moved on.
      if (c.hot().isEmpty() && c.anchorCbor().isPresent()) {
        committeeResignationAnchors.put(c.cold(), c.anchorCbor().orElseThrow());
      } else {
        committeeResignationAnchors.remove(c.cold());
      }
    }
  }

  /**
   * Fold one valid transaction body's governance (proposals + votes) and vote-delegation
   * certificates into the running state. Public for unit tests that drive a fold without a full
   * block, including a from-genesis boot test in another package.
   *
   * <p><b>Defensive:</b> a failure to decode the governance/delegation content of a single
   * transaction is caught and skipped — it must never propagate out and stall the follow loop. The
   * governance state feeds future enactment, not block validity, so a best-effort skip is safe and
   * far preferable to wedging the follower on one surprising transaction (cf. the non-canonical
   * integer that stalled the catch-up).
   */
  public synchronized void applyTxBody(byte[] bodyBytes) {
    applyTxBody(bodyBytes, -1);
  }

  /**
   * Fold one valid tx body, recording the byte-exact {@code GovActionState} meta ({@code
   * gasProposedIn = epoch}, verbatim procedure, {@code gasExpiresAfter = epoch +
   * govActionLifetime}) for the proposals it tables when {@code epoch >= 0}. {@code epoch < 0}
   * folds meta-less (the legacy path). Package-visible for unit testing the meta capture without a
   * full block.
   */
  synchronized void applyTxBody(byte[] bodyBytes, long epoch) {
    // Read the CURRENTLY-ENACTED govActionLifetime now (see applyBlock / the field Javadoc): a
    // ParameterChange enacted before this tx is reflected in the tabled proposal's expiry.
    long lifetime = govActionLifetime.getAsLong();
    try {
      if (epoch >= 0 && lifetime >= 0) {
        Governance.TxGovernanceWithRaw gw = Governance.fromTxBodyWithRaw(bodyBytes);
        if (!gw.gov().isEmpty()) {
          recordPendingGovTouches(ConwayTx.txId(bodyBytes), gw.gov());
          govState =
              govState.applyAll(
                  java.util.List.of(
                      new GovState.TxGov(
                          ConwayTx.txId(bodyBytes),
                          gw.gov(),
                          gw.rawProcedures(),
                          epoch,
                          lifetime)));
        }
      } else {
        Governance.TxGovernance gov = Governance.fromTxBody(bodyBytes);
        if (!gov.isEmpty()) {
          recordPendingGovTouches(ConwayTx.txId(bodyBytes), gov);
          govState = govState.applyTx(ConwayTx.txId(bodyBytes), gov);
        }
      }
    } catch (RuntimeException e) {
      recordDrop("proposals/votes", epoch >= 0 ? ("epoch " + epoch) : "epoch unknown", e);
    }
    DelegationCerts.TxDelegations certs = DelegationCerts.TxDelegations.EMPTY;
    try {
      DelegationCerts.TxDelegations delegations = DelegationCerts.fromTxBody(bodyBytes);
      certs = delegations;
      if (!delegations.isEmpty()) {
        recordPendingDelTouches(delegations);
        delegationState = delegationState.applyAll(java.util.List.of(delegations), protocolMajor);
        applyCommitteeCerts(delegations); // K-ENACTSEED, as in applyBlock
        // As in applyBlock: after this transaction's own votes, folded above.
        dropDRepVotes(delegations.dRepUnregistrations());
      }
    } catch (RuntimeException e) {
      recordDrop("delegation certs", epoch >= 0 ? ("epoch " + epoch) : "epoch unknown", e);
    }
    // The DRep expiry rules, as in applyBlock. Only a tracked state decodes the votes again.
    if (govState.drepActivity().tracked()) {
      java.util.List<DRepActivity.TxActivity> acts = new java.util.ArrayList<>();
      try {
        DRepActivity.TxActivity act =
            DRepActivity.TxActivity.of(Governance.fromTxBody(bodyBytes), certs);
        if (!act.isEmpty()) {
          acts.add(act);
        }
      } catch (RuntimeException alreadyCounted) {
        // the governance half did not decode: counted as a drop above
      }
      foldDRepActivity(acts, epoch, dRepActivity.getAsLong());
    } else {
      activityHole = false;
    }
  }

  /**
   * Count + name a dropped transaction (task #27): increments {@link #droppedTxCount}, records
   * {@link #lastDropReason}, and logs — with enough context (what failed, where, and the permanent
   * consequence) that the line is actionable rather than noise to scroll past.
   */
  private void recordDrop(String what, String where, RuntimeException cause) {
    activityHole = true; // the dropped transaction's votes and DRep certificates are unknown
    String reason = what + " at " + where + ": " + cause;
    lastDropReason = reason;
    long total = droppedTxCount.incrementAndGet();
    LOG.log(
        System.Logger.Level.WARNING,
        "governance: DROPPED a tx whose "
            + reason
            + " — this tx's effect is now PERMANENTLY missing from the governance/delegation view"
            + " (total dropped so far: "
            + total
            + ")");
  }

  /**
   * Every transaction dropped since this tracker was created (never reset by a reorg — see the
   * field Javadoc). Zero means the governance/delegation view folded has applied every transaction
   * it was ever handed; nonzero means it is a KNOWN-incomplete, plausible-but-lossy view.
   */
  public long droppedTxCount() {
    return droppedTxCount.get();
  }

  /** The most recent drop's description ({@code ""} while {@link #droppedTxCount()} is 0). */
  public String lastDropReason() {
    return lastDropReason;
  }

  @Override
  public synchronized void rollbackTo(LedgerPoint point) {
    if (point == null) {
      return;
    }
    // CON5-1: an open (uncommitted) window is newer than every retained checkpoint — unwind it
    // first, before the early return (a rollback onto the current point is exactly the
    // CompositeBlockSink compensation for a failed fold) and before the checkpoint merge below
    // (whose absolute assignments would otherwise land on still-mutated state and whose clear
    // would drop the window's undo).
    unwindPendingChanges();
    // Not a real rewind (forward / idempotent): leave the state and history as they are.
    if (currentPoint != null && point.slot() >= currentPoint.slot()) {
      return;
    }
    wrongEra.rollbackTo(point); // CN2: the era floor follows the chain back
    // Merge every checkpoint above the target (#28: newest→oldest) into one set of overrides. Later
    // puts in this loop (older checkpoints) overwrite earlier ones, so the surviving value per
    // touched id/staker/DRep is from the OLDEST undone checkpoint — the value immediately before
    // the
    // WHOLE undone range, i.e. exactly the state at the rollback target. Mirrors
    // SnapshotUtxoLsm#restoreSettledBelowFrontier's newest→oldest undo-log replay.
    java.util.Map<Governance.GovActionId, java.util.Optional<Governance.ProposalProcedure>>
        tabledOverrides = new java.util.LinkedHashMap<>();
    java.util.Map<Governance.GovActionId, java.util.Optional<GovState.ProposalMeta>> metaOverrides =
        new java.util.LinkedHashMap<>();
    java.util.Map<Governance.GovActionId, java.util.Map<Governance.Voter, Governance.Vote>>
        votesOverrides = new java.util.LinkedHashMap<>();
    java.util.Map<Credential, java.util.Optional<DelegationCerts.DRep>> delegationOverrides =
        new java.util.LinkedHashMap<>();
    java.util.Map<Credential, Boolean> registeredOverrides = new java.util.LinkedHashMap<>();
    java.util.Map<Credential, Set<Credential>> drepSetOverrides = new java.util.LinkedHashMap<>();
    java.util.Map<Credential, java.util.Optional<java.util.Optional<Credential>>>
        committeeOverrides = new java.util.LinkedHashMap<>();
    java.util.Map<Credential, java.util.Optional<byte[]>> anchorOverrides =
        new java.util.LinkedHashMap<>();
    GovState orderBase = null; // L-GOVPRUNE: the OLDEST undone pre-prune state, if any
    Integer majorBase = null; // WS37 L1: the OLDEST undone prior major, if any
    // The DRep activity at the target: the value from before the OLDEST undone change, or, when
    // nothing undone changed it, the one in force now. An open window's change is newer than every
    // committed one, so it is undone first.
    DRepActivity activityAtTarget =
        pendingDRepActivity != null ? pendingDRepActivity : govState.drepActivity();
    while (!history.isEmpty() && history.peekLast().point().slot() > point.slot()) {
      Checkpoint c = history.removeLast();
      if (c.prePrune() != null) {
        orderBase = c.prePrune();
      }
      if (c.priorMajor() != null) {
        majorBase = c.priorMajor();
      }
      if (c.priorDRepActivity() != null) {
        activityAtTarget = c.priorDRepActivity();
      }
      tabledOverrides.putAll(c.priorTabled());
      metaOverrides.putAll(c.priorMeta());
      votesOverrides.putAll(c.priorVotes());
      delegationOverrides.putAll(c.priorDelegations());
      registeredOverrides.putAll(c.priorRegistered());
      drepSetOverrides.putAll(c.priorDrepDelegs());
      committeeOverrides.putAll(c.priorCommitteeHot());
      anchorOverrides.putAll(c.priorCommitteeAnchors());
    }
    // X18: whether the state below is the one at the target. Only a reorg deeper than the bounded
    // history is not; it keeps the Conway translation decided, so it stays untracked (seed below).
    boolean exactAtTarget = true;
    if (history.isEmpty() && (historyFloor == null || point.slot() < historyFloor.slot())) {
      // Nothing survives and the target is below everything the deltas reach. Either no checkpoint
      // was ever dropped, so the state before the oldest one is the seed; or the target is below
      // the newest dropped one (a reorg deeper than our bounded history — already refused
      // upstream) and the merged overrides are incomplete for that depth. Restore the seed state
      // directly, exactly as before #28.
      exactAtTarget = historyFloor == null;
      govState = seedGovState;
      delegationState = seedDelegationState;
      committeeHotKeys = new java.util.LinkedHashMap<>(seedCommitteeHotKeys);
      committeeResignationAnchors = new java.util.LinkedHashMap<>(seedCommitteeResignationAnchors);
      historyFloor = null;
    } else {
      // N11: this is also the branch for a rollback that undoes EVERY retained checkpoint down to
      // the history floor (after more than maxHistory blocks, the block exactly maxHistory below
      // the tip). The merged overrides are complete for it: they are the state at the floor.
      govState =
          reconstructGovState(
                  orderBase != null ? orderBase : govState,
                  tabledOverrides,
                  metaOverrides,
                  votesOverrides)
              .withDRepActivity(activityAtTarget);
      delegationState =
          reconstructDelegationState(delegationOverrides, registeredOverrides, drepSetOverrides);
      // The committee authorizations undo the same way as every other delta: restore each touched
      // cold credential to the value it held immediately before the undone range.
      committeeOverrides.forEach(
          (cold, entry) -> {
            if (entry.isPresent()) {
              committeeHotKeys.put(cold, entry.get()); // a hot credential or the resigned marker
            } else {
              committeeHotKeys.remove(cold); // it had never authorised
            }
          });
      // The resignation anchors undo the same way: restore each touched cold credential to the
      // bytes it held immediately before the undone range.
      anchorOverrides.forEach(
          (cold, anchor) -> {
            if (anchor.isPresent()) {
              committeeResignationAnchors.put(cold, anchor.get().clone());
            } else {
              committeeResignationAnchors.remove(cold); // it held no anchor
            }
          });
    }
    if (majorBase != null) {
      protocolMajor = majorBase;
      delegationState = delegationState.withEnactedMajor(majorBase);
    }
    if (exactAtTarget && conwayEntry != null && point.slot() < conwayEntry.slot()) {
      // X18: the block that decided the Conway translation is undone; its re-fold decides again.
      conwayEntry = null;
      translatedIntoConway = false;
    }
    currentPoint = point;
    // Any not-yet-committed delta was captured against the now-superseded pre-rollback state.
    pendingTabled = new java.util.LinkedHashMap<>();
    pendingMeta = new java.util.LinkedHashMap<>();
    pendingVotes = new java.util.LinkedHashMap<>();
    pendingDelegations = new java.util.LinkedHashMap<>();
    pendingRegistered = new java.util.LinkedHashMap<>();
    pendingDrepDelegs = new java.util.LinkedHashMap<>();
    pendingCommitteeHot = new java.util.LinkedHashMap<>();
    pendingCommitteeAnchors = new java.util.LinkedHashMap<>();
    pendingPostTickCommitteeHot = new java.util.LinkedHashSet<>();
    pendingPostTickPoolVotes = new java.util.LinkedHashMap<>();
    pendingMajor = null;
    pendingDRepActivity = null;
    activityHole = false;
  }

  /**
   * HC21: the governance a LocalStateQuery at a past point reads — proposals and votes, the vote
   * delegations and the DRep activity — as values that stay exact however the tracker moves on.
   */
  public record PointState(GovState govState, VoteDelegationState delegationState) {}

  /**
   * One-line retained range for the wbheld ancestor diagnostic ({@code
   * -Dcardano.bean.multipeer.ledgerGate.ancestorDiag=true}): the checkpoint history window, the
   * history floor, the bound, and the applied tip. Read-only; callers log it when a fork's
   * ancestor has no governance state.
   */
  public synchronized String diagRetainedRange() {
    String window =
        history.isEmpty()
            ? "none"
            : history.peekFirst().point().slot()
                + ".."
                + history.peekLast().point().slot()
                + "#"
                + history.size();
    return "history=["
        + window
        + "] floor="
        + (historyFloor == null ? "none" : String.valueOf(historyFloor.slot()))
        + " maxHistory="
        + maxHistory
        + " tip="
        + (currentPoint == null ? "none" : String.valueOf(currentPoint.slot()));
  }

  /**
   * HC21: the governance at {@code point}, read-only: the current point, any retained checkpoint's
   * point, or the history floor (the point just below the oldest retained checkpoint, whose state
   * every retained delta together reconstructs). Empty for any other point. Both values are
   * immutable or persistent, so the caller may keep them.
   */
  public synchronized java.util.Optional<PointState> pointState(LedgerPoint point) {
    if (point == null) {
      return java.util.Optional.empty();
    }
    if (!pendingDelegations.isEmpty()
        || !pendingRegistered.isEmpty()
        || !pendingDrepDelegs.isEmpty()
        || !pendingTabled.isEmpty()
        || !pendingMeta.isEmpty()
        || !pendingVotes.isEmpty()
        || pendingMajor != null
        || pendingDRepActivity != null) {
      // An open (uncommitted) window: the live values are between two points. A query acquires
      // under the adoption lock, so this is not reached; refuse rather than mix.
      return java.util.Optional.empty();
    }
    if (currentPoint != null && currentPoint.equals(point)) {
      return java.util.Optional.of(new PointState(govState, delegationState));
    }
    java.util.Map<Governance.GovActionId, java.util.Optional<Governance.ProposalProcedure>>
        tabledOverrides = new java.util.LinkedHashMap<>();
    java.util.Map<Governance.GovActionId, java.util.Optional<GovState.ProposalMeta>> metaOverrides =
        new java.util.LinkedHashMap<>();
    java.util.Map<Governance.GovActionId, java.util.Map<Governance.Voter, Governance.Vote>>
        votesOverrides = new java.util.LinkedHashMap<>();
    java.util.Map<Credential, java.util.Optional<DelegationCerts.DRep>> delegationOverrides =
        new java.util.LinkedHashMap<>();
    java.util.Map<Credential, Boolean> registeredOverrides = new java.util.LinkedHashMap<>();
    java.util.Map<Credential, Set<Credential>> drepSetOverrides = new java.util.LinkedHashMap<>();
    GovState orderBase = null;
    Integer majorBase = null;
    DRepActivity activityAtPoint = govState.drepActivity();
    boolean found = false;
    for (java.util.Iterator<Checkpoint> it = history.descendingIterator(); it.hasNext(); ) {
      Checkpoint c = it.next();
      if (c.point().equals(point)) {
        found = true;
        break;
      }
      if (c.point().slot() <= point.slot()) {
        break;
      }
      if (c.prePrune() != null) {
        orderBase = c.prePrune();
      }
      if (c.priorMajor() != null) {
        majorBase = c.priorMajor();
      }
      if (c.priorDRepActivity() != null) {
        activityAtPoint = c.priorDRepActivity();
      }
      tabledOverrides.putAll(c.priorTabled());
      metaOverrides.putAll(c.priorMeta());
      votesOverrides.putAll(c.priorVotes());
      delegationOverrides.putAll(c.priorDelegations());
      registeredOverrides.putAll(c.priorRegistered());
      drepSetOverrides.putAll(c.priorDrepDelegs());
    }
    // The state below the oldest retained checkpoint: the floor's, or — while no checkpoint has
    // been dropped — the seed's, at the anchor the boot named (pointStateAnchor).
    boolean belowOldest =
        (historyFloor != null
                ? historyFloor.equals(point)
                : pointStateAnchor != null && pointStateAnchor.equals(point))
            && (history.isEmpty() || history.peekFirst().point().slot() > point.slot());
    if (!found && !belowOldest) {
      return java.util.Optional.empty();
    }
    GovState gov =
        reconstructGovState(
                orderBase != null ? orderBase : govState,
                tabledOverrides,
                metaOverrides,
                votesOverrides)
            .withDRepActivity(activityAtPoint);
    VoteDelegationState delegations =
        reconstructDelegationState(delegationOverrides, registeredOverrides, drepSetOverrides);
    if (majorBase != null) {
      delegations = delegations.withEnactedMajor(majorBase);
    }
    return java.util.Optional.of(new PointState(gov, delegations));
  }

  /**
   * Reconstruct governance at an exact retained canonical point without changing the live tracker
   * or consuming rollback history. Candidate-branch validation uses this read-only projection.
   */
  public synchronized java.util.Optional<GovState> govStateAt(LedgerPoint point) {
    if (point == null) {
      return java.util.Optional.empty();
    }
    LedgerPoint live = liveStatePoint();
    if (live != null && live.equals(point)) {
      return java.util.Optional.of(govState);
    }
    java.util.Map<Governance.GovActionId, java.util.Optional<Governance.ProposalProcedure>>
        tabledOverrides = new java.util.LinkedHashMap<>();
    java.util.Map<Governance.GovActionId, java.util.Optional<GovState.ProposalMeta>> metaOverrides =
        new java.util.LinkedHashMap<>();
    java.util.Map<Governance.GovActionId, java.util.Map<Governance.Voter, Governance.Vote>>
        votesOverrides = new java.util.LinkedHashMap<>();
    // The seed / eviction floor is inclusive: undoing every retained checkpoint reaches it.
    boolean found = point.equals(historyFloor);
    GovState orderBase = null; // L-GOVPRUNE: as in rollbackTo
    DRepActivity activityAtPoint = // as in rollbackTo
        pendingDRepActivity != null ? pendingDRepActivity : govState.drepActivity();
    for (java.util.Iterator<Checkpoint> it = history.descendingIterator(); it.hasNext(); ) {
      Checkpoint checkpoint = it.next();
      if (checkpoint.point().equals(point)) {
        found = true;
        break;
      }
      if (checkpoint.point().slot() <= point.slot()) {
        break;
      }
      if (checkpoint.prePrune() != null) {
        orderBase = checkpoint.prePrune();
      }
      if (checkpoint.priorDRepActivity() != null) {
        activityAtPoint = checkpoint.priorDRepActivity();
      }
      tabledOverrides.putAll(checkpoint.priorTabled());
      metaOverrides.putAll(checkpoint.priorMeta());
      votesOverrides.putAll(checkpoint.priorVotes());
    }
    // H2/N3: only an ORIGIN query against an ORIGIN anchor or floor resolves below the
    // oldest retained checkpoint — the young genesis window, where the seed is the genesis
    // governance. A snapshot or TRUST boot's point-state anchor (or a history floor at any
    // other point) keeps reading empty here, exactly as on master: only pointState (the LSQ
    // path) answers those. The walk above already undid every checkpoint, so the base it
    // reconstructs from is the genesis state.
    boolean belowOldest =
        LedgerPoint.ORIGIN.equals(point)
            && (historyFloor != null
                ? LedgerPoint.ORIGIN.equals(historyFloor)
                : LedgerPoint.ORIGIN.equals(pointStateAnchor))
            && (history.isEmpty() || history.peekFirst().point().slot() > point.slot());
    if (!found && !belowOldest) {
      return java.util.Optional.empty();
    }
    return java.util.Optional.of(
        reconstructGovState(
                orderBase != null ? orderBase : govState,
                tabledOverrides,
                metaOverrides,
                votesOverrides)
            .withDRepActivity(activityAtPoint));
  }

  /**
   * Reconstruct the {@link GovState} at the rollback target: the current live state with the
   * (already newest→oldest merged) undo overrides applied — one O(current-state-size) copy at
   * rollback time (rare: an actual reorg, not every block), never retained. Reuses {@link
   * GovState#restore}, the same decomposed-field reconstruction the checkpoint-resume path (#157)
   * already relies on.
   */
  private GovState reconstructGovState(
      GovState base,
      java.util.Map<Governance.GovActionId, java.util.Optional<Governance.ProposalProcedure>>
          tabledOverrides,
      java.util.Map<Governance.GovActionId, java.util.Optional<GovState.ProposalMeta>>
          metaOverrides,
      java.util.Map<Governance.GovActionId, java.util.Map<Governance.Voter, Governance.Vote>>
          votesOverrides) {
    if (tabledOverrides.isEmpty() && metaOverrides.isEmpty() && votesOverrides.isEmpty()) {
      return base; // nothing above the target touched governance
    }
    java.util.Map<Governance.GovActionId, Governance.ProposalProcedure> tabled =
        new java.util.LinkedHashMap<>(base.tabledProposals());
    tabledOverrides.forEach(
        (id, prior) -> {
          if (prior.isPresent()) {
            tabled.put(id, prior.get());
          } else {
            tabled.remove(id);
          }
        });
    java.util.Map<Governance.GovActionId, GovState.ProposalMeta> meta =
        new java.util.LinkedHashMap<>();
    for (Governance.GovActionId id : base.postSnapshotProposalIds()) {
      base.proposalMeta(id).ifPresent(m -> meta.put(id, m));
    }
    metaOverrides.forEach(
        (id, prior) -> {
          if (prior.isPresent()) {
            meta.put(id, prior.get());
          } else {
            meta.remove(id);
          }
        });
    java.util.Map<Governance.GovActionId, java.util.Map<Governance.Voter, Governance.Vote>> votes =
        new java.util.LinkedHashMap<>(base.votes());
    votesOverrides.forEach(
        (id, priorVotes) -> {
          if (priorVotes.isEmpty()) {
            votes.remove(id);
          } else {
            votes.put(id, priorVotes);
          }
        });
    return GovState.restore(tabled, votes, meta); // the DRep activity is the caller's to put back
  }

  /**
   * Restore the account map and the reverse sets from the undo record. The sets are not rebuilt
   * from the account map: a major-9 staker can belong to more than one {@code drepDelegs}. The
   * state puts the recorded values back onto itself ({@link VoteDelegationState#withRestored}), so
   * a rollback costs in proportion to what the undone blocks touched, not to the whole state.
   */
  private VoteDelegationState reconstructDelegationState(
      java.util.Map<Credential, java.util.Optional<DelegationCerts.DRep>> delegationOverrides,
      java.util.Map<Credential, Boolean> registeredOverrides,
      java.util.Map<Credential, Set<Credential>> drepSetOverrides) {
    if (delegationOverrides.isEmpty()
        && registeredOverrides.isEmpty()
        && drepSetOverrides.isEmpty()) {
      return delegationState; // nothing above the target touched delegations
    }
    return delegationState.withRestored(delegationOverrides, registeredOverrides, drepSetOverrides);
  }

  /** The snapshot {@code RatifyState}, or null on a from-genesis boot. */
  public synchronized com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.DecodedRatifyState
      snapshotRatify() {
    return snapshotRatify;
  }

  /** Install the snapshot's forced {@code DRComplete} {@code RatifyState}. */
  public synchronized void seedSnapshotRatify(
      com.zw3rk.bean.ledger.conway.SnapshotGovStateLoader.DecodedRatifyState state) {
    this.snapshotRatify = java.util.Objects.requireNonNull(state, "state");
  }

  /**
   * The point of the last folded block, empty before the first fold. Deliberately not {@link
   * BlockSink#appliedPoint()}: that one is the follow loop's resume point and this tracker has
   * never taken part in it. Lock-free: reads the volatile point published at commit and rollback.
   */
  public java.util.Optional<LedgerPoint> lastFoldedPoint() {
    return java.util.Optional.ofNullable(currentPoint);
  }

  /** The governance state (tabled proposals + votes) as of the last applied block. */
  public synchronized GovState govState() {
    return govState;
  }

  /** The point of the newest committed checkpoint, or null before the first folded block. */
  public synchronized LedgerPoint currentPoint() {
    return currentPoint;
  }

  /**
   * Seed the point this tracker resumes from (the TRUST checkpoint's settled point), so the first
   * fold after the seed attributes its pre-tick EB closure to the seeded parent epoch. Call before
   * the first {@link #applyBlock}: this is a seed, not a fold, so it takes no undo delta.
   */
  public synchronized void seedPoint(LedgerPoint point) {
    this.seedPoint = point;
  }

  /**
   * HC21: name the point the seed state is at (the snapshot or resume point, which the ledger
   * journal names as its anchor), so {@link #pointState} answers there while no checkpoint has
   * been dropped: the state below the oldest retained checkpoint is then the seed. Ignored once a
   * block is folded. Separate from {@link #seedPoint}, which only the TRUST resume sets (CON11-1),
   * and from {@link #seedAnchor} (see {@link #pointStateAnchor}).
   */
  public synchronized void seedPointStateAnchor(LedgerPoint point) {
    if (point != null && history.isEmpty() && historyFloor == null && currentPoint == null) {
      this.pointStateAnchor = point;
    }
  }

  /** The vote-delegation state (staker → DRep, registered DReps) as of the last applied block. */
  public synchronized VoteDelegationState delegationState() {
    return delegationState;
  }

  /**
   * WS87: install the snapshot DRep pulser's own epoch + verbatim {@code GovActionState} map (keyed
   * by gov-action id) this tracker should carry — from a fresh snapshot boot ({@code
   * SnapshotGovStateLoader#loadPulserGovActionStatesRaw}) or a TRUST-resumed checkpoint's own
   * format-3 fields, carrying it forward. A no-op for an empty map (nothing to carry — a
   * from-genesis boot, or a checkpoint written with no pulser).
   */
  public synchronized void seedSnapshotPulser(
      long epoch, java.util.Map<Governance.GovActionId, byte[]> raw) {
    if (raw.isEmpty()) {
      return;
    }
    this.snapshotPulserEpoch = epoch;
    this.snapshotPulserRaw = java.util.Map.copyOf(raw);
  }

  /**
   * The seeded snapshot pulser's own epoch, while this tracker's current epoch has not yet moved
   * past it — empty once it has (the pulser is then stale: a stock node's own pulser has since
   * moved on too, per {@code GovStateCheckpointCodec}'s format-3 javadoc), or if none was ever
   * seeded. {@link #currentPoint} is null right after seeding (before the first {@link
   * #applyBlock}), which counts as "still at the seeded epoch" — the common case, since seeding
   * happens at construction, before any fold.
   */
  public synchronized java.util.OptionalLong snapshotPulserEpoch() {
    if (snapshotPulserEpoch < 0) {
      return java.util.OptionalLong.empty();
    }
    long at =
        currentPoint == null || slotToEpoch == null
            ? snapshotPulserEpoch
            : slotToEpoch.applyAsLong(currentPoint.slot());
    return at <= snapshotPulserEpoch
        ? java.util.OptionalLong.of(snapshotPulserEpoch)
        : java.util.OptionalLong.empty();
  }

  /**
   * The seeded snapshot pulser's raw map, or empty under the same condition as {@link
   * #snapshotPulserEpoch()}.
   */
  public synchronized java.util.Map<Governance.GovActionId, byte[]> snapshotPulserRaw() {
    return snapshotPulserEpoch().isPresent() ? snapshotPulserRaw : java.util.Map.of();
  }

  /**
   * Enacted protocol major for {@code delegVote} / the Conway bootstrap bug. Nothing known starts
   * at Conway genesis major 9, not at 10: a chain that really starts at 9 must still see the
   * crossing ({@code HardFork.hs:75-105}, {@code Epoch.hs:367-374}). A from-genesis boot with a
   * positive genesis protocol major calls {@link #seedProtocolMajor} before any certificate. That
   * seed does not migrate. Major 9 remains only when genesis is absent or the major is not
   * positive. Snapshot boot also uses {@link #seedProtocolMajor} so a chain already past major 10
   * is not migrated again.
   */
  private int protocolMajor = VoteDelegationState.CONWAY_GENESIS_MAJOR;

  /** CN2: refuses (gated) or counts a block whose era is older than the chain's era floor. */
  private WrongEraGuard wrongEra = new WrongEraGuard();

  /** CN2: replace the wrong-era guard (tests, and a boot that wires the gate explicitly). */
  public synchronized void setWrongEraGuard(WrongEraGuard guard) {
    this.wrongEra = java.util.Objects.requireNonNull(guard, "guard");
  }

  /** CN2: the wrong-era guard, for the counter. */
  public WrongEraGuard wrongEraGuard() {
    return wrongEra;
  }

  /** Told the enacted major after this tracker has applied it, so the σ index can follow. */
  private java.util.function.IntConsumer protocolMajorListener = major -> {};

  public synchronized void onDRepProtocolMajor(java.util.function.IntConsumer listener) {
    this.protocolMajorListener = listener == null ? major -> {} : listener;
  }

  /**
   * Install the major already in force (snapshot served pparams) without the major-10 migration.
   * The migration runs only when a later enactment crosses into major 10.
   */
  public synchronized void seedProtocolMajor(int major) {
    this.protocolMajor = major;
    this.delegationState = delegationState.withEnactedMajor(major);
    protocolMajorListener.accept(major);
  }

  /**
   * Apply an enacted major. A crossing into 10 runs the {@code HardFork.hs:82-102} migration.
   *
   * <p>WS37 L1: the RATIFY sinks call this after the boundary block is committed. Upstream runs
   * HARDFORK inside that block's EPOCH transition ({@code Conway/Rules/Epoch.hs:371-375}), so the
   * migration's undo and the prior major go into THAT block's checkpoint, as {@link #pruneRatified}
   * does, not into the next block's. A rollback below the block restores both. With an open pending
   * window (the fold-then-commit test rhythm) they join that window instead.
   */
  public synchronized void setProtocolMajor(int major) {
    if (decisionLog != null) {
      decisionLog.govMajor(currentPoint, major);
    }
    // CN18: at the block's epoch tick (inTick) the newest checkpoint is the PARENT's; the major
    // belongs to the block being folded, whose undo is the open window.
    boolean atTick = inTick;
    boolean changes = major != protocolMajor;
    // HC54: stage against the newest checkpoint in place and swap it only once the migration below
    // has succeeded; unlinking it first lost the block's whole undo delta on a throw in between.
    Checkpoint newest = !atTick && atNewestCommittedBlock() ? history.peekLast() : null;
    java.util.Map<Credential, java.util.Optional<DelegationCerts.DRep>> delegationsUndo =
        newest != null ? newest.priorDelegations() : pendingDelegations;
    java.util.Map<Credential, Set<Credential>> drepSetsUndo =
        newest != null ? newest.priorDrepDelegs() : pendingDrepDelegs;
    Integer priorMajor = newest != null ? newest.priorMajor() : pendingMajor;
    if (priorMajor == null && major != protocolMajor) {
      priorMajor = protocolMajor;
    }
    if (protocolMajor < VoteDelegationState.POST_BOOTSTRAP_MAJOR
        && major >= VoteDelegationState.POST_BOOTSTRAP_MAJOR) {
      for (Credential drep : delegationState.drepDelegs().keySet()) {
        drepSetsUndo.computeIfAbsent(drep, delegationState::delegatorsOf);
      }
      for (java.util.Map.Entry<Credential, DelegationCerts.DRep> e :
          delegationState.delegations().entrySet()) {
        delegationsUndo.computeIfAbsent(e.getKey(), delegationState::delegationOf);
        Credential target = credentialOf(e.getValue());
        if (target != null) {
          drepSetsUndo.computeIfAbsent(target, delegationState::delegatorsOf);
        }
      }
      delegationState = delegationState.migrateIntoProtocolVersion10();
    }
    this.delegationState = delegationState.withEnactedMajor(major);
    this.protocolMajor = major;
    if (newest != null) {
      history.removeLast();
      history.addLast(
          new Checkpoint(
              newest.point(),
              newest.priorTabled(),
              newest.priorMeta(),
              newest.priorVotes(),
              newest.priorDelegations(),
              newest.priorRegistered(),
              newest.priorDrepDelegs(),
              newest.priorCommitteeHot(),
              newest.priorCommitteeAnchors(),
              newest.postTickCommitteeHot(),
              newest.postTickPoolVotes(),
              newest.prePrune(),
              priorMajor,
              newest.priorDRepActivity()));
    } else {
      pendingMajor = priorMajor;
    }
    if (atTick) {
      // CN18: σ is not folding this block yet, so a listener call would land in σ's PARENT frame.
      // σ pulls this record at its own tick, inside the block's frame (tickMajorFor).
      if (changes) {
        tickMajor = new TickMajor(tickPoint, major, delegationState.registeredDReps());
      }
      return;
    }
    protocolMajorListener.accept(major);
  }

  /** True while the armed epoch tick of the block being folded runs (CN18). */
  private boolean inTick;

  /** The block being folded while {@link #inTick}. */
  private LedgerPoint tickPoint;

  /** The major the tick of the most recent fold adopted, or null (CN18). */
  private TickMajor tickMajor;

  /**
   * CN18: a major the epoch tick of {@code point}'s block put in force before its transactions
   * folded.
   *
   * @param registeredDReps the DReps registered at the tick (the parent's), for σ's migration
   */
  public record TickMajor(LedgerPoint point, int major, Set<Credential> registeredDReps) {}

  /**
   * CN18: the major adopted at {@code point}'s own epoch tick, for σ to apply inside its frame of
   * the same block. Empty for any other point, or when the tick changed nothing.
   */
  public synchronized java.util.Optional<TickMajor> tickMajorFor(LedgerPoint point) {
    TickMajor t = tickMajor;
    return t != null && t.point().equals(point)
        ? java.util.Optional.of(t)
        : java.util.Optional.empty();
  }

  /**
   * True when this tracker sits exactly at its newest committed checkpoint with nothing pending:
   * the instant after {@link #applyBlock} committed a block, where the boundary sinks run.
   */
  private boolean atNewestCommittedBlock() {
    return currentPoint != null
        && !history.isEmpty()
        && history.peekLast().point().equals(currentPoint)
        && pendingMajor == null
        && pendingDRepActivity == null
        && pendingTabled.isEmpty()
        && pendingMeta.isEmpty()
        && pendingVotes.isEmpty()
        && pendingDelegations.isEmpty()
        && pendingRegistered.isEmpty()
        && pendingDrepDelegs.isEmpty()
        && pendingCommitteeHot.isEmpty();
  }
}
