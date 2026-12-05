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
package com.zw3rk.bean.node;

import static com.zw3rk.bean.node.FullNodeMain.requireProducerValidationStateSource;
import static com.zw3rk.bean.node.GovernanceBoot.enactedProtocolMajor;

import com.zw3rk.bean.consensus.ledger.LedgerView;
import com.zw3rk.bean.consensus.ledger.LiveLedger;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.leios.LeiosEbValidatingGate;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import java.util.Collection;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;

/**
 * The boot steps that wire the live parent state into the stateful validation rules and then arm
 * them: certificate/reward state from the {@link LedgerStateTracker}, governance state from the
 * {@link GovernanceTracker}. Each step keeps the order the rules depend on — require the source to
 * exist, wire it, then arm the rule — because arming first would fail every affected transaction
 * (the arm re-validates what the mempool holds) and skipping the arm would admit them unchecked.
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain.run} so the order is testable against real
 * mempools and validators instead of by reading the source. The logger keeps {@code FullNodeMain}'s
 * name so the log lines are unchanged.
 */
public final class StatefulValidationWiring {

  // The logger keeps FullNodeMain's name so every moved log line reads exactly as before.
  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  private StatefulValidationWiring() {}

  /**
   * Boot step: refuse a full-validation producer whose ledger or governance tracker is missing,
   * then publish the ledger tracker (treasury pot, σ census) and wire and arm its certificate and
   * reward state. Moved verbatim from {@link FullNodeMain#run}.
   *
   * <p><b>Tests only; production must use the guarded eight-argument overload below.</b> This
   * legacy form has no slot-to-epoch schedule and no NDC-B22 guard, so a producer armed through it
   * would not refuse to start without the map. It is package-private and its only caller is a test
   * ({@code Regression_adversarial_state_tracker_startup}); {@code LedgerStage} calls the guarded
   * form, and {@code Regression_b22_wiring_invariants} fails if a production source calls this one.
   */
  static void armLedgerStateSources(
      boolean producerMode,
      Mempool mempool,
      LedgerStateTracker ledgerStateTracker,
      GovernanceTracker governanceTracker,
      BlockValidator blockValidator,
      AtomicReference<LedgerStateTracker> treasurySource,
      AtomicReference<LedgerStateTracker> sigmaFoldReport) {
    armLedgerStateSources(
        producerMode,
        mempool,
        ledgerStateTracker,
        governanceTracker,
        blockValidator,
        treasurySource,
        sigmaFoldReport,
        CommitteeStateSource.UNWIRED);
  }

  /**
   * {@link #armLedgerStateSources} with the committee seam (NDC-4 committee): the validators judge
   * the committee certificates and committee voters against {@code committee}. {@link
   * CommitteeStateSource#UNWIRED} keeps the pre-committee behaviour.
   */
  static void armLedgerStateSources(
      boolean producerMode,
      Mempool mempool,
      LedgerStateTracker ledgerStateTracker,
      GovernanceTracker governanceTracker,
      BlockValidator blockValidator,
      AtomicReference<LedgerStateTracker> treasurySource,
      AtomicReference<LedgerStateTracker> sigmaFoldReport,
      CommitteeStateSource committee) {
    armLedgerStateSources(
        producerMode,
        mempool,
        ledgerStateTracker,
        governanceTracker,
        blockValidator,
        treasurySource,
        sigmaFoldReport,
        committee,
        null);
  }

