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

import com.zw3rk.bean.ledger.conway.Mempool.Tx;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * GOD-2 extraction of {@link Mempool}'s pre-sign forge-retention pass: the static {@link
 * #retainForgeable} re-judge, deliberately lock-free (T22) — it must never take the Mempool
 * monitor. {@link Mempool#retainForgeable(List, List, RewardAccountView)} and its four-argument
 * overload are one-line delegates here, so every call site is unchanged.
 */
public final class ForgeRetention {

  private static final System.Logger LOG = System.getLogger(ForgeRetention.class.getName());

  private static final HexFormat HEX = HexFormat.of(); // reused on the pre-sign re-judge path

  private ForgeRetention() {} // static-only

  /**
   * The last gate before signing — re-judge an already-packed transaction list, in packing order,
   * and return the prefix-consistent subset that is actually forgeable together.
   *
   * <p><b>Why a consistent held set is not enough.</b> Packing takes a <em>subset</em>: {@code
   * BlockPacker} skips a transaction that would exceed a size or exec-units limit and keeps
   * considering later ones. So the held set's invariants — each transaction resolves against the
   * tip plus its held ancestors, each withdrawal drains its account given the held predecessors —
   * do not survive into the packed body. Two ways that breaks a block, both from the same cause:
   *
   * <ul>
   *   <li><b>Reward accounts (#204).</b> A drains an account, later B withdraws 0 from it. Drop A
   *       for size, keep B, and the body declares a 0-withdrawal from an account that still holds a
   *       balance: {@code IncompleteWithdrawals}.
   *   <li><b>UTxO chains.</b> A produces an output B spends. Drop A, keep B, and B's input exists
   *       nowhere: {@code BadInputsUTxO}. Nothing else on the pre-sign path checks this — the
   *       mempool's own invariant covers the held set, not the packed subset.
   * </ul>
   *
   * <p>One ordered pass settles both, and settles them jointly: a transaction is kept only if every
   * input it takes from another <em>mempool</em> transaction comes from one already kept, and its
   * withdrawals drain the accounts as the kept predecessors leave them. A drop therefore
   * contributes neither outputs nor account effects, so dependents fall out in the same pass —
   * including the cross-dimension case where a withdrawal-dropped transaction was some later
   * transaction's UTxO ancestor. {@code heldSnapshot} is what distinguishes an input produced by a
   * mempool transaction from one already on chain; only the former can go missing this way.
   *
   * <p>Deliberately {@code static} and un-{@code synchronized}: the forge's build-read is lock-free
   * by design (T22 — a validating writer must never be able to starve it), so this must not take
   * the mempool monitor. It consults {@code accounts} for one batched lookup and nothing else.
   *
   * <p>Fails closed: with no account view wired, a withdrawal-bearing transaction is dropped rather
   * than signed unchecked. Such a transaction should never have been admitted — {@link
   * LedgerValidator} refuses them without a view — so in practice that drops nothing.
   *
   * <p>As {@link Mempool#retainForgeable(List, List, RewardAccountView)}, additionally re-checking
   * the packed subset against one certificate/governance parent snapshot and a progressive UTxO
   * overlay.
   */
  static List<Tx> retainForgeable(
      List<Tx> heldSnapshot,
      List<Tx> packed,
      RewardAccountView accounts,
      Mempool.ForgeValidationState parentState) {
    return retainForgeable(heldSnapshot, packed, accounts, parentState, LOG::log);
  }

  /**
   * As above, writing its log lines to {@code log} instead of straight to the logger (E15 a). A
   * pre-build runs this pass about 400 ms before the slot; its caller routes the lines through the
   * slot's telemetry sink, so they appear once, at forge time, and only for a body that is used.
   */
  public static List<Tx> retainForgeable(
      List<Tx> heldSnapshot,
      List<Tx> packed,
      RewardAccountView accounts,
      Mempool.ForgeValidationState parentState,
      java.util.function.BiConsumer<System.Logger.Level, String> log) {
    if (ledgerBoundaryAhead(parentState)) {
      // NDC-B22 belt: the production body supplier returns before it packs (ProducerWiring); a
      // packed list reaching this point with the ledger behind the forging slot's epoch (or an
      // epoch unknown on a wired source) means that layer was bypassed, so this WARNING is itself
      // a signal.
      boolean unknown = epochUnknownOnWiredSource(parentState);
      log.accept(
          System.Logger.Level.WARNING,
          "⚒️  signing no packed transaction: the block is in epoch "
              + describeEpoch(parentState.forgeEpoch())
              + ", which the ledger (epoch "
              + describeEpoch(parentState.ledgerEpoch())
              + ") has not entered (NDC-B22"
              + (unknown ? ", an epoch is unknown on a wired source: failing closed" : "")
              + ")");
      if (parentState.registrationRefusals() != null) {
        if (unknown) {
          parentState.registrationRefusals().noteEpochUnknownEmptyBody();
        } else {
          parentState.registrationRefusals().noteBoundaryEmptyBody();
        }
      }
      return List.of();
    }
    Set<Credential> union = new LinkedHashSet<>();
    Mempool.collectWithdrawalCredentials(packed, union);
    for (Tx tx : packed) {
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        LedgerValidator.collectStakeCredentials(level.conway(), union);
      }
    }
    LeiosPrototype activeGeneration =
        parentState != null && parentState.protocolMajor() >= 12
            ? TxAdmissionSeam.active().generationOverride().orElseGet(LeiosPrototype::active)
            : LeiosPrototype.active();
    RewardAccountView.Overlay overlay =
        union.isEmpty() || accounts == null
            ? null
            : new RewardAccountView.Overlay(accounts.lookup(union));
    if (overlay != null) {
      overlay.setWithdrawalPrototype(activeGeneration);
    }
    // Ids of every transaction (and sub-transaction level) the mempool holds: an input naming one
    // of these was produced inside the mempool, so it exists only if that producer is also in the
    // body. Any other input comes from the chain, where the held set's admission already
    // established that it resolves.
    Set<String> mempoolIds = new java.util.HashSet<>();
    for (Tx tx : heldSnapshot) {
      mempoolIds.add(HEX.formatHex(tx.transaction().txId()));
      for (TxLevelProjection.TxLevel level : tx.levels()) {
        mempoolIds.add(HEX.formatHex(level.txId()));
      }
    }
    Set<String> keptIds = new java.util.HashSet<>();
    List<Tx> kept = new ArrayList<>(packed.size());
    OverlayUtxoMap forgeUtxo =
        parentState == null || parentState.base() == null
            ? null
            : new OverlayUtxoMap(parentState.base());
    LedgerValidator parentStateValidator =
        forgeUtxo == null || parentState.pparams() == null
            ? null
            // L-NET: the mempool's own network, so the network-dependent rules (and the
            // address-shape re-check below) run here as they did at admission.
            : new LedgerValidator(forgeUtxo, parentState.pparams(), parentState.networkId());
    // The DRep set the packed subset is judged against: the tip, then each kept transaction.
    CertState.DRepRegistrations dreps = null;
    CertState currentCertState = null;
    GovState currentGovState = parentState == null ? null : parentState.govState();
    // X45: whether the forging slot's epoch starts after the ledger state's; computed once, on the
    // first packed transaction that declares a treasury or reads the committee (NDC-B12).
    Boolean treasuryAhead = null;
    // NDC-B20/B21: whether the RATIFY boundary work of the forging slot's epoch is not done; once.
    Boolean boundaryAhead = null;
    if (parentStateValidator != null) {
      parentStateValidator.setTreasury(treasuryOfForgeEpoch(parentState));
      parentStateValidator.setDRepDelegations(parentState.drepDelegations());
      parentStateValidator.setProtocolMajor(parentState.protocolMajor());
      // WB-11 (Fable R2): the retention recheck judges era-indexed rules by the birth-era floor
      // carried in the parent state. Without it a Conway-born chain at ledger major 8 rechecks
      // as Babbage here (notably requireWithdrawalsDelegated skips), while admission judged as
      // Conway — a transaction the parent state invalidated gets forged.
      parentStateValidator.setEraFloorMajor(parentState.eraFloorMajor());
      parentStateValidator.setWithdrawalPrototype(activeGeneration);
      parentStateValidator.setPoolVrfKeyHashSource(parentState.poolVrfKeyHashSource()); // WS47
      parentStateValidator.setPoolBlsKeyHashSource(parentState.poolBlsKeyHashSource()); // W49
      if (parentState.forgeEpoch() >= 0) {
        long forgeEpoch = parentState.forgeEpoch();
        parentStateValidator.setEpochOfSlot(ignored -> forgeEpoch);
        // NDC-3: vote expiry reads an epoch; the map above answers the forge epoch for any slot.
        parentStateValidator.setAdmissionSlotSource(() -> 0L);
      }
      CertStateSource certStateSource = parentState.certState();
      List<Transaction> packedTransactions = Mempool.transactions(List.of(), packed);
      // The source answers only for what it is asked about. A voting DRep is named by no
      // certificate, so the DRep credentials are requested on top of the certificate ones.
      Set<Credential> credentials =
          new LinkedHashSet<>(CertStateSource.credentialsFor(packedTransactions));
      credentials.addAll(LedgerValidator.drepCredentials(packedTransactions));
      currentCertState =
          certStateSource == null
              ? null
              : certStateSource.snapshot(
                  credentials, CertStateSource.poolIdsFor(packedTransactions));
      // NDC-L1: the committee view above is refreshed from the live source after RATIFY may have
      // run; refresh the governance state from its live source too, so the proposal set and the
      // committee view come from the same post-RATIFY state. A null source (or answer) keeps the
      // captured state, as before.
      java.util.function.Supplier<GovState> governanceSource =
          parentState == null ? null : parentState.governanceSource();
      if (governanceSource != null) {
        GovState refreshed = governanceSource.get();
        if (refreshed != null) {
          currentGovState = refreshed;
        }
      }
      parentStateValidator.setCertState(currentCertState);
      // The registration rules, as at admission.
      dreps = currentCertState == null ? null : new CertState.DRepRegistrations(currentCertState);
      parentStateValidator.pinDRepRegistrations(dreps);
      parentStateValidator.enforceRegistrationRules();
      parentStateValidator.setGovState(currentGovState);
      // Q10: the successor test of a HardForkInitiation, against the base of that same state.
      parentStateValidator.setHardForkBase(parentState.hardForkBase());
      // NDC-3/NDC-4: the prev-action roots and the constitution's guardrails of that same state.
      parentStateValidator.setEnactedGovView(parentState.enactedGovView());
      if (parentState.certStateRequired()) {
        parentStateValidator.requireCertState();
      }
      if (parentState.govStateRequired()) {
        parentStateValidator.requireGovState();
      }
    }
    txLoop:
    for (Tx tx : packed) {
      String missingAncestor = missingMempoolProducer(tx, mempoolIds, keptIds);
      if (missingAncestor != null) {
        log.accept(
            System.Logger.Level.WARNING,
            "⚒️  dropping packed tx "
                + Mempool.shortId(HEX.formatHex(tx.transaction().txId()))
                + " before signing: depends on an output of "
                + Mempool.shortId(missingAncestor)
                + ", which the packed body does not carry (BadInputsUTxO)");
        continue;
      }
      if (parentStateValidator != null) {
        // E26: every spend, reference and collateral input must exist in the UTxO the
        // transaction is applied to. The mempool's own check ran against the tip it had
        // reconciled; this body is judged against the parent's base as the forge sees it now, so
        // an input an adopted block spent since is gone here. forgeUtxo carries the outputs and
        // spends of the kept predecessors (applyDeltaTo below), which resolves in-block chaining
        // in packing order.
        Transaction.Input lostInput = missingInput(tx, forgeUtxo);
        if (lostInput != null) {
          log.accept(
              System.Logger.Level.WARNING,
              "⚒️  dropping packed tx "
                  + Mempool.shortId(HEX.formatHex(tx.transaction().txId()))
                  + " before signing: its input "
                  + Mempool.shortId(HEX.formatHex(lostInput.txIdReadOnly()))
                  + "#"
                  + lostInput.index()
                  + " is not in the UTxO it is applied to (BadInputsUTxO, E26)");
          continue;
        }
      }
      List<TxLevelProjection.TxLevel> levels = tx.levels();
      RewardAccountView.Overlay txAccounts =
          overlay == null ? null : new RewardAccountView.Overlay(overlay);
      if (txAccounts != null) {
        txAccounts.setWithdrawalPrototype(activeGeneration);
      }
      CertState.DRepRegistrations txDReps =
          levels.size() > 1 ? Mempool.scratchDRepRegistrations(dreps, levels) : dreps;
      CertState txCertState = currentCertState;
      GovState txGovState = currentGovState;
      boolean anyPoolRegistration = false;
      try {
        for (int i = 0; i < levels.size(); i++) {
          TxLevelProjection.TxLevel level = levels.get(i);
          Transaction levelTx = level.conway();
          boolean subLevel = i < levels.size() - 1;
          if (!levelTx.withdrawalEntries().isEmpty()) {
            if (txAccounts == null) {
              log.accept(
                  System.Logger.Level.WARNING,
                  "⚒️  dropping packed tx "
                      + Mempool.shortId(HEX.formatHex(tx.transaction().txId()))
                      + " before signing: no reward-account state to check its withdrawal against"
                      + " (#204, fail-closed)");
              continue txLoop;
            }
            try {
              if (subLevel) {
                Mempool.requireSubLevelWithdrawals(levelTx, overlay, txAccounts);
              } else {
                LedgerValidator.requireWithdrawals(levelTx, txAccounts, tx.withdrawalRule());
              }
            } catch (ValidationException doesNotDrain) {
              log.accept(
                  System.Logger.Level.WARNING,
                  "⚒️  dropping packed tx "
                      + Mempool.shortId(HEX.formatHex(tx.transaction().txId()))
                      + " before signing: "
                      + doesNotDrain.getMessage()
                      + " (#204 — the packed subset is not the held set)");
              continue txLoop;
            }
          }
          if (LedgerValidator.readsStakeRegistrations(levelTx)) {
            // The registration rules of the stake certificates, against the accounts as the kept
            // predecessors and earlier levels leave them: a second deregistration of one account,
            // or one whose account the tip lost since the last revalidation, is
            // StakeKeyNotRegisteredDELEG in the block.
            if (txAccounts == null) {
              if (parentState != null && parentState.certStateRequired()) {
                log.accept(
                    System.Logger.Level.WARNING,
                    "⚒️  dropping packed tx "
                        + Mempool.shortId(HEX.formatHex(tx.transaction().txId()))
                        + " before signing: no reward-account state to check its stake"
                        + " certificates against (fail-closed)");
                continue txLoop;
              }
            } else {
              try {
                LedgerValidator.requireStakeRegistrations(levelTx, txAccounts);
              } catch (ValidationException notRegistered) {
                if (parentState != null && parentState.registrationRefusals() != null) {
                  parentState.registrationRefusals().note(notRegistered);
                }
                log.accept(
                    System.Logger.Level.WARNING,
                    "⚒️  dropping packed tx "
                        + Mempool.shortId(HEX.formatHex(tx.transaction().txId()))
                        + " before signing: "
                        + notRegistered.getMessage()
                        + " (the packed subset is not the held set)");
                continue txLoop;
              }
            }
          }
          if (txAccounts != null) {
            txAccounts.applyValidated(levelTx);
          }
          if (!levelTx.directDeposits().isEmpty() && txAccounts != null) {
            try {
              Mempool.requireDirectDepositAccounts(levelTx, txAccounts);
            } catch (ValidationException missingAccount) {
              log.accept(
                  System.Logger.Level.WARNING,
                  "⚒️  dropping packed tx "
                      + Mempool.shortId(HEX.formatHex(tx.transaction().txId()))
                      + " before signing: "
                      + missingAccount.getMessage()
                      + " (the packed subset is not the held set)");
              continue txLoop;
            }
          }
          if (parentStateValidator != null) {
            try {
              parentStateValidator.requireCreatedOutputAddresses(levelTx);
            } catch (ValidationException malformed) {
              log.accept(
                  System.Logger.Level.WARNING,
                  "⚒️  dropping packed tx "
                      + Mempool.shortId(HEX.formatHex(tx.transaction().txId()))
                      + " before signing: "
                      + malformed.getMessage()
                      + " (L-NET)");
              continue txLoop;
            }
          }
          boolean needsParentState =
              levelTx.certificates().poolRegistration()
                  || !levelTx.governanceProposals().isEmpty()
                  || !levelTx.governance().votes().isEmpty()
                  || LedgerValidator.readsDRepRegistrations(levelTx)
                  || LedgerValidator.readsPoolRegistrations(levelTx)
                  || LedgerValidator.readsCommitteeState(levelTx);
          if (needsParentState && parentStateValidator == null) {
            log.accept(
                System.Logger.Level.WARNING,
                "⚒️  dropping packed tx "
                    + Mempool.shortId(HEX.formatHex(tx.transaction().txId()))
                    + " before signing: no UTxO/protocol parent state to re-check its certificate"
                    + " or governance rules (fail-closed)");
            continue txLoop;
          }
          if (parentStateValidator != null) {
            if (currentCertState != null && readsBoundarySensitiveGovernanceState(levelTx)) {
              ConstitutionalCommitteeState committee = currentCertState.committee();
              // NDC-B1: an unwired committee seam claims nothing and withholds nothing.
              if (committee.posture() != ConstitutionalCommitteeState.Posture.UNWIRED) {
                if (committee.withheldFromForge()) {
                  // NDC-B18 fix4, widened to the whole boundary-sensitive governance set
                  // (NDC-B21): the committee view is not the parent point's. Either the RATIFY
                  // monitor has not yet entered the parent's epoch (the ledger crossed the boundary
                  // first: the members, the hot keys and the proposal set are the previous
                  // epoch's, while a stock node judges this block against the state after the
                  // boundary), or no consistent parent pair was found, or a skipped boundary left
                  // the view stale. Nothing is claimed; the transaction stays in the mempool and
                  // the next revalidation or forge judges it against a consistent state.
                  log.accept(
                      System.Logger.Level.WARNING,
                      "⚒️  dropping packed tx "
                          + Mempool.shortId(HEX.formatHex(tx.transaction().txId()))
                          + " before signing: it reads governance state an epoch boundary changes,"
                          + " and the committee view at the parent point is "
                          + committee.posture()
                          + " (NDC-B18/B21)");
                  noteBoundaryWithheld(parentState);
                  continue txLoop;
                }
                if (boundaryAhead == null) {
                  // After the certificate snapshot above (NDC-B21/R7): the clock re-reads follow
                  // it.
                  boundaryAhead = governanceBoundaryAhead(parentState);
                }
                if (boundaryAhead) {
                  // NDC-B12/B20/B21: the state is the parent's. A block in the next epoch is judged
                  // by the ledger ticked across the boundary, where an enacted UpdateCommittee has
                  // replaced the members and pruned the hot keys (cardano-ledger a8202cd7f3,
                  // Conway/Rules/Epoch.hs:347, 423-427), the proposal set lost its enacted and
                  // expired actions and the roots moved (Epoch.hs:319-329; Gov.hs:592, 604-608).
                  // This
                  // validator holds no boundary view, so the transaction is left in the mempool:
                  // the
                  // revalidation after the crossing block judges it against the new state.
                  log.accept(
                      System.Logger.Level.WARNING,
                      "⚒️  dropping packed tx "
                          + Mempool.shortId(HEX.formatHex(tx.transaction().txId()))
                          + " before signing: it reads governance state an epoch boundary changes,"
                          + " and the block is in epoch "
                          + parentState.forgeEpoch()
                          + ", whose RATIFY boundary work the node has not applied yet (entered "
                          + parentState.ratifyEnteredEpoch()
                          + ", ledger "
                          + parentState.ledgerEpoch()
                          + ") (NDC-B20/B21)");
                  noteBoundaryWithheld(parentState);
                  continue txLoop;
                }
              }
            }
            if (levelTx.currentTreasuryValuePresent()) {
              if (treasuryAhead == null) {
                treasuryAhead = forgeEpochTreasuryNotYetHeld(parentState);
              }
              if (treasuryAhead) {
                log.accept(
                    System.Logger.Level.WARNING,
                    "⚒️  dropping packed tx "
                        + Mempool.shortId(HEX.formatHex(tx.transaction().txId()))
                        + " before signing: it declares current_treasury_value, and the block is"
                        + " in epoch "
                        + parentState.forgeEpoch()
                        + ", whose treasury the ledger state does not hold yet (X45)");
                continue txLoop;
              }
            }
            try {
              parentStateValidator.recheckTreasuryValue(levelTx);
              parentStateValidator.recheckWithdrawalsDelegated(levelTx);
              if (parentState.forgeEpoch() >= 0) {
                // epochOfSlot above is the constant (ignored -> forgeEpoch); pass forgeEpoch (>= 0)
                // so requirePoolRetirementEpoch's non-negative guard resolves to forgeEpoch.
                parentStateValidator.requirePoolRetirementEpoch(levelTx, parentState.forgeEpoch());
              }
            } catch (ValidationException stale) {
              log.accept(
                  System.Logger.Level.WARNING,
                  "⚒️  dropping packed tx "
                      + Mempool.shortId(HEX.formatHex(tx.transaction().txId()))
                      + " before signing: "
                      + stale.getMessage()
                      + " (treasury, DRep delegation, or pool retirement epoch)");
              continue txLoop;
            }
            if (levels.size() > 1) {
              anyPoolRegistration |= levelTx.certificates().poolRegistration();
              parentStateValidator.pinAccounts(txAccounts);
              parentStateValidator.pinDRepRegistrations(txDReps);
              parentStateValidator.setCertState(txCertState);
              parentStateValidator.setGovState(txGovState);
            }
            try {
              if (levels.size() == 1) {
                parentStateValidator.requireParentStateRules(levelTx);
              } else {
                parentStateValidator.requireLevelStateRules(levelTx);
              }
            } catch (ValidationException parentStateChanged) {
              if (parentState.registrationRefusals() != null) {
                parentState.registrationRefusals().note(parentStateChanged);
              }
              log.accept(
                  System.Logger.Level.WARNING,
                  "⚒️  dropping packed tx "
                      + Mempool.shortId(HEX.formatHex(tx.transaction().txId()))
                      + " before signing: "
                      + parentStateChanged.getMessage()
                      + " (the packed subset is not the held set)");
              continue txLoop;
            }
            if (levels.size() > 1) {
              if (txDReps != null) {
                txDReps.applyValidated(levelTx);
              }
              if (txCertState != null
                  && parentState.pparams() != null
                  && !levelTx.certificates().isEmpty()) {
                txCertState =
                    txCertState.applyCertificates(
                        levelTx.certificates(),
                        parentState.pparams().keyDeposit(),
                        parentState.pparams().poolDeposit(),
                        0L);
              }
              if (txGovState != null && !levelTx.governance().isEmpty()) {
                txGovState = txGovState.applyTx(levelTx.txId(), levelTx.governance());
              }
            }
          }
        }
        if (levels.size() > 1 && overlay != null) {
          try {
            Mempool.requireHierarchyWithdrawalBounds(levels, overlay, tx.withdrawalRule());
          } catch (ValidationException exceeded) {
            log.accept(
                System.Logger.Level.WARNING,
                "⚒️  dropping packed tx "
                    + Mempool.shortId(HEX.formatHex(tx.transaction().txId()))
                    + " before signing: "
                    + exceeded.getMessage()
                    + " (#204 — the packed subset is not the held set)");
            continue txLoop;
          }
        }
        if (levels.size() > 1 && anyPoolRegistration && parentStateValidator != null) {
          try {
            Mempool.requireHierarchyValueConservation(
                levels,
                forgeUtxo,
                parentState.pparams(),
                currentCertState,
                parentState.certStateRequired());
          } catch (ValidationException notConserved) {
            log.accept(
                System.Logger.Level.WARNING,
                "⚒️  dropping packed tx "
                    + Mempool.shortId(HEX.formatHex(tx.transaction().txId()))
                    + " before signing: "
                    + notConserved.getMessage()
                    + " (the packed subset is not the held set)");
            continue txLoop;
          }
        }
      } finally {
        if (levels.size() > 1 && parentStateValidator != null) {
          parentStateValidator.pinAccounts(null);
          parentStateValidator.pinDRepRegistrations(dreps);
          parentStateValidator.setCertState(currentCertState);
          parentStateValidator.setGovState(currentGovState);
        }
      }
      // B1: an invalid transaction executes nothing on chain, so none of its account,
      // certificate or governance effects may reach the views the later packed transactions are
      // judged against — replaying them would admit a descendant the stock nodes refuse (a fork),
      // or drop one they accept. Only the collateral delta folds.
      boolean invalidTx = !tx.valid();
      for (TxLevelProjection.TxLevel level : levels) {
        Transaction levelTx = level.conway();
        if (!invalidTx) {
          if (overlay != null) {
            overlay.applyValidated(levelTx);
          }
          if (dreps != null) {
            dreps.applyValidated(levelTx);
          }
        }
        if (parentStateValidator != null) {
          if (invalidTx) {
            Mempool.applyInvalidDeltaTo(forgeUtxo, levelTx);
          } else {
            Mempool.applyDeltaTo(forgeUtxo, levelTx);
            parentStateValidator.replayCertificateEffects(levelTx);
            parentStateValidator.replayGovernanceEffects(levelTx);
            if (currentCertState != null
                && parentState.pparams() != null
                && !levelTx.certificates().isEmpty()) {
              currentCertState =
                  currentCertState.applyCertificates(
                      levelTx.certificates(),
                      parentState.pparams().keyDeposit(),
                      parentState.pparams().poolDeposit(),
                      0L);
            }
            if (currentGovState != null && !levelTx.governance().isEmpty()) {
              currentGovState = currentGovState.applyTx(levelTx.txId(), levelTx.governance());
            }
          }
        }
        keptIds.add(HEX.formatHex(level.txId()));
      }
      keptIds.add(HEX.formatHex(tx.transaction().txId()));
      kept.add(tx);
    }
    return kept;
  }

  /**
   * X45: the treasury a declared {@code current_treasury_value} in the packed body is compared
   * with. LEDGER compares it with the {@code casTreasury} of the state ticked to the block's slot
   * (cardano-ledger {@code a8202cd7f3}, {@code Conway/Rules/Ledger.hs:377-380, 458-470}; the
   * account state comes from the ticked state through {@code mkBbodyEnv}, {@code
   * Shelley/API/Validation.hs:213-223}), so the view is asked for the forging slot's epoch whatever
   * epoch the validator asks for. Unchanged when that epoch is not known.
   */
  private static LedgerValidator.TreasuryView treasuryOfForgeEpoch(
      Mempool.ForgeValidationState parentState) {
    LedgerValidator.TreasuryView treasury = parentState.treasury();
    long forgeEpoch = parentState.forgeEpoch();
    return treasury == null || forgeEpoch < 0
        ? treasury
        : asked -> treasury.treasuryInEpoch(forgeEpoch);
  }

  /**
   * NDC-B21: a transaction whose GOV/GOVCERT verdict can change at an epoch boundary: a vote of any
   * voter kind (Gov.hs:604-608 {@code GovActionsDoNotExist}, {@code VotersDoNotExist}), a proposal
   * (roots, parents, guardrails: Gov.hs:592, Epoch.hs:322-329), or a committee certificate or
   * committee voter (NDC-B12, {@link LedgerValidator#readsCommitteeState}).
   */
  private static boolean readsBoundarySensitiveGovernanceState(Transaction tx) {
    return !tx.governance().votes().isEmpty()
        || !tx.governanceProposals().isEmpty()
        || LedgerValidator.readsCommitteeState(tx);
  }

  /**
   * NDC-B20/B21/R3/R7: true when the RATIFY boundary work for the forging slot's epoch is not known
   * to be done. Read from the state the forge captured (the entered epoch BEFORE its governance
   * state, the ledger epoch after it) and again from the {@code boundaryClock} after the
   * certificate snapshot, so a rollback across a boundary during the forge withholds. False when
   * the forge epoch is not known (no epoch map; NDC-B20 wires one on every producer boot arm) or
   * when the entered-epoch source is not wired.
   */
  private static boolean governanceBoundaryAhead(Mempool.ForgeValidationState s) {
    long forgeEpoch = s.forgeEpoch();
    if (forgeEpoch < 0) {
      return false;
    }
    if (s.ratifyEnteredEpoch() != -1L && s.ratifyEnteredEpoch() < forgeEpoch) {
      return true; // the window between the ledger crossing and RATIFY's prune (B21, R3)
    }
    if (forgeEpochAhead(s)) {
      return true; // NDC-B18 fix4 (m1): the ledger itself is behind the forging slot's epoch
    }
    Mempool.BoundaryClock clock = s.boundaryClock();
    if (clock != null) {
      if (clock.ledgerEpoch() != null && clock.ledgerEpoch().getAsLong() < forgeEpoch) {
        return true; // R7: rolled back under the forge
      }
      if (clock.ratifyEnteredEpoch() != null
          && s.ratifyEnteredEpoch() != -1L
          && clock.ratifyEnteredEpoch().getAsLong() < forgeEpoch) {
        return true; // R7: RATIFY rolled back under the forge
      }
    }
    return false;
  }

  private static void noteBoundaryWithheld(Mempool.ForgeValidationState s) {
    if (s.registrationRefusals() != null) {
      s.registrationRefusals().noteBoundaryWithheld();
    }
  }

  /**
   * NDC-B18 fix4 (m1): true when the ledger state behind the parent state has not crossed into the
   * forging slot's epoch, which is when the committee it holds is the previous epoch's. It is the
   * relation itself when the mempool has a ledger-epoch source (so it holds with or without
   * treasury pots), and the X45 treasury proxy otherwise. False when the forge epoch is not known.
   */
  private static boolean forgeEpochAhead(Mempool.ForgeValidationState parentState) {
    if (parentState.forgeEpoch() < 0) {
      return false;
    }
    if (parentState.ledgerEpoch() >= 0) {
      return parentState.ledgerEpoch() < parentState.forgeEpoch();
    }
    return forgeEpochTreasuryNotYetHeld(parentState);
  }

  /**
   * X45: true when the treasury view holds a treasury, but not the forging slot's epoch's: the
   * ledger state has not crossed the boundary into the block's epoch (it does so only when it
   * applies that epoch's first block), and every boundary moves the treasury. The held set's
   * declarations were judged against the old epoch's treasury, so they are left out of the body;
   * they stay in the mempool, and the revalidation after the crossing block judges them against the
   * new treasury. False when the epoch is not known or the view holds no treasury at all (the rule
   * is inert there, as at admission).
   */
  private static boolean forgeEpochTreasuryNotYetHeld(Mempool.ForgeValidationState parentState) {
    LedgerValidator.TreasuryView treasury = parentState.treasury();
    long forgeEpoch = parentState.forgeEpoch();
    return treasury != null
        && forgeEpoch >= 0
        && treasury.treasuryInEpoch(forgeEpoch).isEmpty()
        && treasury.treasuryInEpoch(-1L).isPresent();
  }

  /**
   * NDC-B22: the ledger state behind {@code s} has not crossed into the forging slot's epoch, so
   * every verdict that reads account balances, the pool set, deposits or governance state is the
   * previous epoch's. Upstream ticks the ledger to the slot before it takes the mempool snapshot
   * (ouroboros-consensus {@code 0ce94ef21}, {@code NodeKernel.hs:672-701}: {@code applyChainTick},
   * then {@code getSnapshotFor}); bean's held set and every forge re-check read the parent's state.
   *
   * <p>Never fails open (owner decision 2026-10-19). True when
   *
   * <ul>
   *   <li>both epochs are known and {@code ledgerEpoch < forgeEpoch}; or
   *   <li>the forge epoch is known and the ledger-epoch source is wired but reports no epoch
   *       ({@link Mempool.ForgeValidationState#EPOCH_UNKNOWN}: the tracker was never seeded); or
   *   <li>the slot-to-epoch map is wired but has no epoch for the slot ({@code EPOCH_UNKNOWN}).
   * </ul>
   *
   * False only when a source is not wired at all ({@code -1}: no map, no ledger-epoch source),
   * which a production producer cannot be ({@code StatefulValidationWiring} wires both and the boot
   * refuses to start without the map); unit fixtures and the IT producers without them keep
   * packing.
   */
  static boolean ledgerBoundaryAhead(Mempool.ForgeValidationState s) {
    if (s == null) {
      return false;
    }
    long forge = s.forgeEpoch();
    long ledger = s.ledgerEpoch();
    if (forge == Mempool.ForgeValidationState.EPOCH_UNKNOWN) {
      return true;
    }
    if (forge >= 0 && ledger == Mempool.ForgeValidationState.EPOCH_UNKNOWN) {
      return true;
    }
    return forge >= 0 && ledger >= 0 && ledger < forge;
  }

  /** NDC-B22: an epoch for a log line; {@code EPOCH_UNKNOWN} and {@code -1} read as such. */
  static String describeEpoch(long epoch) {
    return epoch >= 0 ? Long.toString(epoch) : epoch == -1L ? "not wired" : "UNKNOWN";
  }

  /**
   * NDC-B22: whether {@link #ledgerBoundaryAhead} holds because an epoch is unknown on a wired
   * source, rather than because the ledger is behind. Drives the WARNING and the separate counter.
   */
  static boolean epochUnknownOnWiredSource(Mempool.ForgeValidationState s) {
    return s != null
        && (s.forgeEpoch() == Mempool.ForgeValidationState.EPOCH_UNKNOWN
            || (s.forgeEpoch() >= 0
                && s.ledgerEpoch() == Mempool.ForgeValidationState.EPOCH_UNKNOWN));
  }

  /**
   * E26: the first spend, reference or top-level collateral input of {@code tx} that {@code utxo}
   * cannot resolve, or null. Index only ({@code containsKey}), one probe per distinct input.
   *
   * <p>Cardano-ledger {@code a8202cd7f3}: {@code (spendInputs ∪ collInputs ∪ refInputs) ⊆ dom utxo}
   * ({@code Babbage/Rules/Utxo.hs:388-390}, inherited by Conway). For a Dijkstra hierarchy both the
   * parent ({@code Dijkstra/Rules/Utxo.hs:388-389}, {@code allInputs ⊆ dom utxo0}) and each
   * sub-transaction ({@code SubUtxo.hs:247}, inputs ∪ refInputs ⊆ {@code dom originalUtxo}) resolve
   * against the UTxO <b>before the whole hierarchy</b>, so a level's input is never satisfied by an
   * earlier level's output: no skip for intra-hierarchy producers. Overlap between spend and
   * reference inputs is allowed from protocol 11 ({@code disjointRefInputs}, {@code
   * Babbage/Rules/Utxo.hs:222-226}, covers 9 and 10 only), so one input in both lists is one probe.
   * The shape mirrors {@code Mempool.adoptionInputs}.
   */
  private static Transaction.Input missingInput(Tx tx, Map<Transaction.Input, UtxoEntry> utxo) {
    Set<Transaction.Input> seen = new java.util.HashSet<>();
    for (TxLevelProjection.TxLevel level : tx.levels()) {
      Transaction levelTx = level.conway();
      Transaction.Input missing = firstMissing(levelTx.inputs(), seen, utxo);
      if (missing == null) {
        missing = firstMissing(levelTx.referenceInputs(), seen, utxo);
      }
      if (missing != null) {
        return missing;
      }
    }
    Transaction.Collateral collateral = tx.transaction().collateral();
    return collateral == null ? null : firstMissing(collateral.inputs(), seen, utxo);
  }

  private static Transaction.Input firstMissing(
      List<Transaction.Input> inputs,
      Set<Transaction.Input> seen,
      Map<Transaction.Input, UtxoEntry> utxo) {
    for (Transaction.Input in : inputs) {
      if (seen.add(in) && !utxo.containsKey(in)) {
        return in;
      }
    }
    return null;
  }

  /**
   * A mempool transaction id this tx spends, references, or pledges as collateral, when that
   * producer is not in the packed body. Collateral belongs to upstream's {@code allInputs}
   * (cardano-ledger {@code a8202cd7f3}, {@code Babbage/Rules/Utxo.hs:388-390}: {@code spendInputs ∪
   * collInputs ∪ refInputs ⊆ dom utxo}).
   */
  private static String missingMempoolProducer(Tx tx, Set<String> mempoolIds, Set<String> keptIds) {
    for (Transaction.Input in : Mempool.externalReadInputs(tx)) {
      String producer = HEX.formatHex(in.txId());
      if (mempoolIds.contains(producer) && !keptIds.contains(producer)) {
        return producer;
      }
    }
    // No intra-hierarchy skip: a level's inputs are judged against the UTxO before the whole
    // hierarchy too (E30).
    // CN98: only the TOP level's collateral is judged. Dijkstra SubUtxo never validates or consumes
    // a sub-level's collateral (InsufficientCollateral / NoCollateralInputs /
    // TooManyCollateralInputs / IncorrectTotalCollateralField are Impossible, SubUtxo.hs:320-328),
    // so a sub-level collateral naming an un-packed mempool producer is not a reason to drop an
    // otherwise chain-valid hierarchy.
    Transaction.Collateral collateral = tx.transaction().collateral();
    if (collateral != null) {
      for (Transaction.Input in : collateral.inputs()) {
        String producer = HEX.formatHex(in.txId());
        if (mempoolIds.contains(producer) && !keptIds.contains(producer)) {
          return producer;
        }
      }
    }
    return null;
  }
}
