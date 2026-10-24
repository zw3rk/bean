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

import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.StrictWireValidation;
import java.util.List;
import java.util.function.Predicate;

/**
 * The node's honest self-report of validation rules it <b>decodes but does not yet enforce</b>
 * (HE-B5, {@code lode/plan/honest-enforcing-node.md}). Printed at startup beside the enforcement
 * posture so an operator is never misled into thinking a monitored/decoded field is enforced.
 *
 * <p>Each entry is the audit output of "decode-but-don't-validate" sites — chiefly a validity-
 * relevant field consumed at parse time but not checked, or a state-dependent rule deferred until
 * its backing state is maintained — paired with the plan step that owns it. The list shrinks to
 * empty as those steps land; an empty list is the end-state ("nothing deferred").
 *
 * <h2>Why it is derived and not hand-listed (F-DEFERRED)</h2>
 *
 * This used to be one {@code List.of(...)} constant annotated "verified against the code, 2026-06".
 * By 2026-09 it was wrong in both directions: it still listed governance vote semantics and
 * pool-registration conservation, which the boot now <em>requires</em> ({@code
 * StatefulValidationWiring.wireLedgerStateIntoMempool}, {@code blockValidator.requireGovState()}),
 * and it omitted rules that really are open. A banner whose whole job is honesty had become the
 * least trustworthy line of the startup log, and nothing could notice.
 *
 * <p>So every rule that has a runtime switch now carries a {@link Predicate} over the live {@link
 * Posture}, read off the node's own objects — arm the rule and the entry disappears by itself. The
 * few with no switch are constants in the catalogue and are <b>test-pinned</b> instead: {@code
 * Regression_f_deferred_the_banner_is_derived_not_hand_listed} exercises the rule and fails the day
 * it starts being enforced, which forces this file to be updated with it.
 */
public final class DeferredRules {

  private static final System.Logger LOG = System.getLogger(DeferredRules.class.getName());

  private DeferredRules() {}

  /**
   * One deferred rule: a stable id, why it is deferred, and the plan step that owns the work
   * closing it.
   */
  public record Deferred(String rule, String reason, String closedBy) {}

  /**
   * The live enforcement facts the deferred set is derived from — read from the wired objects, so
   * this record is a view of the node's state and never a second copy of the truth.
   */
  public record Posture(
      boolean govStateRequired,
      boolean certStateRequired,
      boolean ratifyEnact,
      boolean strictWireEnforce) {

    /**
     * Nothing wired: the conservative superset. Used where no node objects are in scope, so an
     * unwired caller over-reports rather than claiming enforcement it cannot see.
     */
    public static final Posture UNWIRED = new Posture(false, false, false, false);

    /** Read the posture off the live validator and the process-wide strict-wire gate. */
    public static Posture observe(BlockValidator blockValidator) {
      return new Posture(
          blockValidator != null && blockValidator.govStateRequired(),
          blockValidator != null && blockValidator.validationCertStateRequired(),
          blockValidator != null && blockValidator.ratifyEnact(),
          StrictWireValidation.enforcementConfigured());
    }
  }

  /** A candidate rule plus the live predicate that says whether it is STILL deferred. */
  private record Candidate(
      String rule, String reason, String closedBy, Predicate<Posture> deferredUnder) {}