  /**
   * {@link #armLedgerStateSources} with the slot-to-epoch schedule the ledger tracker and the
   * RATIFY monitor already share (NDC-B20): the mempool's forge state then carries the forging
   * slot's epoch on every boot arm, snapshot and from-genesis alike, which the forge's boundary
   * withhold ({@code ForgeRetention}) compares with the ledger's and the monitor's epoch.
   */
  static void armLedgerStateSources(
      boolean producerMode,
      Mempool mempool,
      LedgerStateTracker ledgerStateTracker,
      GovernanceTracker governanceTracker,
      BlockValidator blockValidator,
      AtomicReference<LedgerStateTracker> treasurySource,
      AtomicReference<LedgerStateTracker> sigmaFoldReport,
      CommitteeStateSource committee,
      java.util.function.LongUnaryOperator epochOfSlot) {
    // Stateful rules must never be conditionally left unarmed on a producer that can admit and
    // forge transactions. Abort explicitly before any source/require pair is wired: arming a
    // null source would fail every affected transaction, while silently skipping require would
    // admit transactions without the rule. Follow-only monitors retain their diagnostic posture,
    // and a relaxed producer remains governed by the existing forge-safe readiness gate.
    requireProducerValidationStateSource(
        producerMode,
        mempool.isFullValidationEnabled(),
        ledgerStateTracker != null,
        "certificate/reward ledger state");
    requireProducerValidationStateSource(
        producerMode,
        mempool.isFullValidationEnabled(),
        governanceTracker != null,
        "governance state");
    // NDC-B20: with a committee seam wired, the forge's boundary withhold compares the forging
    // slot's epoch with the ledger's and the monitor's. A producer with no slot-to-epoch map would
    // read the forging slot's epoch as unknown and sign what a stock node refuses at the boundary,
    // silently; refuse to start instead. An unwired committee (no RATIFY seed) never prunes
    // anything, so nothing is compared and nothing is required (NDC-B1).
    requireProducerValidationStateSource(
        producerMode,
        mempool.isFullValidationEnabled(),
        epochOfSlot != null || !committee.wired(),
        "slot-to-epoch schedule (forge-epoch bounds: committee/governance boundary withhold)");
    // Publish the live σ tracker to the always-on status loop (see sigmaFoldReport above) so the
    // σ-fold census — including any drop the boot replay already recorded on this same
    // LedgerState — is re-reported every 30s instead of scrolling away.
    treasurySource.set(ledgerStateTracker); // L-RAT: arm the governance enactor's treasury pot
    sigmaFoldReport.set(ledgerStateTracker);
    wireLedgerStateIntoMempool(ledgerStateTracker, mempool, blockValidator, committee, epochOfSlot);
  }

  /**
   * {@link #armLedgerStateSources} with the slot-to-epoch schedule the ledger tracker and the
   * RATIFY monitor already share (NDC-B20): the mempool's forge state then carries the forging
   * slot's epoch on every boot arm, snapshot and from-genesis alike, which the forge's NDC-B22
   * empty-body rule compares with the ledger's epoch. A full-validation producer without the
   * schedule refuses to start (never fail open).
   */
  static void armLedgerStateSources(
      boolean producerMode,
      Mempool mempool,
      LedgerStateTracker ledgerStateTracker,
      GovernanceTracker governanceTracker,
      BlockValidator blockValidator,
      AtomicReference<LedgerStateTracker> treasurySource,
      AtomicReference<LedgerStateTracker> sigmaFoldReport,
      java.util.function.LongUnaryOperator epochOfSlot) {
    requireProducerValidationStateSource(
        producerMode,
        mempool.isFullValidationEnabled(),
        ledgerStateTracker != null,
        "certificate/reward ledger state");
    requireProducerValidationStateSource(
        producerMode,
        mempool.isFullValidationEnabled(),
        governanceTracker != null,
        "governance state");
    // NDC-B22: the forge signs an empty body when the forging slot's epoch is ahead of the
    // ledger's. That needs the forging slot's epoch. A producer with no slot-to-epoch map would
    // read it as unknown and sign, into the first block of an epoch, what every stock node
    // refuses after the boundary tick, silently; refuse to start instead. Never fail open (owner
    // decision 2026-10-19).
    requireProducerValidationStateSource(
        producerMode,
        mempool.isFullValidationEnabled(),
        epochOfSlot != null,
        "slot-to-epoch schedule (forge epoch: the NDC-B22 empty body at an epoch boundary, X45,"
            + " pool-retirement bound)");
    treasurySource.set(ledgerStateTracker); // L-RAT: arm the governance enactor's treasury pot
    sigmaFoldReport.set(ledgerStateTracker);
    wireLedgerStateIntoMempool(ledgerStateTracker, mempool, blockValidator, epochOfSlot);
  }

  /**
   * Wire the live ledger-state tracker into the mempool and (if present) the block validator: the
   * σ-dependent readiness gate and the #204 reward/registration + cert state that the withdrawal
   * drain rule checks. A null tracker is reported loudly (withdrawal-bearing txs are then refused
   * at admission). Extracted verbatim from the boot sequence (GOD-2); behaviour-identical. Inputs
   * are distinct types, so the extraction introduces no argument transposition.
   *
   * <p><b>Tests only; production must use the guarded {@code armLedgerStateSources} (eight
   * arguments).</b> This form passes no slot-to-epoch schedule, so the mempool's forge epoch stays
   * as it was and the NDC-B22 empty-body rule is unevaluable for it. It stays {@code public} only
   * because an existing test in another package ({@code node.regression}) calls it; no production
   * source does, and {@code Regression_b22_wiring_invariants} fails if one does.
   */
  public static void wireLedgerStateIntoMempool(
      LedgerStateTracker ledgerStateTracker, Mempool mempool, BlockValidator blockValidator) {
    wireLedgerStateIntoMempool(
        ledgerStateTracker, mempool, blockValidator, CommitteeStateSource.UNWIRED);
  }

