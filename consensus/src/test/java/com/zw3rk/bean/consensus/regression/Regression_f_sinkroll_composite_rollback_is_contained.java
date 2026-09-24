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
 * Regression (F-SINKROLL): {@code CompositeBlockSink}'s <b>compensating</b> fan-outs — {@code
 * rollbackTo}, {@code beginReorgBatch}, {@code endReorgBatch} — ran an unguarded {@code for (var s :
 * sinks) s.rollbackTo(point)}, so a throw from sink <i>i</i> skipped sinks <i>i+1…n</i> entirely.
 *
 * <p><b>Why that is the σ-drift shape.</b> {@code ReorgCoordinator}'s apply-failure path calls
 * {@code sink.rollbackTo(backPoint)} <em>before</em> {@code rollChainBackOrFail}. A throw part-way
 * through the fan-out therefore leaves the ChainDb rolled back to the ancestor (the coordinator
 * still runs its chain half) while the trailing sinks — crucially the {@code LedgerStateTracker},
 * which the composite applies LAST — stay on the abandoned branch. The next adoption computes its
 * common ancestor from the chain store and gap-skips those sinks through their own per-point
 * idempotency guard: exactly the silent σ-drift (#35) the surrounding comments defend against. The
 * forward fan-outs ({@code applyBlock}, {@code applyDecoded}) already run a reverse rewind with
 * {@code addSuppressed}; the compensating ones did not.
 *
 * <p>No production sink throws from {@code rollbackTo} today — an mmap/IO {@code
 * UncheckedIOException} from the UTxO overlay, or any future sink, re-arms it. A compensating
 * fan-out must be best-effort across <em>every</em> child and must still report the fault.
 */
final class Regression_f_sinkroll_composite_rollback_is_contained {

  /** A sink that records the compensating calls it received, and can be told to throw. */
  private static final class RecordingSink implements BlockSink {
    private final String name;
    private final List<String> log;
    private final RuntimeException rollbackFailure;
    private final RuntimeException beginFailure;
    private final RuntimeException endFailure;

    RecordingSink(
        String name,
        List<String> log,
        RuntimeException rollbackFailure,
        RuntimeException beginFailure,
        RuntimeException endFailure) {
      this.name = name;
      this.log = log;
      this.rollbackFailure = rollbackFailure;
      this.beginFailure = beginFailure;
      this.endFailure = endFailure;
    }

    static RecordingSink plain(String name, List<String> log) {
      return new RecordingSink(name, log, null, null, null);
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      log.add(name + ":apply");
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      log.add(name + ":rollback");
      if (rollbackFailure != null) {
        throw rollbackFailure;
      }
    }

    @Override
    public void beginReorgBatch() {
      log.add(name + ":begin");
      if (beginFailure != null) {
        throw beginFailure;
      }
    }

    @Override
    public void endReorgBatch() {
      log.add(name + ":end");
      if (endFailure != null) {
        throw endFailure;
      }
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.empty();
    }
  }

  private static final LedgerPoint ANCESTOR = new LedgerPoint(100, new byte[] {0x0A});

  /**
   * (−) The defect: a throw from the middle sink's {@code rollbackTo} must not skip the sinks
   * behind it. Every child is rolled back, and the original fault still escapes to the caller (the
   * reorg coordinator needs it to roll the chain store back and rethrow).
   */
  @Test
  void aThrowingSinkMustNotSkipTheRollbackOfTheSinksBehindIt() {
    List<String> log = new ArrayList<>();
    RuntimeException boom = new IllegalStateException("mmap rollback failed");
    CompositeBlockSink composite =
        new CompositeBlockSink(
            List.of(
                RecordingSink.plain("utxo", log),
                new RecordingSink("ledgerdb", log, boom, null, null),
                RecordingSink.plain("governance", log),
                RecordingSink.plain("sigma", log)));

    RuntimeException thrown =
        assertThrows(RuntimeException.class, () -> composite.rollbackTo(ANCESTOR));

    assertSame(boom, thrown, "the original fault must reach the caller unchanged");
    assertEquals(
        List.of("utxo:rollback", "ledgerdb:rollback", "governance:rollback", "sigma:rollback"),
        log,
        "every sink must be rolled back — a skipped trailing sink is the σ-drift #35 shape");
  }

  /**
   * (−) Two failures: the first escapes, the rest ride along as suppressed — the same discipline
   * {@code applyBlock}'s reverse rewind already uses. Losing the second fault entirely would hide a
   * second corrupt sink behind the first.
   */
  @Test
  void asecondRollbackFailureIsAttachedAsSuppressedNotLost() {
    List<String> log = new ArrayList<>();
    RuntimeException first = new IllegalStateException("first");
    RuntimeException second = new IllegalStateException("second");
    CompositeBlockSink composite =
        new CompositeBlockSink(
            List.of(
                new RecordingSink("a", log, first, null, null),
                new RecordingSink("b", log, second, null, null),
                RecordingSink.plain("c", log)));

    RuntimeException thrown =
        assertThrows(RuntimeException.class, () -> composite.rollbackTo(ANCESTOR));

    assertSame(first, thrown);
    assertEquals(
        List.of(second),
        List.of(thrown.getSuppressed()),
        "the later fault must be attached, never swallowed");
    assertEquals(List.of("a:rollback", "b:rollback", "c:rollback"), log);
  }

  /**
   * (−) {@code beginReorgBatch} is the same shape: a throwing sink must not leave the batch
   * unopened on the sinks behind it (the one deferring sink, MempoolPrune, sits late in the chain —
   * an unopened batch there silently reverts it to per-block pruning, or worse, leaves an
   * accumulation the matching close never flushes).
   */
  @Test
  void aThrowingSinkMustNotSkipTheBatchOpenOfTheSinksBehindIt() {
    List<String> log = new ArrayList<>();
    RuntimeException boom = new IllegalStateException("begin failed");
    CompositeBlockSink composite =
        new CompositeBlockSink(
            List.of(
                new RecordingSink("a", log, null, boom, null),
                RecordingSink.plain("b", log),
                RecordingSink.plain("c", log)));

    assertSame(boom, assertThrows(RuntimeException.class, composite::beginReorgBatch));
    assertEquals(List.of("a:begin", "b:begin", "c:begin"), log);
  }

  /**
   * (−) {@code endReorgBatch} likewise: the coordinator's {@code finally} calls it once, and a
   * throw part-way leaves the trailing sinks' deferred work unflushed for good.
   */
  @Test
  void aThrowingSinkMustNotSkipTheBatchCloseOfTheSinksBehindIt() {
    List<String> log = new ArrayList<>();
    RuntimeException boom = new IllegalStateException("close failed");
    CompositeBlockSink composite =
        new CompositeBlockSink(
            List.of(
                RecordingSink.plain("a", log),
                new RecordingSink("b", log, null, null, boom),
                RecordingSink.plain("c", log)));

    assertSame(boom, assertThrows(RuntimeException.class, composite::endReorgBatch));
    assertEquals(List.of("a:end", "b:end", "c:end"), log);
  }

  /**
   * (+) The happy path is unchanged: every sink is called exactly once, in fan-out order, and
   * nothing is thrown.
   */
  @Test
  void theUnfailingFanOutIsUnchanged() {
    List<String> log = new ArrayList<>();
    CompositeBlockSink composite =
        new CompositeBlockSink(
            List.of(
                RecordingSink.plain("a", log),
                RecordingSink.plain("b", log),
                RecordingSink.plain("c", log)));

    composite.beginReorgBatch();
    composite.rollbackTo(ANCESTOR);
    composite.endReorgBatch();

    assertEquals(
        List.of(
            "a:begin",
            "b:begin",
            "c:begin",
            "a:rollback",
            "b:rollback",
            "c:rollback",
            "a:end",
            "b:end",
            "c:end"),
        log);
  }
}
