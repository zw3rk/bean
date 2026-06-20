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

import java.util.List;

/**
 * The node's honest self-report of validation rules it <b>decodes but does not yet enforce</b>
 * (HE-B5, {@code lode/plan/honest-enforcing-node.md}). Printed at startup beside the enforcement
 * posture so an operator is never misled into thinking a monitored/decoded field is enforced.
 *
 * <p>Each entry is the audit output of "decode-but-don't-validate" sites — chiefly a validity-
 * relevant field consumed at parse time but not checked, or a state-dependent rule deferred until
 * its backing state is maintained — paired with the plan step that closes it. The list shrinks to
 * empty as those steps land; an empty list is the end-state ("nothing deferred").
 */
public final class DeferredRules {

  private DeferredRules() {}

  /** One deferred rule: a stable id, why it is deferred, and the plan step that closes it. */
  public record Deferred(String rule, String reason, String closedBy) {}

  /**
   * The current deferred set (verified against the code, 2026-06). Update this as steps land so the
   * startup banner stays truthful — it is the single place the node admits what it does not
   * enforce.
   */
  public static final List<Deferred> CURRENT =
      List.of(
          new Deferred(
              "phase-2 is_valid (block path)",
              "the follow path trusts the block's is_valid flag by default; a recompute-and-reject"
                  + " enforce path exists (-Dcardano.bean.phase2.enforce) but stays off until the"
                  + " from-genesis differential is clean; the mempool recomputes it",
              "HE-C5 (from-genesis differential) gates the HE-C6 default-on"),
          new Deferred(
              "script_data_hash",
              "the recompute mechanism is landed + byte-exact-tested (ScriptIntegrity: language"
                  + " views + Blake2b256 over redeemers‖datums‖views); the live MATCH is gated —"
                  + " it needs the original-wire redeemer/datum bytes retained through decode and"
                  + " the live cost-model vectors (skipped in SnapshotLoader today), then runs"
                  + " monitor-only before the flip",
              "HE-C3 (ScriptIntegrity landed); live match gated like HE-C6"),
          new Deferred(
              "governance vote semantics",
              "DisallowedVoters / GovActionsDoNotExist / InvalidPrevGovActionId /"
                  + " VotingOnExpiredGovAction deferred until the live gov/cert state is"
                  + " authoritative",
              "HE-B2 + HE-B3 (CertState + gov-state checks)"),
          new Deferred(
              "pool-registration conservation",
              "the deposit IS accounted when a live CertState is wired (HE-B4 landed); until the"
                  + " CertState seed (B2.6) the carve-out is the default, so pool-reg txs skip ADA"
                  + " conservation",
              "HE-B2.6 (snapshot CertState seed) enables the HE-B4 accounting live"),
          new Deferred(
              "ProposalDepositIncorrect (follow path)",
              "monitor-only on the follow path until per-epoch governance pparam enactment is"
                  + " recurring; the mempool still enforces it",
              "HE-B1 (recurring gov pparam enactment)"));

  /** Render the deferred-rules banner (empty list ⇒ a one-line "nothing deferred"). */
  public static String banner() {
    if (CURRENT.isEmpty()) {
      return "✓ deferred-validation: none — every decoded rule is enforced";
    }
    StringBuilder b = new StringBuilder();
    b.append("⚠ deferred validation (decoded but NOT yet enforced) — honest gap list:\n");
    for (Deferred d : CURRENT) {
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

  /** Print the deferred-rules banner to stdout (the startup self-report). */
  public static void print() {
    System.out.println(banner());
  }
}