  /**
   * {@link #wireLedgerStateIntoMempool(LedgerStateTracker, Mempool, BlockValidator)} with the
   * committee seam: the mempool's certificate snapshots (and through them the forge re-check) and
   * the block validator's carry {@code committee}, so the committee rules have a state to judge.
   */
  static void wireLedgerStateIntoMempool(
      LedgerStateTracker ledgerStateTracker,
      Mempool mempool,
      BlockValidator blockValidator,
      CommitteeStateSource committee) {
    wireLedgerStateIntoMempool(ledgerStateTracker, mempool, blockValidator, committee, null);
  }

  /**
   * {@link #wireLedgerStateIntoMempool(LedgerStateTracker, Mempool, BlockValidator)} with the
   * slot-to-epoch schedule (NDC-B20): {@code epochOfSlot} gives the forge state the forging slot's
   * epoch. Null {@code epochOfSlot} leaves the mempool's map as it is. The committee seam is
   * unwired.
   */
  static void wireLedgerStateIntoMempool(
      LedgerStateTracker ledgerStateTracker,
      Mempool mempool,
      BlockValidator blockValidator,
      java.util.function.LongUnaryOperator epochOfSlot) {
    wireLedgerStateIntoMempool(
        ledgerStateTracker, mempool, blockValidator, CommitteeStateSource.UNWIRED, epochOfSlot);
  }

