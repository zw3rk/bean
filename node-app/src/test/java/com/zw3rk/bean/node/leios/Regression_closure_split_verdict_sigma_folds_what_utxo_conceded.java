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
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * <b>The split verdict {@link LeiosSharedClosureBudget} exists to prevent, reached the one way the
 * shared budget cannot see.</b>
 *
 * <p>The budget shares the FETCH verdict, so neither sink dials a second campaign. It does not
 * share the FOLD decision — and the two sinks do not learn the closure only from the fetcher. Each
 * calls {@code heldClosure()}, which reads the EB store directly, and a store read is not something
 * a fetch decorator can intercept.
 *
 * <p>So when the UTxO half concedes body-only and the closure then lands from ANY other path before
 * the σ half runs, σ folds transactions the UTxO half never saw. That is exactly the 2026-08-25
 * divergence, arrived at from the other side: bean's two ledger halves disagree about one certified
 * EB, and nothing downstream reconciles them.
 *
 * <p>The deposit here is not contrived. {@code CompositeBlockSink} runs the two folds sequentially
 * with the governance tracker and both enactors in between, and two real threads deposit into that
 * store — {@code LeiosClosureRepair}'s 60 s sweep and the {@code leios-eb-fetch} follower. The
 * intervening sink below stands in for either one, which makes the race deterministic instead of
 * timing-dependent.
 */
final class Regression_closure_split_verdict_sigma_folds_what_utxo_conceded {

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

  /** Stands in for the repair sweep / EB follower landing the closure between the two folds. */
  private static final class DepositingOnCertRb implements BlockSink {
    private final AtomicReference<List<byte[]>> store;
    private final List<byte[]> closure;
    int applied;

    DepositingOnCertRb(AtomicReference<List<byte[]>> store, List<byte[]> closure) {
      this.store = store;
      this.closure = closure;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      if (++applied == 2) {
        store.set(closure); // the CertRB pass: after the UTxO fold, before the σ fold
      }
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

  @Test
  @Timeout(60)
  @DisplayName("(-) σ must NOT fold a closure that landed after the UTxO half already conceded")
  void sigmaHonoursTheUtxoHalfsConcession() {
    AtomicReference<List<byte[]>> store = new AtomicReference<>();
    // Never obtainable while either fold is asking: the budget is spent, the stall dials all miss.
    LeiosSharedClosureBudget fetch = new LeiosSharedClosureBudget((announceSlot, ebHash) -> false);

    Recording utxo = new Recording();
    Recording sigma = new Recording();
    DepositingOnCertRb between = new DepositingOnCertRb(store, List.of(new byte[] {4, 2}));

    EbFoldingBlockSink utxoSink =
        new EbFoldingBlockSink(utxo, (slot, eb) -> Optional.ofNullable(store.get()), null, 0, fetch);
    utxoSink.setClosureStallMillis(250); // short: the point is that it expires, not how long it is
    EbFoldingBlockSink sigmaSink =
        new EbFoldingBlockSink(
            sigma, (slot, eb) -> Optional.ofNullable(store.get()), null, 0, fetch);

    CompositeBlockSink follow = new CompositeBlockSink(List.of(utxoSink, between, sigmaSink));
    Chain c = chain();
    follow.applyBlock(new LedgerPoint(100, c.announcer().headerHash()), c.announcer().block());
    // CN26: the UTxO half HOLDS the CertRB (throws), so the composite stops there: σ never runs
    // and the split verdict cannot arise.
    org.junit.jupiter.api.Assertions.assertThrows(
        LeiosClosureNotHeldException.class,
        () -> follow.applyBlock(c.certAt(), c.certRb().block()));

    assertEquals(0, utxo.folded, "the UTxO half held — the closure never arrived in its window");
    assertEquals(
        utxo.folded,
        sigma.folded,
        "SPLIT VERDICT: σ folded a certified EB's transactions that the UTxO half applied"
            + " body-only. bean's two ledger halves now disagree, which is the 2026-08-25"
            + " divergence.");
    assertEquals(
        utxo.bodyOnly, sigma.bodyOnly, "both halves must have applied the same blocks body-only");
  }

  @Test
  @Timeout(60)
  @DisplayName("(+) a closure that lands INSIDE the UTxO stall is folded by both halves")
  void aClosureThatArrivesInTimeIsStillFoldedByBoth() {
    AtomicReference<List<byte[]>> store = new AtomicReference<>();
    // Misses the 3-round budget, then lands on an unbudgeted stall dial: the recovery this branch
    // was built for. Honouring a concession must not suppress it.
    LeiosSharedClosureBudget fetch =
        new LeiosSharedClosureBudget(
            new EbFoldingBlockSink.ClosureFetcher() {
              private int dials;

              @Override
              public boolean fetch(long announceSlot, byte[] ebHash) {
                if (++dials <= EbFoldingBlockSink.CLOSURE_FETCH_ATTEMPTS) {
                  return false;
                }
                store.set(List.of(new byte[] {7}));
                return true;
              }
            });

    Recording utxo = new Recording();
    Recording sigma = new Recording();
    DepositingOnCertRb between = new DepositingOnCertRb(store, List.of(new byte[] {7}));

    EbFoldingBlockSink utxoSink =
        new EbFoldingBlockSink(utxo, (slot, eb) -> Optional.ofNullable(store.get()), null, 0, fetch);
    utxoSink.setClosureStallMillis(30_000);
    EbFoldingBlockSink sigmaSink =
        new EbFoldingBlockSink(
            sigma, (slot, eb) -> Optional.ofNullable(store.get()), null, 0, fetch);

    CompositeBlockSink follow = new CompositeBlockSink(List.of(utxoSink, between, sigmaSink));
    Chain c = chain();
    follow.applyBlock(new LedgerPoint(100, c.announcer().headerHash()), c.announcer().block());
    follow.applyBlock(c.certAt(), c.certRb().block());

    assertEquals(1, utxo.folded, "the stall recovered the closure — the whole point of the branch");
    assertEquals(1, sigma.folded, "and σ folds the same closure");
  }
}