  /**
   * Every rule that has ever been deferred, with the condition under which it still is. Adding a
   * rule here is safe; the predicate decides whether an operator ever sees it.
   *
   * <p>Not listed, because they are CLOSED unconditionally: phase-2 {@code is_valid} on the block
   * path (the HE-C6 flip, 2026-06-27 — default-on under the enforce posture, HE-C5 discharged), the
   * receive-side {@code block_body_size} CEILING, which now binds the declared field on both follow
   * paths and the actual body as well (AR4-02 + F-TARGETSIZE), and — as of WS65, 2026-10-01, owner
   * decision — {@code script_data_hash} (L-SDH: {@code -Dcardano.bean.scriptIntegrity.blockEnforce}
   * is now a kill-switch, default-on) and the four ISVALID-GAPS rules {@code treasuryValue}/{@code
   * wdrlDelegated}/{@code invalidTxRules}/{@code refScriptBlockCap} (none of which were ever listed
   * here separately: each binds at mempool admission unconditionally already, and only the
   * block-path kill-switch flipped).
   */
  private static final List<Candidate> CATALOGUE =
      List.of(
          new Candidate(
              "governance vote semantics",
              "DisallowedVoters / GovActionsDoNotExist defer until the live gov/cert state is"
                  + " authoritative and armed. InvalidPrevGovActionId, VotingOnExpiredGovAction,"
                  + " VotersDoNotExist (stake pools), TreasuryWithdrawalReturnAccountsDoNotExist"
                  + " and InvalidGuardrailsScriptHash bind at mempool admission once the state is"
                  + " armed; on the follow path they are only counted (MonitoredRule govPrevAction,"
                  + " govVoteExpiry, govVotersExist, govTreasuryAccounts, govGuardrails) until a"
                  + " monitored soak shows no divergence",
              "HE-B2 + HE-B3 (CertState + gov-state checks)",
              posture -> !posture.govStateRequired()),
          new Candidate(
              "pool-registration conservation",
              "the deposit IS accounted when a live CertState is wired (HE-B4 landed); until the"
                  + " CertState seed (B2.6) is armed the carve-out is the default, so pool-reg txs"
                  + " skip ADA conservation",
              "HE-B2.6 (snapshot CertState seed) enables the HE-B4 accounting live",
              posture -> !posture.certStateRequired()),
          new Candidate(
              "ProposalDepositIncorrect (follow path)",
              "monitor-only on the follow path until the recurring per-epoch governance pparam"
                  + " enactment is APPLYING (a stale govActionDeposit would false-reject); the"
                  + " mempool still enforces it",
              "HE-B1 (recurring gov pparam enactment, -Dcardano.bean.ratify.enact)",
              posture -> !posture.ratifyEnact()),
          new Candidate(
              "auxiliary_data_hash (block path)",
              "the binding is enforced at mempool admission, but on the FOLLOW path it lives only"
                  + " in StrictWireValidation.inspectBlock, which is owner-gated and default off."
                  + " A followed block whose tx declares a hash its auxiliary data does not produce"
                  + " is applied, and the network rejects that block",
              "HE-B5 residue — the H-06 strict-wire enforce flip"
                  + " (-Dcardano.bean.strict-wire.enforce)",
              posture -> !posture.strictWireEnforce()),
          new Candidate(
              "segregated body vector arity (block path)",
              "the cross-segment invariants (StrictBlockVectorCheck) sit behind the same"
                  + " owner-gated strict-wire boundary, so by default a short witness vector is"
                  + " padded rather than refused",
              "HE-B5 residue — the H-06 strict-wire enforce flip"
                  + " (-Dcardano.bean.strict-wire.enforce)",
              posture -> !posture.strictWireEnforce()),
          new Candidate(
              "block_body_size declared-equals-actual",
              "the CEILING half is closed (the declared field and the actual body are both bounded"
                  + " by maxBlockBodySize on both follow paths); the EQUALITY half —"
                  + " WrongBlockBodySizeBBODY, declared == the size of the body the header's hash"
                  + " commits — is judged on every fetched block but only counted and logged"
                  + " (MonitoredRule.BLOCK_BODY_SIZE); it rejects only with"
                  + " -Dcardano.bean.blockBodySize.blockEnforce=true, pending a follow soak",
              "HE-B5 residue — 2026-09-21 review D-BSIZE: ceiling closed, equality count-only",
              posture -> true),
          new Candidate(
              "validCommitteeTerm",
              "RatifyLoop takes it as satisfied (it is only an UpdateCommittee concern and affects"
                  + " no served pparam), so an UpdateCommittee action with an out-of-range term is"
                  + " ratified by bean's fold",
              "HE-B5 residue — 2026-09-21 review (RatifyLoop takes it as satisfied)",
              posture -> true),
          new Candidate(
              "script well-formedness (block path)",
              "MalformedScriptWitnesses / MalformedReferenceScripts are enforced at mempool"
                  + " admission; on the follow path they are judged on every block but only counted"
                  + " (MonitoredRule.SCRIPT_WELL_FORMED) until a monitored soak shows zero"
                  + " divergences; -Dcardano.bean.scriptWellFormed.blockEnforce=true rejects",
              "HE-B5 residue — NDC-2 (count-first MonitoredRule, flip after the soak)",
              posture -> !MonitoredRule.SCRIPT_WELL_FORMED.enforcementConfigured()),
          new Candidate(
              "DELEG delegatee/delegator membership, POOL minPoolCost and retire membership"
                  + " (block path)",
              "enforced at mempool admission; judged on every followed block but only counted"
                  + " (MonitoredRule.DELEG_DELEGATOR_REGISTERED / DELEG_DELEGATEE_POOL /"
                  + " DELEG_DELEGATEE_DREP / POOL_MIN_COST / POOL_RETIRE_REGISTERED); each rejects"
                  + " only with its -Dcardano.bean.<rule>.blockEnforce=true, pending a follow soak"
                  + " on mainnet, preprod and preview that shows zero disagreements",
              "HE-B5 residue — NDC-4 flip: the five rules move into MonitoredRule.DEFAULT_ENFORCED"
                  + " after the soak",
              posture -> true),
          new Candidate(
              "committee state rules (block path)",
              "CommitteeIsUnknown / CommitteeHasPreviouslyResigned / committee VotersDoNotExist /"
                  + " UnelectedCommitteeVoters are enforced at admission and forge; on followed"
                  + " blocks they are counted only (MonitoredRule.COMMITTEE_CERTS,"
                  + " MonitoredRule.COMMITTEE_VOTERS) pending a monitored soak",
              "HE-B3 residue — NDC-4 committee",
              posture ->
                  !(MonitoredRule.COMMITTEE_CERTS.isEnforced()
                      && MonitoredRule.COMMITTEE_VOTERS.isEnforced())),
          new Candidate(
              "Plutus text memory per semantics variant (block path)",
              "appendString/equalsString/encodeUtf8 size a Text argument by characters under the"
                  + " pre-vanRossem variants A-C (protocol major below 11) and by UTF-8 bytes quot"
                  + " 4 from variant D on. The block path still charges the bytes measure there and"
                  + " only counts the transactions the character measure would have failed"
                  + " (MonitoredRule.PLUTUS_TEXT_MEMORY); it charges the character measure only"
                  + " with -Dcardano.bean.plutusTextMemory.blockEnforce=true. No effect at protocol"
                  + " major 11 and above; mempool admission already enforces it",
              "HE-C5 residue — NDC-1: the from-genesis --phase2 replays and the monitored soak,"
                  + " then the flip",
              posture -> true));

