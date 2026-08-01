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
package com.zw3rk.bean.sentry.validator;

import com.zw3rk.bean.ledger.conway.api.LedgerDryRun;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.sentry.validator.CapturedTxFeed.CapturedTx;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The node cross-check oracle (ADR-0025, #76) — the dry-run validator's standing <b>accept-side
 * regression gate</b>. It replays <em>settled</em> blocks (blocks the network adopted = valid by
 * consensus) through the production {@link DryRunValidator}: every {@code is_valid} transaction
 * must {@code accept}. A {@code reject} on a settled, adopted tx is a <b>validator bug</b>, not a
 * finding — so the gate asserts {@code rejected == 0}.
 *
 * <p>It mirrors the node's own from-genesis replay, and per the project's "synthesize soaks"
 * principle is a reusable, CI-able artifact rather than a one-off live run: point it at the
 * ImmutableDB + a snapshot and it reproduces the gate at disk speed over arbitrarily many blocks.
 *
 * <p>The replay is <b>per-tx validate-then-apply</b>: each tx is validated against the state as it
 * stands (so an earlier tx's output is visible to a later tx through a bounded block-local
 * overlay), then the complete net block delta is applied once. Validation is read-only on the live
 * UTxO (the quarantine invariant).
 */
public final class OracleReplay {

  private OracleReplay() {}

  /** A settled tx that unexpectedly rejected — a validator bug to investigate. */
  public record Reject(String network, String txId, long slot, String reason) {}

  /**
   * The replay outcome: how many is_valid txs were validated, how many rejected, the first rejects.
   */
  public record Result(long validated, long rejected, List<Reject> rejects) {
    public boolean clean() {
      return rejected == 0;
    }
  }

  /**
   * Replay one block's transactions in order against the evolving {@code state}: validate each
   * {@code is_valid} tx (recording any reject), apply it, then advance the tip to {@code point}.
   */
  public static Result replayBlock(
      String network,
      LiveLedgerState state,
      DryRunValidator validator,
      List<LedgerIndexingProjection.IndexingView> transactions,
      LedgerStatePoint point,
      int maxRejects) {
    long validated = 0;
    long rejected = 0;
    List<Reject> rejects = new ArrayList<>();
    BlockOverlay overlay = new BlockOverlay(state);
    for (LedgerIndexingProjection.IndexingView indexing : transactions) {
      if (indexing.transaction().phase2Valid()) {
        String txId = HexFormat.of().formatHex(indexing.transaction().txId());
        DryRunValidator.Verdict v =
            validator.validate(
                new CapturedTx(network, txId, indexing.transaction().standaloneCbor()),
                state,
                overlay::resolve);
        validated++;
        if (v.result() == DryRunValidator.Result.REJECT) {
          rejected++;
          if (rejects.size() < maxRejects) {
            rejects.add(new Reject(network, txId, point.slot(), v.rejectReason()));
          }
        }
      }
      overlay.apply(indexing);
    }
    state.applyProjectedBlock(point, transactions);
    return new Result(validated, rejected, rejects);
  }

  /**
   * Replay a stream of raw settled blocks (non-Conway blocks are skipped). Accumulates the
   * per-block results; stops recording reject details at {@code maxRejects} (but keeps counting).
   */
  public static Result run(
      String network,
      LiveLedgerState state,
      DryRunValidator validator,
      Iterator<byte[]> rawBlocks,
      int maxRejects) {
    long validated = 0;
    long rejected = 0;
    List<Reject> rejects = new ArrayList<>();
    long sinceFlush = 0;
    while (rawBlocks.hasNext()) {
      BlockView view = BlockView.decode(rawBlocks.next());
      if (!view.isConway()) {
        continue;
      }
      List<LedgerIndexingProjection.IndexingView> transactions =
          LedgerIndexingProjection.fromBlockSegments(view.bodySegments());
      LedgerStatePoint point = new LedgerStatePoint(view.header().slot(), view.headerHash());
      Result r =
          replayBlock(network, state, validator, transactions, point, maxRejects - rejects.size());
      validated += r.validated();
      rejected += r.rejected();
      for (Reject rj : r.rejects()) {
        if (rejects.size() < maxRejects) {
          rejects.add(rj);
        }
      }
      // Settled replay never rolls back, so flush everything applied so far to keep the memtable
      // bounded over an epoch+ soak (the §2 gate replays many thousands of blocks).
      if (++sinceFlush >= FLUSH_EVERY) {
        state.flushSettled();
        sinceFlush = 0;
      }
    }
    return new Result(validated, rejected, rejects);
  }

  /** Blocks between settled-prefix flushes during a forward replay (bounds the memtable). */
  private static final int FLUSH_EVERY = 1000;

  /** Net block-local visibility layered over the immutable pre-block live state. */
  private static final class BlockOverlay {
    private final LiveLedgerState state;
    private final Map<LedgerDryRun.InputRef, Optional<byte[]>> changes = new LinkedHashMap<>();

    private BlockOverlay(LiveLedgerState state) {
      this.state = state;
    }

    private Optional<byte[]> resolve(LedgerDryRun.InputRef input) {
      Optional<byte[]> changed = changes.get(input);
      if (changed != null) {
        return changed.map(byte[]::clone);
      }
      return state.resolveRaw(input);
    }

    private void apply(LedgerIndexingProjection.IndexingView transaction) {
      for (LedgerIndexingProjection.Spend spent : transaction.effects().spends()) {
        changes.put(
            new LedgerDryRun.InputRef(spent.input().txId(), spent.input().index()),
            Optional.empty());
      }
      byte[] transactionId = transaction.transaction().txId();
      for (LedgerIndexingProjection.CreatedOutput created :
          transaction.effects().createdOutputs()) {
        byte[] exactCbor = created.output().exactCbor();
        if (exactCbor == null) {
          throw new IllegalArgumentException("Conway created output has no exact TxOut CBOR");
        }
        changes.put(
            new LedgerDryRun.InputRef(transactionId, created.index()), Optional.of(exactCbor));
      }
    }
  }
}