  /**
   * {@link #wireLedgerStateIntoMempool(LedgerStateTracker, Mempool, BlockValidator,
   * CommitteeStateSource)} with the slot-to-epoch schedule (NDC-B20): {@code epochOfSlot} gives the
   * forge state the forging slot's epoch, and the committee seam gives it the epoch the RATIFY
   * monitor has entered (NDC-B21). Null {@code epochOfSlot} leaves the mempool's map as it is.
   */
  static void wireLedgerStateIntoMempool(
      LedgerStateTracker ledgerStateTracker,
      Mempool mempool,
      BlockValidator blockValidator,
      CommitteeStateSource committee,
      java.util.function.LongUnaryOperator epochOfSlot) {
    if (ledgerStateTracker != null) {
      mempool.setSigmaDependentStateReady(ledgerStateTracker::sigmaDependentStateReady);
    }

    // #204: publish the live reward/registration state to everything that decides withdrawals.
    // The tracker — not the raw LedgerState — is the production boundary: LedgerState is
    // explicitly unsynchronized and confinement is the caller's job, while the mempool is driven
    // by many protocol threads; the tracker resolves a whole batch under its own monitor.
    //
    // This wiring is what keeps the drain rule's fail-closed posture from costing liveness: the
    // validator refuses any withdrawal-bearing transaction it cannot check, so an unwired node
    // would reject legitimate reward withdrawals at admission (and flag them on followed blocks).
    // A null tracker is therefore reported loudly rather than passed over in silence.
    if (ledgerStateTracker != null) {
      mempool.setRewardAccounts(ledgerStateTracker);
      // NDC-B12: the committee rides in the snapshot at the ledger point the snapshot describes,
      // for admission, revalidation and the forge re-check alike.
      mempool.setCertStateSource(
          committee.decorateAtParent(
              ledgerStateTracker::certStateForValidation,
              () -> ledgerStateTracker.appliedPoint().orElse(null)));
      mempool.requireCertState();
      // ISVALID-GAPS item 1: the treasury-value rule. Enforced at admission, monitored on blocks.
      mempool.setTreasury(ledgerStateTracker::treasuryInEpoch);
      // NDC-B18 fix4 (m1): the epoch the ledger has reached, so the forge's NDC-B22 empty-body
      // rule and committee withhold key on the epoch relation itself and not only on the treasury
      // pots being seeded.
      mempool.setLedgerEpochSource(ledgerStateTracker::currentEpoch);
      if (epochOfSlot != null) {
        // NDC-B20: the forging slot's epoch on every boot arm, in the tracker's own schedule. The
        // snapshot arms set the same map in buildSnapshotValidators; the from-genesis arm set none,
        // so its forge read the epoch as unknown and the boundary withhold never fired.
        mempool.setEpochOfSlot(epochOfSlot);
      }
      // NDC-B21: the epoch the RATIFY monitor has entered; null (not wired) without a monitor.
      mempool.setRatifyEnteredEpochSource(committee.enteredEpochSource());
      // WS11: drepDelegs lives on the ledger. Empty after a pre-v10 restore is unknown, not a
      // reject. The boolean delegation view stays the governance tracker's.
      LedgerValidator.DRepDelegatorIndex delegators =
          new LedgerValidator.DRepDelegatorIndex() {
            @Override
            public java.util.Set<Credential> delegatorsOf(Credential drep) {
              return ledgerStateTracker.drepDelegatorsOf(drep);
            }

            @Override
            public boolean cleared(Credential staker) {
              return ledgerStateTracker.drepDelegationCleared(staker);
            }
          };
      mempool.setDRepDelegatorIndex(delegators);
      // WS47 / W42-7-R1: VRFKeyHashAlreadyRegistered. The source counts occurrences so a key held
      // by more than one pool is visible. Enforced at admission and forge, monitored on blocks.
      LedgerValidator.PoolVrfKeyHashSource poolVrfKeys = ledgerStateTracker.poolVrfKeyHashSource();
      mempool.setPoolVrfKeyHashSource(poolVrfKeys);
      // W49: BlsKeyAlreadyRegistered. The source answers live ownership by canonical-key hash.
      // Enforced at admission and forge, monitored on blocks (BlockValidator forwards it).
      mempool.setPoolBlsKeyHashSource(ledgerStateTracker.poolBlsKeyHashSource());
      if (blockValidator != null) {
        blockValidator.setTreasury(ledgerStateTracker::treasuryInEpoch);
        blockValidator.setDRepDelegatorIndex(delegators);
        blockValidator.setRewardAccounts(ledgerStateTracker);
        blockValidator.setRewardHistory(ledgerStateTracker::lookupAt);
        // K-KPARAM / WS33 stale-pin review: historyPinStale covers BOTH lookupAt and certStateAt —
        // they share the same bounded undo journal (LedgerState.history) — so one clock protects
        // both the reward and the cert pin from the same lazy-lookup-throws-late defect the UTxO
        // pin had (SnapshotUtxoLsm.parentPinStale).
        blockValidator.setRewardHistoryClock(ledgerStateTracker::historyPinStale);
        blockValidator.setValidationCertStateSource(ledgerStateTracker::certStateForValidation);
        blockValidator.setCommitteeSource(committee.supplier());
        blockValidator.setCommitteeAtPoint(committee.atPoint());
        blockValidator.setCertHistory(ledgerStateTracker::certStateAt);
        blockValidator.requireValidationCertState();
        blockValidator.setPoolVrfKeyHashSource(poolVrfKeys);
        blockValidator.setPoolBlsKeyHashSource(ledgerStateTracker.poolBlsKeyHashSource());
        // FS-J2: the first block of an epoch is judged against the state after the transition into
        // that epoch, which this tracker applies only while it folds that block.
        blockValidator.setTickedLedger(ledgerStateTracker);
        // Peer-adoption fast path (backstop for boots that build the validator without the
        // mempool in scope, e.g. from-genesis): the block validator reuses Phase-2 verdicts the
        // mempool already verified at admission. Idempotent; an unwired validator evaluates
        // everything from scratch.
        blockValidator.setPhase2ReuseCache(mempool.phase2ReuseCache());
      }
    } else {
      LOG.log(
          System.Logger.Level.WARNING,
          "⚠ no live ledger-state tracker: the withdrawal drain rule (#204) cannot be checked, so"
              + " withdrawal-bearing transactions will be REFUSED at mempool admission and"
              + " reported as divergences on followed blocks");
    }
  }

  /**
   * ---- fold-l0 S4a (kept without the mempool wiring) ----
   *
   * <p>The (certState, point) pair from one {@link LiveLedger#atTip()} capture. Kept on the subset
   * branch (owner decision 2026-11-30: the mempool stays on the tracker) as the read helper for the
   * {@code LiveLedgerInCompositeProbeTest} acceptance test: the state's lazy cert read answers for
   * the capture's own point, or fails closed; an evicted capture throws {@link
   * LiveLedger.StateUnavailable} — the same fail-closed posture as today's {@code historyPinStale}
   * rule. Takes no ordering lock (M1): {@code atTip()} reads the volatile tip record and captures
   * under the component monitors only.
   */
  record CertStateAtPoint(CertState state, LedgerPoint point) {}

