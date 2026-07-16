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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborException;
import java.lang.foreign.MemorySegment;
import java.util.List;

/**
 * A <b>monitor-mode</b> strict-decode check for the Conway block body's four <em>parallel</em>
 * segments (review workstream B1 / CBOR-01). Unlike {@link StrictMintQuantityCheck} (a per-{@code
 * transaction_body} check) this is a <b>block-level</b> check: the property it observes is a
 * relationship <em>between</em> the segments, not within any one transaction. It is <em>not</em>
 * wired into any live accept/reject path — it runs <em>alongside</em> the lenient {@link
 * ConwayBlockBody#decode(List)} so a would-be reject can be measured against settled history
 * <b>before</b> a later phase ever flips it to enforce. Nothing here changes what bean admits or
 * diffuses today.
 *
 * <h2>The gap this observes</h2>
 *
 * The node re-pairs a block body from four parallel segments — {@code transaction_bodies}, {@code
 * transaction_witness_sets}, {@code auxiliary_data_set} and {@code invalid_transactions} — and its
 * decoder (cardano-ledger {@code Cardano.Ledger.Alonzo.TxSeq}, the {@code DecCBOR (Annotator (TxSeq
 * era))} instance, reused verbatim by Conway via {@code type TxSeq (ConwayEra c) = AlonzoTxSeq
 * (ConwayEra c)}) enforces three invariants over them:
 *
 * <ul>
 *   <li>{@code unless (b == w) $ fail "different number of transaction bodies (b) and witness sets
 *       (w)"} — the body and witness vectors must have <b>equal cardinality</b> (TxSeq.hs, the
 *       {@code b == w} guard);
 *   <li>{@code unless (all inRange (Map.keysSet m)) $ fail "Some Auxiliarydata index is not in the
 *       range: 0 .. (b-1)"} — every auxiliary-data index must be {@code ∈ [0, b)};
 *   <li>{@code unless (all inRange isValIdxs) $ fail "Some IsValid index is not in the range: 0 ..
 *       (b-1)"} — every invalid-transaction index must be {@code ∈ [0, b)},
 * </ul>
 *
 * where {@code inRange x = (0 <= x) && (x <= (b - 1))} and {@code b}/{@code w} are the body/witness
 * counts.
 *
 * <p>bean's lenient {@link ConwayBlockBody#decode(List, boolean)} does <b>none</b> of this: when the
 * witness vector is <em>shorter</em> than the body vector it silently <b>substitutes an empty
 * witness set</b> ({@code EMPTY_WITNESS_SET_BYTES}) for the missing tail, and a stray {@code
 * auxiliary_data_set} / {@code invalid_transactions} index past the last transaction is simply never
 * consulted (the per-transaction lookups {@code auxByIndex.get(i)} / {@code invalid.contains(i)}
 * only ever ask for {@code i ∈ [0, b)}). So a block the node would reject is <b>accepted by
 * bean</b> — the classic "accept-what-the-network-rejects" divergence. Because a node-rejected block
 * can never appear on settled history, this strict check must fire <b>zero</b> times over the
 * settled chain (any firing is a false-reject) while catching the malformed vector shapes on a
 * crafted block.
 *
 * <h2>Faithful navigation, one strict layer</h2>
 *
 * The check walks the four segments with the very same lenient {@link CborReader} the production
 * decoder uses (it accepts both definite- and indefinite-length arrays/maps, exactly as the node's
 * {@code cborg} decoder does — the strict property here is purely the cardinality/range, never the
 * length form), swapping in <em>only</em> the three node invariants: it counts the body and witness
 * arrays, and reads the auxiliary / invalid indices at their <em>full</em> signed range (no {@code
 * int} narrowing — a large index cannot alias a small in-range one). Every other byte is navigated
 * identically, so a body the lenient decoder accepts is navigated here without incident. That focus
 * is the template every B-check follows: a single strict domain layered on the lenient navigation,
 * so its zero-false-reject property can be soaked in isolation.
 */
public final class StrictBlockVectorCheck {

  private StrictBlockVectorCheck() {}

  /** Identifier used by the reject-differential harness when reporting a divergence. */
  public static final String ID = "B1-block-vector-cardinality";

  /**
   * Inspect a Conway block body's four parallel segments for the strict {@code AlonzoTxSeq}
   * cardinality / index-range grammar. Returns normally when the segments satisfy the node's three
   * invariants (agreeing with the lenient decoder). Throws {@link CborException} when they do not —
   * i.e. when the strict grammar would reject a block body the lenient path accepted. In monitor
   * mode the harness catches that throw and records it as a divergence; it is never propagated into
   * a live accept/reject decision.
   *
   * @param bodySegments the block-body segments as {@link ConwayBlockBody#decode(List)} takes them
   *     (segment 0 = {@code transaction_bodies}, 1 = {@code transaction_witness_sets}, 2 = {@code
   *     auxiliary_data_set}, 3 = {@code invalid_transactions}); the pre-Alonzo three-segment form
   *     (no {@code invalid_transactions}) is tolerated by only checking the segments present
   */
  public static void inspect(List<byte[]> bodySegments) {
    // TODO(B1): implement the AlonzoTxSeq cardinality + index-range invariants.
  }
}
