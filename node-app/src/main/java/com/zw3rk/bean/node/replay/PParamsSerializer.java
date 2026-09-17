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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.PParamsScalars;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Serialize the from-genesis-derived {@link PParamsState} to the Conway 31-field positional pparams
 * CBOR array (P3b of #47/#51) — the form {@code enactForEpoch} reads (thresholds by index, applying
 * ParameterChange deltas) and the external operator tool diffs against the oracle.
 *
 * <p>The derived state tracks the <b>scalar</b> gov surface; the <b>non-scalar</b> fields (cost
 * models, execution prices/units, voting thresholds, coinsPerUtxoByte, the ref-script cost) come
 * from a valid base array ({@link ConwayProtocolParams}). We overlay the derived scalars + protocol
 * version onto the base by their array index (the same indices {@link PParamsScalars} decodes), so
 * the serialized array carries bean's from-genesis scalars with a valid threshold/cost-model
 * surround. (Threshold refinement — the per-network conway-genesis voting thresholds — is layered
 * later; the defaults are valid for RATIFY and the cert compares the scalar surface.)
 *
 * <p><b>QUARANTINE — off the production path (Bean Hardening Plan T11, finding F3).</b> Nothing
 * reachable from {@code FullNodeMain} calls this class; it is driven by {@link GenesisStakingReplay}, itself driven only by {@code main()} drivers. Its output is
 * a seed encoding for those drivers — a <b>harness result, not consensus evidence</b>: the node never consults it to
 * accept, reject, forge or serve anything, and a divergence here cannot by itself corrupt node
 * state.
 *
 * <p>Keep it that way. This package is a <em>second</em> implementation of ledger semantics that
 * has to track Conway/Dijkstra rule changes by hand, in the module with no ledger test depth, so
 * wiring it into a follow or resume path puts a shadow ledger on the consensus path — the exact
 * hazard F3 names. If a production path needs this rule, take it from {@code ledger-conway} (or
 * {@code ledger-dijkstra}) instead of reaching in here.
 */
public final class PParamsSerializer {

  /** Each tracked scalar's index in the Conway pparams positional array ({@link PParamsScalars}). */
  private static final Map<String, Integer> KEY_INDEX =
      Map.ofEntries(
          Map.entry("txFeePerByte", 0),
          Map.entry("txFeeFixed", 1),
          Map.entry("maxBlockBodySize", 2),
          Map.entry("maxTxSize", 3),
          Map.entry("maxBlockHeaderSize", 4),
          Map.entry("stakeAddressDeposit", 5),
          Map.entry("stakePoolDeposit", 6),
          Map.entry("minPoolCost", 13),
          Map.entry("maxValueSize", 19),
          Map.entry("collateralPercentage", 20),
          Map.entry("maxCollateralInputs", 21),
          Map.entry("committeeMinSize", 24),
          Map.entry("committeeMaxTermLength", 25),
          Map.entry("govActionLifetime", 26),
          Map.entry("govActionDeposit", 27),
          Map.entry("dRepDeposit", 28),
          Map.entry("dRepActivity", 29));

  private static final int PROTOCOL_VERSION_INDEX = 12;

  private PParamsSerializer() {}

  /** Serialize onto the built-in deployed-Conway base ({@link ConwayProtocolParams}). */
  public static byte[] toConwayArray(PParamsState state) {
    return toConwayArray(state, ConwayProtocolParams.pparams());
  }

  /** Overlay the derived scalars + protocol version onto {@code baseArray}, by array index. */
  public static byte[] toConwayArray(PParamsState state, byte[] baseArray) {
    List<byte[]> elements = decodeElements(baseArray);
    state
        .scalars()
        .forEach(
            (key, value) -> {
              Integer index = KEY_INDEX.get(key);
              if (index != null && index < elements.size()) {
                elements.set(index, new CborWriter().writeUInt(value).toByteArray());
              }
            });
    elements.set(
        PROTOCOL_VERSION_INDEX,
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(state.protocolMajor())
            .writeUInt(state.protocolMinor())
            .toByteArray());

    CborWriter w = new CborWriter().writeArrayHeader(elements.size());
    for (byte[] element : elements) {
      w.writeEncoded(element);
    }
    return w.toByteArray();
  }

  /** Split a positional CBOR array into its raw element bytes (cf. {@code Enact}). */
  private static List<byte[]> decodeElements(byte[] array) {
    CborReader r = new CborReader(MemorySegment.ofArray(array));
    long n = r.readArrayHeader();
    List<byte[]> elements = new ArrayList<>((int) n);
    for (long i = 0; i < n; i++) {
      elements.add(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    }
    return elements;
  }
}