  /**
   * One {@link CertStateAtPoint} from the current tip. Package-visible for the in-composite probe
   * test.
   */
  static CertStateAtPoint liveCertStateAtPoint(
      LiveLedger live, Collection<Credential> credentials, Collection<String> poolIds) {
    try (LedgerView view = live.atTip()) {
      return new CertStateAtPoint(view.certState(credentials, poolIds), view.point());
    }
  }

  /**
   * Boot step: wire the live governance state into the mempool and the block validator, then arm
   * it, and seed the mempool's protocol major from the served pparams. A no-op without both a block
   * validator and a governance tracker. Moved verbatim from {@link FullNodeMain#run}.
   */
  public static void wireGovernanceValidation(
      Mempool mempool,
      BlockValidator blockValidator,
      GovernanceTracker governanceTracker,
      SnapshotNodeQueryState snapshotQueryState) {
    wireGovernanceValidation(mempool, blockValidator, governanceTracker, snapshotQueryState, false);
  }

  /**
   * As above. {@code resumed} is true when {@code governanceTracker} was restored from a TRUST
   * checkpoint; see {@link #drepMajorAtBoot}.
   */
  public static void wireGovernanceValidation(
      Mempool mempool,
      BlockValidator blockValidator,
      GovernanceTracker governanceTracker,
      SnapshotNodeQueryState snapshotQueryState,
      boolean resumed) {
    wireGovernanceValidation(
        mempool, blockValidator, governanceTracker, snapshotQueryState, resumed, false);
  }

  /**
   * As above. {@code fromGenesisMempool} is true when a from-genesis boot enabled full mempool
   * validation without a snapshot-seeded {@link BlockValidator} ({@code
   * bootStorage.fromGenesisMempoolBase() != null}).
   */
  public static void wireGovernanceValidation(
      Mempool mempool,
      BlockValidator blockValidator,
      GovernanceTracker governanceTracker,
      SnapshotNodeQueryState snapshotQueryState,
      boolean resumed,
      boolean fromGenesisMempool) {
    // GOV: wire the live governance state into the phase-1 block monitor so the DisallowedVoters
    // vote check can resolve each voted action's type (it defers to "unknown" until wired). The
    // proposal-deposit/network/treasury GOV checks already run in the monitor regardless.
    if (governanceTracker != null
        && (blockValidator != null || (fromGenesisMempool && mempool != null))) {
      com.zw3rk.bean.ledger.conway.LedgerValidator.DRepDelegationView drepDelegations =
          staker -> governanceTracker.delegationState().delegationOf(staker).isPresent();
      if (mempool != null) {
        mempool.setGovStateSource(governanceTracker::govState);
        mempool.requireGovState();
        mempool.setDRepDelegations(drepDelegations);
      }
      if (blockValidator != null) {
        blockValidator.setGovStateSource(governanceTracker::govState);
        blockValidator.requireGovState();
        // ISVALID-GAPS item 2: withdrawals from key-hash accounts need a DRep delegation (PV10-11).
        // The tracker's state holds the parent block's delegations; the validator overlays the
        // block's own. Enforced at admission, monitored on blocks.
        blockValidator.setDRepDelegations(drepDelegations);
        // MONITOR pins the delegation object at hand-off. The live view above stays synchronous.
        blockValidator.setDrepStateSource(governanceTracker::delegationState);
      }
      // The rule is gated on the enacted major (gone in Dijkstra), and the mempool learns it
      // only from the enact sink. Seed it from the served pparams, the block path's own source.
      if (snapshotQueryState != null && mempool != null) {
        try {
          int major = Math.toIntExact(enactedProtocolMajor(snapshotQueryState).getAsLong());
          mempool.setProtocolMajor(major);
        } catch (RuntimeException unreadable) {
          // keep the compiled-in default, as the block path's supplier does
        }
      }
      // The major is already in force. Seeding does not migrate a post-major-10 state.
      drepMajorAtBoot(resumed, governanceTracker, snapshotQueryState)
          .ifPresent(governanceTracker::seedProtocolMajor);
      LOG.log(
          System.Logger.Level.WARNING,
          "✓ GOV vote validation wired (DisallowedVoters, monitor mode)");
    }
  }

