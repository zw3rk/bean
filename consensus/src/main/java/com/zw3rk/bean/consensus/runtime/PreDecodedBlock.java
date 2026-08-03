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

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.util.List;
import java.util.Map;

/**
 * A block whose <b>pure, per-block decode</b> has already been computed off the serial fold thread
 * — the carrier of the fast-restart parallel replay pipeline
 * (lode/research/consensus/fast-restart-rca.md part 3). The boot-time settled-chain replay folds a
 * contiguous, already-validated local chain through the composed core sink one block at a time,
 * single-threaded — and the dominant cost of that fold-only pass is the <em>pure,
 * independent-per-block</em> work: CBOR-decoding the block + its transaction bodies and computing
 * the {@code Blake2b-256} tx ids (done redundantly across the composite's sinks). That work is
 * embarrassingly parallel across blocks, so the pipeline computes it on a bounded worker pool
 * across a look-ahead batch and hands the results here; the sinks then apply the batch <b>serially,
 * in chain order</b> ({@link BlockSink#applyDecoded}), so the resulting UTxO / σ / η state is
 * <b>byte-identical</b> to the serial fold — only the decode is lifted off the critical path.
 *
 * <p><b>Shared, read-only arrays.</b> {@link #rawBlock} and the {@code Present} values inside
 * {@link #utxoDiff} reference the block's bytes verbatim (not copied) — exactly as the rest of the
 * UTxO path does ({@link com.zw3rk.bean.consensus.utxo.UtxoBlockDiff}, {@link
 * com.zw3rk.bean.storage.LedgerHandle}). Treat them as immutable; never mutate them. The
 * decode functions ({@link BlockView#decode}, {@link ConwayShapedBody#of}, {@link
 * com.zw3rk.bean.consensus.utxo.UtxoBlockDiff#of}) are pure and allocate fresh objects per
 * block — no shared mutable state — so computing this on many threads is safe, and the pool's join
 * establishes a happens-before to the serial apply.
 *
 * <p><b>{@link #decoded} — the fall-back gate.</b> {@code true} iff the parallel precompute
 * completed cleanly. When it is {@code false} (a decode threw on the worker, or the caller chose
 * not to precompute), {@link BlockSink#applyDecoded} re-decodes from {@link #rawBlock} via the
 * ordinary {@link BlockSink#applyBlock}, reproducing the serial path's exact error handling. When
 * {@code true}, a {@code null} {@link #body} / {@link #utxoDiff} is a genuine era no-op (a
 * pre-Conway / unknown-era block the UTxO fold skips), <em>not</em> a "re-decode" signal — the two
 * are kept distinct so a legitimately empty fold is never confused with a precompute miss.
 *
 * @param point the block's chain point (slot + header hash), as the sink's idempotency guard keys
 *     off
 * @param rawBlock the bare {@code cardanoBlock} arm the sink would otherwise decode (shared,
 *     read-only)
 * @param endorserBlockTxBodies the Leios EB tx bodies to fold after the RB's own. EMPTY is not a
 *     claim that the block has none: the disk replay cannot resolve a certified EB's closure at
 *     decode time (the txs live in the {@code ebTxStore} sidecar keyed by announce slot and EB hash,
 *     not in the block body), so it always passes an empty list and leaves resolution to the fold
 *     seam. A sink that gates the certified-EB fold must therefore treat an empty list on a
 *     Leios-relevant block as "unresolved", not as "none" — see {@code
 *     EbFoldingBlockSink.applyDecoded}.
 * @param decoded whether the parallel precompute succeeded (else the sink re-decodes {@link
 *     #rawBlock})
 * @param view the shared block decode ({@link BlockView#decode}); {@code null} when {@code
 *     !decoded}
 * @param body {@code ConwayShapedBody.of(view)} for a Conway/Dijkstra block, else {@code null} (a
 *     genuine era no-op when {@code decoded}); the σ tracker folds this
 * @param utxoDiff {@code UtxoBlockDiff.of(body, endorserBlockTxBodies)} for a Conway/Dijkstra
 *     block, else {@code null}; the UTxO sinks apply this as one immutable overlay layer
 */
public record PreDecodedBlock(
    LedgerPoint point,
    byte[] rawBlock,
    List<byte[]> endorserBlockTxBodies,
    boolean decoded,
    BlockView view,
    ConwayBlockBody body,
    Map<UtxoKey, UtxoLookup> utxoDiff) {

  /**
   * A carrier for a block the precompute could not (or chose not to) decode — sinks re-decode it.
   */
  public static PreDecodedBlock reDecode(
      LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
    return new PreDecodedBlock(point, rawBlock, endorserBlockTxBodies, false, null, null, null);
  }
}
