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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression (K-COMPOSITE3): {@code CompositeBlockSink} overrode the 2-arg {@code applyBlock},
 * {@code applyDecoded}, {@code rollbackTo}, the batch pair and the cursor methods — but NOT {@code
 * applyBlock(point, raw, List)} nor {@code applyCertifiedBlock}. Both therefore fell through to
 * {@code BlockSink}'s defaults, which route to the 2-arg, and the composite then fanned THAT out.
 *
 * <p>Two things are lost at the wrapper:
 *
 * <ul>
 *   <li>the Endorser-Block transaction bodies — the composite's children each see the RB alone, so
 *       an EB-carried spend never folds (the {@code from-genesis-utxo-eb-gap} defect the 3-arg
 *       exists to close);
 *   <li>the <b>authority</b> of a quorum-certified closure — {@code BlockSink.applyCertifiedBlock}
 *       states in terms that a decorator forwarding the 3-arg must forward this too, "or the
 *       authority is silently downgraded to a local one at the wrapper". Downgraded, {@code
 *       LedgerStateTracker}'s ENFORCE posture may refuse a certified block, and the follower
 *       crash/reconnect-loops on it for ever.
 * </ul>
 *
 * <p>Latent today: every production call site uses the 2-arg and EB closures resolve below the
 * composite. {@code AdoptionSinkCoordinator} and {@code LeiosAnnouncementBlockSink} — the other two
 * decorators — already forward the 3-arg, so the composite was the odd one out.
 */
final class Regression_k_composite3_forwards_the_three_arg_and_certified_applies {

  /** Records the exact {@link BlockSink} entry point each call arrived through. */
  private static final class ArityRecordingSink implements BlockSink {
    private final String name;
    private final List<String> log;
    private final RuntimeException applyFailure;
    private LedgerPoint applied;

    ArityRecordingSink(String name, List<String> log, RuntimeException applyFailure) {
      this.name = name;
      this.log = log;
      this.applyFailure = applyFailure;
    }

    static ArityRecordingSink plain(String name, List<String> log) {
      return new ArityRecordingSink(name, log, null);
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      log.add(name + ":apply2");
      commit(point);
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      log.add(name + ":apply3(" + endorserBlockTxBodies.size() + ")");
      commit(point);
    }

    @Override
    public void applyCertifiedBlock(
        LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
      log.add(name + ":certified(" + certifiedClosure.size() + ")");
      commit(point);
    }

    private void commit(LedgerPoint point) {
      if (applyFailure != null) {
        throw applyFailure;
      }
      applied = point;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      log.add(name + ":rollback");
      applied = point;
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.ofNullable(applied);
    }
  }

  private static final LedgerPoint PARENT = new LedgerPoint(100, new byte[] {0x0A});
  private static final LedgerPoint POINT = new LedgerPoint(101, new byte[] {0x0B});
  private static final byte[] RAW = new byte[] {1, 2, 3};
  private static final List<byte[]> EB_TXS = List.of(new byte[] {4}, new byte[] {5});

  /**
   * (−) The defect: the 3-arg apply must reach every child's 3-arg. Falling through to the default
   * dropped the EB transaction bodies at the wrapper.
   */
  @Test
  void theThreeArgApplyMustReachEveryChildAsAThreeArgApply() {
    List<String> log = new ArrayList<>();
    CompositeBlockSink composite =
        new CompositeBlockSink(
            List.of(ArityRecordingSink.plain("utxo", log), ArityRecordingSink.plain("sigma", log)));

    composite.applyBlock(POINT, RAW, EB_TXS);

    assertEquals(
        List.of("utxo:apply3(2)", "sigma:apply3(2)"),
        log,
        "the composite must forward the EB bodies, not downgrade to the 2-arg");
  }

  /**
   * (−) The defect: a quorum-certified closure must reach every child's {@code
   * applyCertifiedBlock}. Downgrading it to the local-authority 3-arg lets a sink's own verdict
   * refuse a block the network has certified — the wedge {@code BlockSink#applyCertifiedBlock}
   * exists to prevent.
   */
  @Test
  void aCertifiedClosureMustReachEveryChildAsACertifiedApply() {
    List<String> log = new ArrayList<>();
    CompositeBlockSink composite =
        new CompositeBlockSink(
            List.of(ArityRecordingSink.plain("utxo", log), ArityRecordingSink.plain("sigma", log)));

    composite.applyCertifiedBlock(POINT, RAW, EB_TXS);

    assertEquals(
        List.of("utxo:certified(2)", "sigma:certified(2)"),
        log,
        "certificate authority must survive the decorator");
  }

  /**
   * (+) The new overrides keep {@link CompositeBlockSink#applyBlock(LedgerPoint, byte[])}'s
   * all-or-nothing atomicity: a later child throwing rewinds the earlier ones to the parent, so the
   * composite leaves no partial state.
   */
  @Test
  void theThreeArgApplyKeepsTheAllOrNothingRewind() {
    List<String> log = new ArrayList<>();
    RuntimeException boom = new IllegalStateException("fold failed");
    ArityRecordingSink first = ArityRecordingSink.plain("utxo", log);
    ArityRecordingSink failing = new ArityRecordingSink("ledgerdb", log, boom);
    ArityRecordingSink trailing = ArityRecordingSink.plain("sigma", log);
    // Seed the parent point every sink sits at before the block.
    first.rollbackTo(PARENT);
    failing.rollbackTo(PARENT);
    trailing.rollbackTo(PARENT);
    log.clear();

    CompositeBlockSink composite = new CompositeBlockSink(List.of(first, failing, trailing));

    assertSame(boom, assertThrows(RuntimeException.class, () -> composite.applyBlock(POINT, RAW, EB_TXS)));
    assertEquals(
        List.of(
            "utxo:apply3(2)",
            "ledgerdb:apply3(2)",
            "ledgerdb:rollback",
            "utxo:rollback"),
        log,
        "the applied sinks (and the one that threw) rewind in reverse order to the parent");
    assertEquals(Optional.of(PARENT), first.appliedPoint(), "no partial state survives");
  }

  /** (+) The same rewind on the certified path. */
  @Test
  void theCertifiedApplyKeepsTheAllOrNothingRewind() {
    List<String> log = new ArrayList<>();
    RuntimeException boom = new IllegalStateException("fold failed");
    ArityRecordingSink first = ArityRecordingSink.plain("utxo", log);
    ArityRecordingSink failing = new ArityRecordingSink("sigma", log, boom);
    first.rollbackTo(PARENT);
    failing.rollbackTo(PARENT);
    log.clear();

    CompositeBlockSink composite = new CompositeBlockSink(List.of(first, failing));

    assertSame(
        boom,
        assertThrows(RuntimeException.class, () -> composite.applyCertifiedBlock(POINT, RAW, EB_TXS)));
    assertEquals(
        List.of("utxo:certified(2)", "sigma:certified(2)", "sigma:rollback", "utxo:rollback"), log);
    assertEquals(Optional.of(PARENT), first.appliedPoint());
  }

  /** (+) The 2-arg path is untouched — it still fans out as the 2-arg. */
  @Test
  void theTwoArgApplyIsUnchanged() {
    List<String> log = new ArrayList<>();
    CompositeBlockSink composite =
        new CompositeBlockSink(
            List.of(ArityRecordingSink.plain("utxo", log), ArityRecordingSink.plain("sigma", log)));

    composite.applyBlock(POINT, RAW);

    assertEquals(List.of("utxo:apply2", "sigma:apply2"), log);
  }
}