  /**
   * The enacted major the DRep-delegation indexes start from on this boot, or empty to keep the
   * default. The live pair and the settled checkpointer's pair are both seeded from here, so they
   * start from the same major (WS39).
   *
   * <ul>
   *   <li>TRUST resume ({@code resumed}): the major {@code restored} was restored with — the gov
   *       checkpoint's, the one the writing run had reached at the settled point. The served
   *       pparams on a resume are still the snapshot's and can name an older major.
   *   <li>Snapshot boot: the served pparams' major. Unreadable is empty, as the block path's own
   *       supplier falls back.
   * </ul>
   */
  static java.util.OptionalInt drepMajorAtBoot(
      boolean resumed, GovernanceTracker restored, SnapshotNodeQueryState served) {
    if (resumed && restored != null) {
      return java.util.OptionalInt.of(restored.delegationState().enactedMajor());
    }
    if (served == null) {
      return java.util.OptionalInt.empty();
    }
    try {
      return java.util.OptionalInt.of(Math.toIntExact(enactedProtocolMajor(served).getAsLong()));
    } catch (RuntimeException unreadable) {
      return java.util.OptionalInt.empty();
    }
  }

  /**
   * Boot step: construct Gate B, the Leios EB closure validator, over the live multi-fork UTxO's
   * selected handle and the live ledger, certificate and governance state. The ledger-bearing (CIP)
   * profile takes every live dependency; the DEMO profile keeps the reward wiring only. Moved
   * verbatim from {@link FullNodeMain#run}.
   */
  public static LeiosEbValidatingGate buildEbValidatingGate(
      NodeConfig.LeiosWire leiosWire,
      MultiForkUtxoSink liveForkSink,
      LeiosEbValidatingGate.Mode ebMode,
      SnapshotNodeQueryState snapshotQueryState,
      Optional<ShelleyGenesis> shelleyGenesis,
      int networkId,
      LedgerStateTracker ledgerStateTracker,
      GovernanceTracker governanceTracker) {
    if (leiosWire != NodeConfig.LeiosWire.DEMO) {
      // #204: the gate's validator fails closed on a withdrawal it cannot check, so the live
      // reward-account state is load-bearing for LIVENESS here, not just for correctness —
      // without it every certified EB carrying a withdrawal would be judged invalid.
      java.util.function.Supplier<ProtocolParams> liveEbProtocolParams =
          snapshotQueryState != null
              ? () ->
                  SnapshotLoader.protocolParamsFromArray(
                      snapshotQueryState.protocolParametersCbor())
              : shelleyGenesis
                  .<java.util.function.Supplier<ProtocolParams>>map(
                      genesis -> genesis::protocolParams)
                  .orElse(() -> null);
      // H-09 / #204: ledger-bearing CIP construction. Every live dependency is wired before
      // missing-state/undecodable paths fail the closure. MONITOR remains default.
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(
              liveForkSink != null ? liveForkSink::selectedHandle : () -> null,
              ebMode,
              liveEbProtocolParams,
              networkId,
              ledgerStateTracker,
              ledgerStateTracker::certStateForValidation,
              governanceTracker != null ? governanceTracker::govState : () -> null);
      if (ledgerStateTracker != null) {
        // The fold path's account/certificate views are this tracker's LIVE state; its applied
        // point tells Gate B when a boot replay judges a CertRB the tracker is already past.
        gate.setAccountStateApplied(ledgerStateTracker::appliedPointLockFree);
      }
      if (liveForkSink != null) {
        gate.setExactBase(liveForkSink::handleAt); // vote-time check reads the exact RB point
        // ...and only once σ and governance have folded that same block (they fold after the UTxO).
        java.util.List<
                java.util.function.Supplier<Optional<com.zw3rk.bean.ledger.conway.LedgerPoint>>>
            trackers = new java.util.ArrayList<>();
        if (ledgerStateTracker != null) {
          trackers.add(ledgerStateTracker::appliedPointLockFree);
        }
        if (governanceTracker != null) {
          trackers.add(governanceTracker::lastFoldedPoint);
        }
        gate.setAppliedTrackers(trackers);
      }
      return gate;
    } else {
      // The DEMO wire carries synthetic load entries that are not standalone transactions.
      // Name that capability explicitly; it retains #204 reward wiring for any decodable tx.
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(
              liveForkSink != null ? liveForkSink::selectedHandle : () -> null,
              ebMode,
              ledgerStateTracker);
      if (liveForkSink != null) {
        gate.setExactBase(liveForkSink::handleAt);
      }
      return gate;
    }
  }
}
