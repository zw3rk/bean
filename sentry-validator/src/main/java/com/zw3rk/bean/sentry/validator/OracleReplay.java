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

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.sentry.validator.CapturedTxFeed.CapturedTx;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.Iterator;
import java.util.List;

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
 * stands (so an earlier tx's output is visible to a later tx in the same block — {@link
 * LiveLedgerState#applyTx} runs between txs), then applied; the tip advances once per block.
 * Validation is read-only on the live UTxO (the quarantine invariant); only {@link
 * LiveLedgerState#applyTx} mutates it.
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
      List<ConwayBlockBody.BlockTransaction> txs,
      LedgerPoint point,
      int maxRejects) {
    long validated = 0;
    long rejected = 0;
    List<Reject> rejects = new ArrayList<>();
    for (ConwayBlockBody.BlockTransaction bt : txs) {
      if (bt.valid()) {
        String txId = HexFormat.of().formatHex(ConwayTx.txId(bt.bodyBytes()));
        ConwayTx.DecodedTransaction decoded =
            new ConwayTx.DecodedTransaction(
                bt.tx(), bt.witnessSet(), bt.bodyBytes(), bt.witnessBytes(), bt.auxBytes(), true);
        DryRunValidator.Verdict v =
            validator.validate(new CapturedTx(network, txId, decoded), state);
        validated++;
        if (v.result() == DryRunValidator.Result.REJECT) {
          rejected++;
          if (rejects.size() < maxRejects) {
            rejects.add(new Reject(network, txId, point.slot(), v.rejectReason()));
          }
        }
      }
      state.applyTx(bt.bodyBytes(), bt.valid(), point.slot());
    }
    state.advanceTip(point);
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
      ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
      LedgerPoint point = new LedgerPoint(view.header().slot(), view.headerHash());
      Result r =
          replayBlock(
              network, state, validator, body.transactions(), point, maxRejects - rejects.size());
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
        state.flushSettled(point.slot());
        sinceFlush = 0;
      }
    }
    return new Result(validated, rejected, rejects);
  }

  /** Blocks between settled-prefix flushes during a forward replay (bounds the memtable). */
  private static final int FLUSH_EVERY = 1000;
}
