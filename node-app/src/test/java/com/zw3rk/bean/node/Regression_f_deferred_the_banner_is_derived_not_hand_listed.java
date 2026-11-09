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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.blockfetch.FetchedBlockVerifier;
import com.zw3rk.bean.node.DeferredRules.Deferred;
import com.zw3rk.bean.node.DeferredRules.Posture;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * F-DEFERRED — the startup honesty banner must be DERIVED from what the node enforces.
 *
 * <p>{@code DeferredRules.CURRENT} was one hand-written list annotated "verified against the code,
 * 2026-06". Three months later it was wrong in both directions: it still listed governance vote
 * semantics and pool-registration conservation, which the boot now <em>requires</em>, and it
 * omitted rules that really are open (the block-path {@code auxiliary_data_hash} binding, the
 * segregated body-vector invariants, the declared-equals-actual {@code block_body_size} half,
 * {@code validCommitteeTerm}). A banner whose whole job is honesty had become the least trustworthy
 * line of the startup log, and nothing could notice — which is exactly what a hand-list does.
 *
 * <p>Two properties are pinned here. Rules with a runtime switch drop out of the list by themselves
 * once armed. Rules with no switch are constants in the catalogue, so this test exercises one of
 * them against the real code and goes red the day it starts being enforced, forcing the catalogue
 * to be updated with it.
 */
final class Regression_f_deferred_the_banner_is_derived_not_hand_listed {

  /**
   * (−) Arming a rule removes it from the banner. Under the unwired posture both are reported;
   * under the posture of a validator whose gov and cert state ARE required, neither is — which is
   * the posture the running node has by the time the banner prints.
   */
  @Test
  void armingARuleRemovesItFromTheBanner() {
    assertTrue(names(Posture.UNWIRED).contains("governance vote semantics"));
    assertTrue(names(Posture.UNWIRED).contains("pool-registration conservation"));

    BlockValidator wired = new BlockValidator(null, null, 0);
    wired.requireGovState();
    wired.requireValidationCertState();

    List<String> armed = names(Posture.observe(wired));
    assertFalse(
        armed.contains("governance vote semantics"),
        "the node requires the gov-state checks; the banner must not call them deferred: " + armed);
    assertFalse(
        armed.contains("pool-registration conservation"),
        "the node requires CertState; pool-reg conservation is not deferred: " + armed);
  }

  /** (−) The ProposalDepositIncorrect carve-out is likewise reported from the live flag. */
  @Test
  void theProposalDepositCarveOutIsReportedFromTheLiveFlag() {
    BlockValidator monitorOnly = new BlockValidator(null, null, 0);
    assertTrue(
        names(Posture.observe(monitorOnly)).contains("ProposalDepositIncorrect (follow path)"));

    BlockValidator enacting = new BlockValidator(null, null, 0);
    enacting.setRatifyEnact(true);
    assertFalse(
        names(Posture.observe(enacting)).contains("ProposalDepositIncorrect (follow path)"),
        "with the recurring enactment applying the carve-out is removed (HE-B1)");
  }

  /** (−) The rules the 2026-09-21 review found MISSING are reported under the default posture. */
  @Test
  void theOmittedOpenRulesAreReported() {
    List<String> reported = names(Posture.UNWIRED);
    assertTrue(reported.contains("auxiliary_data_hash (block path)"), "D-AUX: " + reported);
    assertTrue(
        reported.contains("segregated body vector arity (block path)"), "D-BVEC: " + reported);
    assertTrue(reported.contains("block_body_size declared-equals-actual"), "D-BSIZE: " + reported);
    assertTrue(reported.contains("validCommitteeTerm"), "validCommitteeTerm: " + reported);
  }

