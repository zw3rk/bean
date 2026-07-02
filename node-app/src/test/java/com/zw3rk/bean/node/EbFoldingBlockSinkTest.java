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
import static org.junit.jupiter.api.Assertions.assertSame;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * B3.4b routing gate (lode/plan/leios-block-adoption-milestone.md) — {@link EbFoldingBlockSink}
 * folds an adopted RB's Endorser-Block tx bodies into the delegate's EB-aware apply when the block's
 * slot has retained EB txs, and is otherwise inert (plain RB-only apply), passing rollback / applied
 * point straight through. Pure unit test over a recording delegate.
 */
final class EbFoldingBlockSinkTest {

  /** Records which {@link BlockSink} overload the decorator invoked, and with what. */
  private static final class Recording implements BlockSink {
    int calls2;
    int calls3;
    int rollbacks;
    List<byte[]> ebSeen;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      calls2++;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      calls3++;
      ebSeen = endorserBlockTxBodies;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      rollbacks++;
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.of(new LedgerPoint(42, new byte[32]));
    }
  }

  private static LedgerPoint at(long slot) {
    return new LedgerPoint(slot, new byte[32]);
  }

  @Test
  void foldsEbTxsIntoTheDelegateWhenTheSlotHasThem() {
    Recording rec = new Recording();
    List<byte[]> ebTxs = List.of(new byte[] {1, 2}, new byte[] {3});
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(rec, slot -> slot == 100 ? Optional.of(ebTxs) : Optional.empty());

    sink.applyBlock(at(100), new byte[] {9});

    assertEquals(1, rec.calls3, "the EB-aware 3-arg apply is used when EB txs exist for the slot");
    assertEquals(0, rec.calls2, "the plain apply is not used");
    assertSame(ebTxs, rec.ebSeen, "the exact retained EB tx bodies are folded through");
  }

  @Test
  void delegatesPlainApplyWhenNoEbTxsForTheSlot() {
    Recording rec = new Recording();
    EbFoldingBlockSink sink = new EbFoldingBlockSink(rec, slot -> Optional.empty());

    sink.applyBlock(at(100), new byte[] {9});

    assertEquals(1, rec.calls2, "no EB txs for the slot ⇒ plain RB-only apply (inert off Leios)");
    assertEquals(0, rec.calls3);
  }

  @Test
  void anEmptyEbTxListIsTreatedAsRbOnly() {
    Recording rec = new Recording();
    EbFoldingBlockSink sink = new EbFoldingBlockSink(rec, slot -> Optional.of(List.of()));

    sink.applyBlock(at(100), new byte[] {9});

    assertEquals(1, rec.calls2, "an empty EB tx list folds nothing");
    assertEquals(0, rec.calls3);
  }

  @Test
  void rollbackAndAppliedPointPassThroughToTheDelegate() {
    Recording rec = new Recording();
    EbFoldingBlockSink sink = new EbFoldingBlockSink(rec, slot -> Optional.empty());

    sink.rollbackTo(at(5));
    assertEquals(1, rec.rollbacks, "rollback forwards to the delegate");
    assertEquals(
        42, sink.appliedPoint().orElseThrow().slot(), "appliedPoint forwards the resume point");
  }
}