  /** The rules still deferred under {@code posture}, in catalogue order. */
  public static List<Deferred> deferred(Posture posture) {
    return CATALOGUE.stream()
        .filter(c -> c.deferredUnder().test(posture))
        .map(c -> new Deferred(c.rule(), c.reason(), c.closedBy()))
        .toList();
  }

  /**
   * The deferred set with <b>nothing wired</b> — the conservative superset, for callers with no
   * node objects in scope. The running node reports {@link #deferred(Posture)} over its OWN
   * posture, which is a subset of this.
   */
  public static final List<Deferred> CURRENT = deferred(Posture.UNWIRED);

  /** Render the deferred-rules banner for the unwired superset. */
  public static String banner() {
    return banner(Posture.UNWIRED);
  }

  /** Render the deferred-rules banner (empty list ⇒ a one-line "nothing deferred"). */
  public static String banner(Posture posture) {
    List<Deferred> deferred = deferred(posture);
    if (deferred.isEmpty()) {
      return "✓ deferred-validation: none — every decoded rule is enforced";
    }
    StringBuilder b = new StringBuilder();
    b.append("⚠ deferred validation (decoded but NOT yet enforced) — honest gap list:\n");
    for (Deferred d : deferred) {
      b.append("   • ")
          .append(d.rule())
          .append(" — ")
          .append(d.reason())
          .append("  [")
          .append(d.closedBy())
          .append("]\n");
    }
    b.append("   (see lode/plan/honest-enforcing-node.md)");
    return b.toString();
  }

  /** Print the unwired superset — for callers with no validator in scope. */
  public static void print() {
    print(Posture.UNWIRED);
  }

  /** Print the deferred-rules banner for the node's OWN posture (the startup self-report). */
  public static void print(Posture posture) {
    LOG.log(System.Logger.Level.INFO, banner(posture));
  }
}
