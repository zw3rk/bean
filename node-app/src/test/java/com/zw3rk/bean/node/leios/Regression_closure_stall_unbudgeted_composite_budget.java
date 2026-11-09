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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Production crosses {@link LeiosSharedClosureBudget} with {@link
 * EbFoldingBlockSink#setClosureStallMillis} on the UTxO fold only. {@link
 * Regression_closure_verdict_scoped_to_one_composite_application} composes the budget but leaves
 * stall at 0; {@link Regression_closure_stall_before_conceding_body_only} exercises the stall with
 * a raw fetcher. Nothing crossed them — which is why the stall performed zero network dials in
 * production (the budget returned the cached verdict without dialling once {@code roundsUsed >= 3}).
 */
final class Regression_closure_stall_unbudgeted_composite_budget {

  private static final class Recording implements BlockSink {
    int bodyOnly;
    int folded;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      bodyOnly++;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      folded++;
    }

    @Override
    public void applyCertifiedBlock(
        LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
      folded++;
    }

    /**
     * An announcing RB reaches the fold delegate pre-decoded (S7-R5-C1, 38f730205). Count it by
     * what it folds: an empty endorser list is a body-only apply, not a closure fold.
     */
    @Override
    public void applyDecoded(PreDecodedBlock pre) {
      if (pre.endorserBlockTxBodies().isEmpty()) {
        bodyOnly++;
      } else {
        folded++;
      }
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static final class Intervening implements BlockSink {
    int applied;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied++;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static final byte[] ANNOUNCED_EB = filled(32, 0x0E);

  private record Chain(
      SyntheticLeiosBlocks.Built announcer, SyntheticLeiosBlocks.Built certRb, LedgerPoint certAt) {}

  private static Chain chain() {
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(ANNOUNCED_EB, 1082),
            false,
            null,
            List.of());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            111,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    return new Chain(announcer, certRb, new LedgerPoint(111, certRb.headerHash()));
  }

  /** Production shape: UTxO fold (with stall), intervening sinks, σ fold (no stall). */
  private static CompositeBlockSink follow(
      Recording utxo,
      Recording sigma,
      Intervening governance,
      EbFoldingBlockSink.ClosureResolver resolver,
      LeiosSharedClosureBudget fetch,
      long utxoStallMillis) {
    EbFoldingBlockSink utxoSink =
        new EbFoldingBlockSink(utxo, resolver, null, 0, fetch);
    utxoSink.setClosureStallMillis(utxoStallMillis);
    EbFoldingBlockSink sigmaSink =
        new EbFoldingBlockSink(sigma, resolver, null, 0, fetch);
    return new CompositeBlockSink(List.of(utxoSink, governance, sigmaSink));
  }

  @Test
  @Timeout(60)
  @DisplayName("(+) stall dials CONTINUE after the shared budget is exhausted (production stack)")
  void stallKeepsDiallingAfterBudgetExhaustion() {
    AtomicInteger dials = new AtomicInteger();
    AtomicReference<List<byte[]>> deposited = new AtomicReference<>();
    LeiosSharedClosureBudget fetch =
        new LeiosSharedClosureBudget(
            (announceSlot, ebHash) -> {
              int n = dials.incrementAndGet();
              if (n <= EbFoldingBlockSink.CLOSURE_FETCH_ATTEMPTS) {
                return false;
              }
              deposited.set(List.of(new byte[] {9}));
              return true;
            });

    Recording utxo = new Recording();
    Recording sigma = new Recording();
    Intervening governance = new Intervening();
    CompositeBlockSink follow =
        follow(
            utxo,
            sigma,
            governance,
            (slot, ebHash) -> Optional.ofNullable(deposited.get()),
            fetch,
            30_000);

    Chain c = chain();
    follow.applyBlock(new LedgerPoint(100, c.announcer().headerHash()), c.announcer().block());
    follow.applyBlock(c.certAt(), c.certRb().block());

    assertTrue(
        dials.get() > EbFoldingBlockSink.CLOSURE_FETCH_ATTEMPTS,
        "the stall must use fetchUnbudgeted and dial AFTER the 3-round budget is spent");
    assertEquals(1, utxo.folded, "the UTxO half folded the late-arriving closure");
    assertEquals(1, sigma.folded, "the σ half folded the same closure");
    assertEquals(
        utxo.folded,
        sigma.folded,
        "both ledger halves must reach the SAME verdict for one certified EB");
    assertEquals(2, governance.applied, "intervening sink ran for the announcer and the CertRB");
  }

  @Test
  @Timeout(60)
  @DisplayName("(+) σ does not stall — it reads the closure the UTxO stall landed")
  void sigmaFoldHasNoStallAndMatchesUtxoVerdict() {
    AtomicInteger dials = new AtomicInteger();
    AtomicReference<List<byte[]>> deposited = new AtomicReference<>();
    LeiosSharedClosureBudget fetch =
        new LeiosSharedClosureBudget(
            (announceSlot, ebHash) -> {
              if (dials.incrementAndGet() <= EbFoldingBlockSink.CLOSURE_FETCH_ATTEMPTS) {
                return false;
              }
              deposited.set(List.of(new byte[] {7, 8}));
              return true;
            });

    Recording utxo = new Recording();
    Recording sigma = new Recording();
    Intervening governance = new Intervening();
    CompositeBlockSink follow =
        follow(
            utxo,
            sigma,
            governance,
            (slot, ebHash) -> Optional.ofNullable(deposited.get()),
            fetch,
            15_000);

    long start = System.nanoTime();
    Chain c = chain();
    follow.applyBlock(new LedgerPoint(100, c.announcer().headerHash()), c.announcer().block());
    follow.applyBlock(c.certAt(), c.certRb().block());
    long elapsedMillis = (System.nanoTime() - start) / 1_000_000L;

    assertEquals(1, utxo.folded);
    assertEquals(1, sigma.folded);
    assertTrue(
        elapsedMillis < 14_000,
        "σ must not run its own stall window (would roughly double the block time)");
  }
}
