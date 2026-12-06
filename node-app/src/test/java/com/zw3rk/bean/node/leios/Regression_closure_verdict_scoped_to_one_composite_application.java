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
import org.junit.jupiter.api.Test;

/**
 * Regression — one certified EB gets ONE targeted-fetch budget, scoped to ONE COMPOSITE APPLICATION
 * of its certifying block, through the real production sink wiring.
 *
 * <p>The UTxO fold and the σ/CertState fold are two separate {@link EbFoldingBlockSink} instances
 * that each ran their own {@code obtainClosure} loop, so a certified EB's budget was spent twice and
 * the two halves could reach DIFFERENT verdicts. Measured on the live producer: the UTxO sink gave
 * up and folded body-only while the σ sink obtained the same closure moments later — σ folded
 * transactions the UTxO half never saw, and bean's two ledger halves diverged from each other.
 *
 * <p>The scope is the certifying POINT, which {@code CompositeBlockSink} hands to every sink it
 * fans a block out to, together with the P1 closure identity. It is deliberately NOT an elapsed-time
 * window: the two fold sinks are sequential but NOT adjacent — {@code NodeBootstrap.composeFollowSink}
 * puts the governance tracker and both enactors between them, with nothing bounding how long they
 * take — so a window could expire mid-application and let σ start the second campaign the sharing
 * exists to prevent.
 */
final class Regression_closure_verdict_scoped_to_one_composite_application {

  /** A fold sink that records whether the closure was folded or the block applied body-only. */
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

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.of(new LedgerPoint(42, new byte[32]));
    }
  }

  /** Stands for governance / the enactors / the mempool prune — whatever runs between the folds. */
  private static final class Intervening implements BlockSink {
    int applied;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied++;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.empty();
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static final byte[] ANNOUNCED_EB = filled(32, 0x0E);

  /** The announcing RB and the direct-child CertRB the production fold sees, in that order. */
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

  /** The production shape: UTxO fold, then the intervening sinks, then the σ fold. */
  private static CompositeBlockSink follow(
      Recording utxo,
      Recording sigma,
      Intervening governance,
      EbFoldingBlockSink.ClosureResolver resolver,
      EbFoldingBlockSink.ClosureFetcher fetcher) {
    return new CompositeBlockSink(
        List.of(
            new EbFoldingBlockSink(utxo, resolver, null, 0, fetcher),
            governance,
            new EbFoldingBlockSink(sigma, resolver, null, 0, fetcher)));
  }

  @Test
  void bothFoldSinksSpendOneBudgetAndReachOneVerdict() {
    AtomicInteger dials = new AtomicInteger();
    // The observed peer: silent for the whole of one sink's budget. Without one shared budget the σ
    // sink runs a second campaign of its own and the two halves can split.
    LeiosSharedClosureBudget fetch =
        new LeiosSharedClosureBudget((announceSlot, ebHash) -> dials.incrementAndGet() < 0);

    Recording utxo = new Recording();
    Recording sigma = new Recording();
    Intervening governance = new Intervening();
    CompositeBlockSink follow =
        follow(utxo, sigma, governance, (slot, ebHash) -> Optional.empty(), fetch);

    Chain c = chain();
    follow.applyBlock(new LedgerPoint(100, c.announcer().headerHash()), c.announcer().block());
    // CN26: the first (UTxO) fold sink HOLDS the unobtainable CertRB; the composite stops there.
    org.junit.jupiter.api.Assertions.assertThrows(
        LeiosClosureNotHeldException.class,
        () -> follow.applyBlock(c.certAt(), c.certRb().block()));

    assertEquals(
        EbFoldingBlockSink.CLOSURE_FETCH_ATTEMPTS,
        dials.get(),
        "one certifying block spends ONE fetch budget, however many fold sinks it passes through");
    assertEquals(
        1, governance.applied, "the intervening sink ran for the announcer only: the CertRB is held");
    assertEquals(
        utxo.folded,
        sigma.folded,
        "the UTxO half and the σ half must reach the SAME verdict for one certified EB");
    assertEquals(0, utxo.folded, "the closure was never obtained, so neither half folded it");
  }

  @Test
  void theFirstSinksLaterAttemptStillLandsTheClosureForBothHalves() {
    // Sharing must suppress only the SECOND sink's redundant rounds. The first sink's 2nd and 3rd
    // attempts are why a closure that arrives late is still folded at all — collapsing the budget
    // to one round would drop exactly the closures this fix exists to keep.
    AtomicInteger dials = new AtomicInteger();
    AtomicReference<List<byte[]>> deposited = new AtomicReference<>();
    LeiosSharedClosureBudget fetch =
        new LeiosSharedClosureBudget(
            (announceSlot, ebHash) -> {
              if (dials.incrementAndGet() < 2) {
                return false; // the first round finds the peer silent
              }
              deposited.set(List.of(new byte[] {9, 8, 7})); // the second one serves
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
            fetch);

    Chain c = chain();
    follow.applyBlock(new LedgerPoint(100, c.announcer().headerHash()), c.announcer().block());
    follow.applyBlock(c.certAt(), c.certRb().block());

    assertEquals(2, dials.get(), "the first sink's second attempt ran, and nothing dialled after");
    assertEquals(1, utxo.folded, "the UTxO half folded the closure its retry landed");
    assertEquals(1, sigma.folded, "and the σ half folded the same one, without dialling");
  }

  @Test
  void aRollbackMakesTheSameCertBlockANewOpportunity() {
    // The verdict is a property of the applied chain. A CertRB re-presented after a rollback must
    // dial again rather than inherit an "unobtainable" computed on a chain that no longer exists —
    // which means EbFoldingBlockSink has to forward the rollback to the fetcher, not just to Gate B.
    AtomicInteger dials = new AtomicInteger();
    LeiosSharedClosureBudget fetch =
        new LeiosSharedClosureBudget((announceSlot, ebHash) -> dials.incrementAndGet() < 0);

    Recording utxo = new Recording();
    Recording sigma = new Recording();
    Intervening governance = new Intervening();
    CompositeBlockSink follow =
        follow(utxo, sigma, governance, (slot, ebHash) -> Optional.empty(), fetch);

    Chain c = chain();
    LedgerPoint announceAt = new LedgerPoint(100, c.announcer().headerHash());
    follow.applyBlock(announceAt, c.announcer().block());
    org.junit.jupiter.api.Assertions.assertThrows(
        LeiosClosureNotHeldException.class,
        () -> follow.applyBlock(c.certAt(), c.certRb().block()));
    assertEquals(EbFoldingBlockSink.CLOSURE_FETCH_ATTEMPTS, dials.get());

    follow.rollbackTo(announceAt);
    org.junit.jupiter.api.Assertions.assertThrows(
        LeiosClosureNotHeldException.class,
        () -> follow.applyBlock(c.certAt(), c.certRb().block()));
    assertEquals(
        2 * EbFoldingBlockSink.CLOSURE_FETCH_ATTEMPTS,
        dials.get(),
        "after a rollback the same certifying block gets a fresh budget");
  }
}
