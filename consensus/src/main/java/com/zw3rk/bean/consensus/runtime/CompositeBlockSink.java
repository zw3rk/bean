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
package com.zw3rk.bean.consensus.runtime;

import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A {@link BlockSink} that fans out to multiple sinks so the live UTxO (SnapshotUtxo) and the
 * mmap-backed LedgerDb can both receive each block.
 */
public final class CompositeBlockSink implements BlockSink {

  private final List<BlockSink> sinks;

  public CompositeBlockSink(List<BlockSink> sinks) {
    this.sinks = List.copyOf(sinks);
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    // A1/STATE-01: fan the block out ATOMICALLY. If a later sink throws after earlier ones already
    // committed this block, rewind the sinks that applied it back to the parent, so the composite
    // leaves NO partial state (a decode/sink throw must be all-or-nothing). The multi-peer
    // ReorgCoordinator path already rolls both stores back; the single-peer composite did not.
    //
    // The parent is the point the sinks sit at before this block — they advance in lockstep, and at
    // least the UTxO sink exposes it via appliedPoint(). Absent (all-stateless / unseeded sinks) ⇒
    // there is no prior state to corrupt; NodeFollower's ledger.rollbackTo(parent) is the backstop.
    PreDecodedBlock pre = predecodeOrNull(point, rawBlock, List.of());
    if (pre != null) {
      applyAtomically(s -> s.applyDecoded(pre));
      return;
    }
    applyAtomically(s -> s.applyBlock(point, rawBlock));
  }

