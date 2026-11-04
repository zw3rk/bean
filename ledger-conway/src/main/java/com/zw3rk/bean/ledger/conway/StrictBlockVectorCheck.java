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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import java.lang.foreign.MemorySegment;
import java.util.List;

/**
 * A strict-decode check for the Conway block body's four <em>parallel</em>
 * segments (review workstream B1 / CBOR-01). Unlike {@link StrictMintQuantityCheck} (a per-{@code
 * transaction_body} check) this is a <b>block-level</b> check: the property it observes is a
 * relationship <em>between</em> the segments, not within any one transaction. The
 * reject-differential harness runs it in monitor mode; {@link StrictWireValidation} composes this
 * exact check at live follow only behind its explicit default-off owner gate.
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
   * mode the harness records that throw; the default-off {@link StrictWireValidation} gate may
   * propagate it when explicitly enabled.
   *
   * @param bodySegments the block-body segments as {@link ConwayBlockBody#decode(List)} takes them
   *     (segment 0 = {@code transaction_bodies}, 1 = {@code transaction_witness_sets}, 2 = {@code
   *     auxiliary_data_set}, 3 = {@code invalid_transactions}); the pre-Alonzo three-segment form
   *     (no {@code invalid_transactions}) is tolerated by only checking the segments present
   */
  public static void inspect(List<byte[]> bodySegments) {
    inspect(bodySegments, ConwayBlockBody.CONWAY_DECODER_VERSION);
  }

  /**
   * As {@link #inspect(List)}, each transaction part read to where the node's decoder at {@code
   * decoderVersion} ends it (WS75, TxPartGrammar): a structural skip misplaces a part holding a
   * record framed header-first ({@code 9f ff f1 … fk}, valid below version 12).
   */
  public static void inspect(List<byte[]> bodySegments, int decoderVersion) {
    // Defence in depth: a block view carries four segments; never index an empty or short list.
    if (bodySegments.size() < 2) {
      throw new CborException(
          "block body has " + bodySegments.size() + " segments; need bodies and witness sets");
    }
    // b == length transaction_bodies, w == length transaction_witness_sets (TxSeq.hs: `let b =
    // length bodies ... w = length ws`). Both segments are their own self-delimited CBOR array.
    long b = countArrayElements(bodySegments.get(0), TxPartGrammar.Part.BODY, decoderVersion);
    long w =
        countArrayElements(bodySegments.get(1), TxPartGrammar.Part.WITNESS_SET, decoderVersion);

    // `unless (b == w) $ fail "different number of transaction bodies ... and witness sets ..."`.
    // bean's lenient decoder instead pads the shorter witness vector with empty witness sets.
    if (b != w) {
      throw new CborException(
          "different number of transaction bodies (" + b + ") and witness sets (" + w + ")");
    }

    // `unless (all inRange (Map.keysSet m)) $ fail "Some Auxiliarydata index is not in the range
    // ..."` — every auxiliary_data_set key must be in [0, b). The pre-Alonzo three-segment body
    // has no aux/invalid segments, so only check the segments that are present.
    if (bodySegments.size() > 2) {
      checkMapKeysInRange(bodySegments.get(2), b, "Auxiliarydata", decoderVersion);
    }

    // `unless (all inRange isValIdxs) $ fail "Some IsValid index is not in the range ..."` — every
    // invalid_transactions index must be in [0, b).
    if (bodySegments.size() > 3) {
      checkArrayIndicesInRange(bodySegments.get(3), b, "IsValid");
    }
  }

  /**
   * Count the elements of a self-delimited CBOR array segment. Accepts both the definite- and
   * indefinite-length forms (as the node's {@code cborg} {@code Seq}/list decoder does) — the strict
   * property observed here is the cardinality, never the length encoding — so a definite header is
   * taken as the count directly and an indefinite array is walked to its break.
   */
  private static long countArrayElements(
      byte[] arraySegment, TxPartGrammar.Part part, int decoderVersion) {
    CborReader r = new CborReader(MemorySegment.ofArray(arraySegment));
    long n = r.readArrayHeader();
    if (n >= 0) {
      return n; // definite-length: the header is the element count
    }
    long count = 0; // indefinite-length: walk to the break, counting each element
    while (!r.tryReadBreak()) {
      TxPartGrammar.read(r, part, decoderVersion);
      count++;
    }
    return count;
  }

  /**
   * Assert every key of the {@code auxiliary_data_set} map ({@code {index => auxiliary_data}}) is in
   * {@code [0, bodyCount)}. The index is read at its <em>full</em> signed range (the node's {@code
   * Map Int _} key type), so a large or negative index is caught rather than narrowed to an {@code
   * int} that could alias a small in-range value.
   */
  private static void checkMapKeysInRange(
      byte[] mapSegment, long bodyCount, String what, int decoderVersion) {
    CborReader r = new CborReader(MemorySegment.ofArray(mapSegment));
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      requireInRange(r.readInt(), bodyCount, what);
      // the auxiliary_data value is navigated (as the node frames it) but not domain-checked here
      TxPartGrammar.read(r, TxPartGrammar.Part.AUXILIARY_DATA, decoderVersion);
    }
  }

  /**
   * Assert every element of the {@code invalid_transactions} array (a list of {@code
   * transaction_index}) is in {@code [0, bodyCount)} and strictly increasing, reading each index at
   * its full signed range (the node's {@code [Int]} passed to {@code alignedValidFlags}, which
   * requires {@code x >= prev + 1}).
   */
  private static void checkArrayIndicesInRange(byte[] arraySegment, long bodyCount, String what) {
    CborReader r = new CborReader(MemorySegment.ofArray(arraySegment));
    long n = r.readArrayHeader();
    boolean indefinite = n < 0;
    long prev = -1;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      long index = r.readInt();
      requireInRange(index, bodyCount, what);
      if (index <= prev) {
        throw new CborException(
            "Some " + what + " index (" + index + ") is not strictly increasing after " + prev);
      }
      prev = index;
    }
  }

  /** The node's {@code inRange x = (0 <= x) && (x <= (b - 1))}, i.e. {@code x ∈ [0, bodyCount)}. */
  private static void requireInRange(long index, long bodyCount, String what) {
    if (index < 0 || index >= bodyCount) {
      throw new CborException(
          "Some " + what + " index (" + index + ") is not in the range: 0 .. " + (bodyCount - 1));
    }
  }
}