  /**
   * (+) And the two strict-wire rules drop out together when that boundary is enforced.
   *
   * <p>Owner approval 2026-10-01 (WS65 pinned defaults): "script_data_hash" is no longer in the
   * expected list — L-SDH's {@code scriptIntegrity.blockEnforce} is now default-on (a kill-switch),
   * so {@code DeferredRules.CATALOGUE} no longer carries it at all (CLOSED unconditionally, like
   * the HE-C6 phase-2 precedent), independently of this posture's switches.
   *
   * <p>NDC-2: "script well-formedness (block path)" is no longer in the expected list either.
   * 44aaf87ec flipped {@code MonitoredRule.SCRIPT_WELL_FORMED} into {@code DEFAULT_ENFORCED}, so
   * the row is listed only under its kill-switch {@code
   * -Dcardano.bean.scriptWellFormed.blockEnforce=false}, which this test does not set ({@code
   * Regression_ndc2_deferred_rules_lists_script_well_formedness} pins both postures).
   */
  @Test
  void theStrictWireRulesDropOutWhenThatBoundaryIsEnforced() {
    Posture enforcing = new Posture(true, true, true, true);

    assertEquals(
        List.of(
            "block_body_size declared-equals-actual",
            "validCommitteeTerm",
            "DELEG delegatee/delegator membership, POOL minPoolCost and retire membership"
                + " (block path)",
            // NDC-4 committee: count-only until the monitored soak flips COMMITTEE_CERTS and
            // COMMITTEE_VOTERS
            "committee state rules (block path)",
            // NDC-1: count-only until the history replays and the monitored soak flip it
            "Plutus text memory per semantics variant (block path)"),
        names(enforcing),
        "with every switch armed, only the rules with no switch remain");
  }

  /**
   * (+) TEST PIN for a rule with no runtime switch. {@code block_body_size} declared-equals-actual
   * is listed as open, so a block whose header declares a size its body does not have must still be
   * accepted. When someone implements WrongBlockBodySizeBBODY this goes red, and the catalogue
   * entry above has to go with it — which is the point: a constant entry cannot silently rot.
   */
  @Test
  void theDeclaredEqualsActualBodySizeIsGenuinelyStillOpen() {
    byte[] header = conwayHeader(42, 1, bodyHashOf(EMPTY_BODY)); // declares 1 byte
    byte[] raw = conwayBlock(header, EMPTY_BODY); // actual body is not 1 byte
    BlockView view = BlockView.decode(raw);

    // A generous ceiling, so only the EQUALITY rule could possibly refuse this.
    FetchedBlockVerifier.verify(raw, view.header(), Point.at(42, Blake2b.hash256(header)), 90_112);
  }

  /** (+) Every catalogue entry, not just the unwired ones, still names a reason and a plan step. */
  @Test
  void everyEntryNamesItsReasonAndClosingStep() {
    for (Posture posture : List.of(Posture.UNWIRED, new Posture(true, true, true, true))) {
      for (Deferred d : DeferredRules.deferred(posture)) {
        assertFalse(d.rule().isBlank(), "rule named");
        assertFalse(d.reason().isBlank(), "reason given: " + d.rule());
        assertTrue(d.closedBy().startsWith("HE-"), "names the plan step: " + d.rule());
        assertTrue(DeferredRules.banner(posture).contains(d.rule()), "rendered: " + d.rule());
      }
    }
  }

  // ---- fixtures ------------------------------------------------------------------------------

  private static List<String> names(Posture posture) {
    return DeferredRules.deferred(posture).stream().map(Deferred::rule).toList();
  }

  private static final List<byte[]> EMPTY_BODY =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  private static byte[] conwayHeader(long slot, long bodySize, byte[] bodyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(slot)
        .writeNull()
        .writeBytes(filled(32, 0x11))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(bodySize)
        .writeBytes(bodyHash)
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  private static byte[] conwayBlock(byte[] header, List<byte[]> segments) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(1 + segments.size())
            .writeEncoded(header);
    for (byte[] seg : segments) {
      w.writeEncoded(seg);
    }
    return w.toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
