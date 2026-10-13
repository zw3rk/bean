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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression (BEAN-AR-20260818-18) — the residual of BEAN-AR-20260818-32: Gate B's FOLD memo was
 * invalidated by the <b>announce</b> slot while the verdict is computed at the <b>certify</b> slot.
 *
 * <p>An EB is announced at slot {@code A} and certified by an RB at {@code C >= A +
 * MIN_CERTIFICATION_GAP}. The verdict, the fold and the CIP-0164 reuse marks all belong to {@code
 * C} — that is where they join the applied chain. Keying the memo's invalidation off {@code A} left
 * the whole {@code (A, C]} window uncovered: a rollback landing inside it unwound the fold and the
 * reuse marks (both keyed by the CertRB slot) but kept the memo, so the competing fork's certifying
 * RB hit the memo and folded <b>without re-validation</b> — the -32 park-bypass, narrowed to
 * in-window reorgs.
 */
final class Regression_ar18_gate_b_memo_keyed_by_certify_slot {

  private static final long ANNOUNCE_SLOT = 100;
  private static final long CERTIFY_SLOT = 130;
  private static final byte[] EB_HASH = filled(32, 0x0E);

  @Test
  void aRollbackInsideTheAnnounceToCertifyWindowDropsTheMemo() {
    // liveBase null + the synthetic profile ⇒ FOLD, so the memo is written without any ledger state.
    LeiosEbValidatingGate gate =
        new LeiosEbValidatingGate(() -> null, LeiosEbValidatingGate.Mode.MONITOR);

    EbFoldingBlockSink.Verdict verdict =
        gate.validate(ANNOUNCE_SLOT, CERTIFY_SLOT, EB_HASH, List.of());
    assertEquals(
        EbFoldingBlockSink.Verdict.Decision.FOLD,
        verdict.decision(),
        "precondition: the verdict is a FOLD, so it is memoised");
    assertTrue(gate.memoContainsForTest(hex(EB_HASH)), "precondition: the verdict is memoised");

    // A rollback INSIDE the announce→certify window: the fold and the reuse marks (keyed by the
    // CertRB slot) are unwound, so the verdict computed against that base must go with them.
    gate.rollbackTo(ANNOUNCE_SLOT + 5);

    assertFalse(
        gate.memoContainsForTest(hex(EB_HASH)),
        "a verdict computed at the certify slot must not survive a rollback below it — the fold it"
            + " was computed alongside has been unwound");
    assertEquals(0, gate.memoSizeForTest(), "nothing else is left memoised either");
  }

  @Test
  void aRollbackAboveTheCertifySlotLeavesTheMemoAlone() {
    // The other direction: the memo exists precisely so the sigma wrapper does not re-validate a
    // FOLD against a base the UTxO fold has already advanced. A rollback that does not reach the
    // certifying block must not throw that protection away.
    LeiosEbValidatingGate gate =
        new LeiosEbValidatingGate(() -> null, LeiosEbValidatingGate.Mode.MONITOR);
    gate.validate(ANNOUNCE_SLOT, CERTIFY_SLOT, EB_HASH, List.of());

    gate.rollbackTo(CERTIFY_SLOT + 1);

    assertTrue(
        gate.memoContainsForTest(hex(EB_HASH)),
        "a verdict whose certifying block is still applied stays valid");
  }

  /**
   * The wiring half: {@link EbFoldingBlockSink} must hand the validator the <b>CertRB's</b> slot,
   * not just the announce slot — otherwise the memo above has nothing correct to key off.
   */
  @Test
  void theFoldingSinkNamesTheCertifyingBlocksSlot() {
    long[] seen = {Long.MIN_VALUE, Long.MIN_VALUE};
    EbFoldingBlockSink.ClosureValidator recorder =
        new EbFoldingBlockSink.ClosureValidator() {
          @Override
          public EbFoldingBlockSink.Verdict validate(
              long announceSlot, byte[] ebHash, List<byte[]> closure) {
            throw new AssertionError("the sink must use the certify-slot-bearing overload");
          }

          @Override
          public EbFoldingBlockSink.Verdict validate(
              long announceSlot, long certifySlot, byte[] ebHash, List<byte[]> closure) {
            seen[0] = announceSlot;
            seen[1] = certifySlot;
            return EbFoldingBlockSink.Verdict.FOLD;
          }
        };
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            new NoopSink(),
            // A non-empty closure: an empty list reads as "not obtained" and never reaches the gate.
            (slot, ebHash) -> Optional.of(List.of(new byte[] {0x01})),
            null,
            0,
            EbFoldingBlockSink.ClosureFetcher.NONE,
            recorder);

    var announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            ANNOUNCE_SLOT,
            filled(32, 0x01),
            SyntheticLeiosBlocks.announcement(EB_HASH, 1082),
            false,
            null,
            List.of());
    sink.applyBlock(new LedgerPoint(ANNOUNCE_SLOT, announcer.headerHash()), announcer.block());
    var certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            CERTIFY_SLOT,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    sink.applyBlock(new LedgerPoint(CERTIFY_SLOT, certRb.headerHash()), certRb.block());

    assertEquals(ANNOUNCE_SLOT, seen[0], "the announce slot is still supplied");
    assertEquals(
        CERTIFY_SLOT,
        seen[1],
        "the verdict is computed at the CERTIFYING block's slot — that is the slot it joins the"
            + " applied chain at, and the slot a rollback must invalidate it by");
  }

  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.empty();
    }
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