  /**
   * K-COMPOSITE3: fan the <b>3-arg</b> apply out as a 3-arg apply. Without this override {@link
   * BlockSink#applyBlock(LedgerPoint, byte[], List)}'s default routed to the 2-arg here, and the
   * composite then fanned THAT out — so every child saw the ranking block alone and the Endorser
   * Block's transaction bodies were dropped at the wrapper (the {@code from-genesis-utxo-eb-gap}
   * defect the 3-arg exists to close). The other two decorators ({@code AdoptionSinkCoordinator},
   * {@code LeiosAnnouncementBlockSink}) already forward it.
   */
  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
    PreDecodedBlock pre = predecodeOrNull(point, rawBlock, endorserBlockTxBodies);
    if (pre != null) {
      applyAtomically(s -> s.applyDecoded(pre));
      return;
    }
    applyAtomically(s -> s.applyBlock(point, rawBlock, endorserBlockTxBodies));
  }

  private PreDecodedBlock predecodeOrNull(
      LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
    if (sinks.size() <= 1 || rawBlock == null || rawBlock.length == 0) {
      return null;
    }
    try {
      BlockView view = BlockView.decode(rawBlock);
      ConwayBlockBody body =
          (view.isConway() || view.isDijkstra()) ? ConwayShapedBody.of(view) : null;
      Map<UtxoKey, UtxoLookup> diff =
          body != null ? UtxoBlockDiff.of(body, endorserBlockTxBodies) : null;
      return new PreDecodedBlock(point, rawBlock, endorserBlockTxBodies, true, view, body, diff);
    } catch (RuntimeException decodeFailed) {
      return null;
    }
  }

  /**
   * K-COMPOSITE3: fan the <b>certified</b> apply out as a certified apply. {@link
   * BlockSink#applyCertifiedBlock} states the rule this override satisfies: "a decorator that
   * forwards {@link BlockSink#applyBlock(LedgerPoint, byte[], List)} must forward this too, or the
   * authority is silently downgraded to a local one at the wrapper." Downgraded, {@code
   * LedgerStateTracker}'s ENFORCE posture could refuse a closure a network quorum has certified,
   * and the follower crash/reconnect-loops on the same CertRB for ever.
   */
  @Override
  public void applyCertifiedBlock(
      LedgerPoint point, byte[] rawBlock, List<byte[]> certifiedClosure) {
    applyAtomically(s -> s.applyCertifiedBlock(point, rawBlock, certifiedClosure));
  }

  /**
   * A1/STATE-01: run {@code apply} against every sink in fan-out order, and on a throw rewind the
   * sinks that already committed back to the parent — in reverse order, including the sink that
   * threw (its own apply may have partially mutated); {@code rollbackTo(parent)} is idempotent for
   * a sink already at or behind the parent. A compensation failure is attached as suppressed so it
   * can never mask the original fault.
   *
   * <p>The parent is the point the sinks sit at before this block — they advance in lockstep, and
   * at least the UTxO sink exposes it via {@link #appliedPoint()}. Absent (all-stateless / unseeded
   * sinks) ⇒ there is no prior state to corrupt.
   */
  private void applyAtomically(java.util.function.Consumer<BlockSink> apply) {
    LedgerPoint parent = appliedPoint().orElse(null);
    int applied = 0;
    try {
      for (; applied < sinks.size(); applied++) {
        apply.accept(sinks.get(applied));
      }
    } catch (RuntimeException | Error e) {
      if (parent != null) {
        for (int i = applied; i >= 0; i--) {
          try {
            sinks.get(i).rollbackTo(parent);
          } catch (RuntimeException | Error suppressed) {
            e.addSuppressed(suppressed);
          }
        }
      }
      throw e;
    }
  }

  /**
   * Fan a <b>precomputed</b> block out to every sink (fast-restart parallel replay, part 3) with
   * the same all-or-nothing atomicity as {@link #applyBlock}: if a later sink throws after earlier
   * ones committed, rewind the applied sinks to the parent so the composite leaves no partial
   * state. Each child consumes the shared decode via its own {@link BlockSink#applyDecoded} (the
   * heavy folds) or re-decodes via the default — either way the per-sink result is identical to
   * {@link #applyBlock}.
   */
  @Override
  public void applyDecoded(PreDecodedBlock pre) {
    applyAtomically(s -> s.applyDecoded(pre));
  }

  /**
   * F-SINKROLL: roll every child back, then report. A <b>compensating</b> fan-out must not abort
   * part-way — {@code ReorgCoordinator}'s apply-failure path calls this BEFORE {@code
   * rollChainBackOrFail}, so a throw from sink <i>i</i> used to skip sinks <i>i+1…n</i> and leave
   * the chain store rolled back to the ancestor while the trailing sinks — the {@code
   * LedgerStateTracker} is applied LAST — stayed on the abandoned branch. The next adoption then
   * computes its ancestor from the chain store and gap-skips those sinks through their own
   * per-point idempotency guard: the silent σ-drift (#35) the comments above defend against.
   *
   * <p>No production sink throws from {@code rollbackTo} today; an mmap/IO {@code
   * UncheckedIOException} from the UTxO overlay, or a future sink, re-arms it. Same try / {@code
   * addSuppressed} / continue discipline as {@link #applyBlock}'s reverse rewind.
   */
  @Override
  public void rollbackTo(LedgerPoint point) {
    fanOutContained(s -> s.rollbackTo(point));
  }

  /**
   * E21: open every child's adoption scope in fan-out order and close them in reverse order. A
   * child whose scope fails to open closes the ones already open before the fault escapes; a child
   * whose scope fails to close does not stop the rest (the first fault is rethrown with the others
   * suppressed).
   */
  @Override
  public AdoptionScope adoptionScope() {
    java.util.ArrayList<AdoptionScope> open = new java.util.ArrayList<>(sinks.size());
    try {
      for (BlockSink s : sinks) {
        open.add(s.adoptionScope());
      }
    } catch (RuntimeException | Error e) {
      closeReverse(open, e);
      throw e;
    }
    return () -> closeReverse(open, null);
  }

  private static void closeReverse(java.util.List<AdoptionScope> open, Throwable first) {
    Throwable fault = first;
    for (int i = open.size() - 1; i >= 0; i--) {
      try {
        open.get(i).close();
      } catch (RuntimeException | Error e) {
        if (fault == null) {
          fault = e;
        } else {
          fault.addSuppressed(e);
        }
      }
    }
    if (first == null && fault != null) {
      switch (fault) {
        case Error e -> throw e;
        default -> throw (RuntimeException) fault;
      }
    }
  }

  /**
   * Fix A: fan the batch-open out to every child so a deferring sink (MempoolPrune) can accumulate.
   * Contained (F-SINKROLL): a throwing child must not leave the batch unopened on the sinks behind
   * it — the one deferring sink sits late in the chain, and an unopened batch there either reverts
   * it to per-block pruning or leaves an accumulation the matching close never flushes.
   */
  @Override
  public void beginReorgBatch() {
    fanOutContained(BlockSink::beginReorgBatch);
  }

  /**
   * Fix A: fan the batch-close/flush out to every child, in fan-out order. Contained (F-SINKROLL):
   * the coordinator's {@code finally} calls this once, so a throw part-way would leave the trailing
   * sinks' deferred work unflushed for good.
   */
  @Override
  public void endReorgBatch() {
    fanOutContained(BlockSink::endReorgBatch);
  }

  /**
   * Run {@code call} against <b>every</b> sink, in fan-out order, then rethrow the first fault with
   * the rest attached as suppressed (F-SINKROLL). For the compensating operations only: a caller
   * that needs all-or-nothing forward semantics uses {@link #applyBlock}'s reverse rewind instead.
   * The fault still escapes, so {@code ReorgCoordinator} keeps rolling the chain store back and
   * rethrowing — what changes is that no sink is silently skipped on the way.
   */
  private void fanOutContained(java.util.function.Consumer<BlockSink> call) {
    Throwable first = null;
    for (BlockSink s : sinks) {
      try {
        call.accept(s);
      } catch (RuntimeException | Error e) {
        if (first == null) {
          first = e;
        } else {
          first.addSuppressed(e);
        }
      }
    }
    switch (first) {
      case null -> {}
      case Error e -> throw e;
      default -> throw (RuntimeException) first;
    }
  }

  /**
   * The most-behind sink that tracks a point (earliest slot). Re-following from there re-applies
   * the in-between blocks to every behind sink (application is idempotent), so no sink is left with
   * a gap; stateless sinks (empty) impose no constraint. In normal operation all stateful sinks
   * advance in lockstep — {@link #applyBlock} fans each block to every sink before the next — so
   * this is simply the live overlay point.
   */
  @Override
  public Optional<LedgerPoint> appliedPoint() {
    LedgerPoint earliest = null;
    for (BlockSink s : sinks) {
      LedgerPoint p = s.appliedPoint().orElse(null);
      if (p != null && (earliest == null || p.slot() < earliest.slot())) {
        earliest = p;
      }
    }
    return Optional.ofNullable(earliest);
  }

  /**
   * Fan the realign out to every sink, so each one ahead of {@code resumePoint} rewinds and the
   * re-followed window is re-applied to all of them (#74). Returns {@code true} if <em>any</em>
   * sink had to rewind (was ahead of the durable chain-store tip) — so the follow loop logs that a
   * gapped view was healed. Evaluated for every sink (no short-circuit), so a single rewinding sink
   * does not mask the others' realign.
   */
  @Override
  public boolean realignTo(LedgerPoint resumePoint) {
    boolean rewound = false;
    for (BlockSink s : sinks) {
      rewound |= s.realignTo(resumePoint);
    }
    return rewound;
  }
}
