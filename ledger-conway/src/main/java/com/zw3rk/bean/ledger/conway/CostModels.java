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
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.StrictCborReader;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The deployed Plutus cost models from the protocol parameters: a map from Plutus language id
 * ({@code 0 = PlutusV1}, {@code 1 = PlutusV2}, {@code 2 = PlutusV3}, and from the Dijkstra era
 * {@code 3 = PlutusV4}) to that language's <b>flat, ordered</b> cost-parameter vector.
 *
 * <p>Conway CDDL: {@code cost_models = { ? 0 : [ 166* int ], ? 1 : [ 175* int ], ? 2 : [ 233* int ]
 * }}. The values are signed ints per the CDDL (non-negative in practice). The flat vector is mapped
 * to the named CEK-machine / builtin cost parameters via the canonical {@code ParamName} ordering
 * (per language version) — so bean can evaluate Plutus against the chain's <i>deployed,
 * per-protocol-version</i> cost model rather than a single hardcoded variant.
 *
 * <p>Immutable value type: each vector is defensively copied in (compact constructor) and out
 * ({@link #forLanguage}); {@link #byLanguage()} returns an unmodifiable map whose {@code long[]}
 * values must not be mutated. {@link #equals}/{@link #hashCode} are deep (content) comparisons.
 */
public record CostModels(Map<Integer, long[]> byLanguage) {

  /** Plutus language ids as they appear on the wire / in the cost_models map. */
  public static final int PLUTUS_V1 = 0;

  public static final int PLUTUS_V2 = 1;
  public static final int PLUTUS_V3 = 2;

  /**
   * PlutusV4, the fourth constructor of cardano-ledger's {@code Language} (a derived {@code Enum},
   * so its wire value is 3): {@code libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/
   * Language.hs:273-279} at {@code 505fa722}, the same at the pin {@code a8202cd7f3} ({@code
   * :273-279}) and in the relays' {@code cardano-ledger-conway-1.22.1.0} ({@code :225-231}). A
   * Dijkstra cost-model map carries it from the Conway to Dijkstra translation on ({@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/PParams.hs:616-626}); its vector is named and
   * shaped by PlutusV3's parameter names ({@code Plutus/CostModels.hs:266, :289}).
   */
  public static final int PLUTUS_V4 = 3;

  /** No deployed cost models (pre-Conway snapshots, or none present). */
  public static final CostModels EMPTY = new CostModels(Map.of());

  /** Defensively deep-copies the map and each cost vector. */
  public CostModels {
    Map<Integer, long[]> copy = new LinkedHashMap<>();
    for (Map.Entry<Integer, long[]> e : byLanguage.entrySet()) {
      copy.put(e.getKey(), e.getValue().clone());
    }
    byLanguage = Map.copyOf(copy);
  }

  /**
   * The flat cost vector for a Plutus language id ({@link #PLUTUS_V1}/{@link #PLUTUS_V2}/{@link
   * #PLUTUS_V3}), or empty if that language has no deployed cost model. Returns a copy.
   */
  public Optional<long[]> forLanguage(int language) {
    long[] v = byLanguage.get(language);
    return v == null ? Optional.empty() : Optional.of(v.clone());
  }

  /** Whether a cost-model vector is deployed for {@code language}, without cloning it. */
  public boolean containsLanguage(int language) {
    return byLanguage.containsKey(language);
  }

  public boolean isEmpty() {
    return byLanguage.isEmpty();
  }

  /**
   * Decode the Conway {@code cost_models} map {@code { language : [int...] }} at the reader's
   * cursor (values read as signed ints per the CDDL). Handles both definite- and
   * <b>indefinite</b>-length maps and inner arrays: the ledger-state encoder emits the per-language
   * cost vectors as indefinite-length arrays ({@code 0x9f … 0xff}), so a fixed-count read fails
   * with {@code NegativeArraySizeException} on real snapshots. See {@code Regression_*} test.
   */
  public static CostModels decode(CborReader r) {
    Map<Integer, long[]> m = new LinkedHashMap<>();
    long pairs = r.readMapHeader(); // -1 ⇒ indefinite
    if (pairs < 0) {
      while (!r.tryReadBreak()) {
        int lang = readLanguage(r);
        long[] vec = decodeIntVector(r);
        if (m.put(lang, vec) != null) {
          throw new CborException("duplicate language key in CostModels: " + lang);
        }
      }
    } else {
      for (long i = 0; i < pairs; i++) {
        int lang = readLanguage(r);
        long[] vec = decodeIntVector(r);
        if (m.put(lang, vec) != null) {
          throw new CborException("duplicate language key in CostModels: " + lang);
        }
      }
    }
    return new CostModels(m);
  }

  /**
   * The language key: a {@code Word8} upstream ({@code mkCostModelsLenient :: Map Word8 [Int64]},
   * cardano-ledger {@code a8202cd7f3} {@code Plutus/CostModels.hs:426}), unknown languages
   * retained. Checked before narrowing (D-REFTYPE): {@code (int) readUInt()} read {@code
   * 0x1_0000_0000} as PlutusV1.
   */
  private static int readLanguage(CborReader r) {
    return new StrictCborReader(r).readSmallTag(255);
  }

  /** Decode a (definite- or indefinite-length) array of signed ints into a {@code long[]}. */
  private static long[] decodeIntVector(CborReader r) {
    long len = r.readArrayHeader(); // -1 ⇒ indefinite
    if (len < 0) {
      long[] buf = new long[64];
      int n = 0;
      while (!r.tryReadBreak()) {
        if (n == buf.length) {
          buf = java.util.Arrays.copyOf(buf, buf.length * 2);
        }
        buf[n++] = r.readInt();
      }
      return java.util.Arrays.copyOf(buf, n);
    }
    // BEAN-AR-20260818-14: grow to fit the DATA, never to fit the header's claim. A 9-byte definite
    // array header could ask for 2^31 longs — a multi-GiB allocation demanded before a single
    // element is read, and `(int) len` wraps negative for counts >= 2^31
    // (NegativeArraySizeException
    // rather than a clean rejection). Only reachable from a corrupted or hostile snapshot file
    // today, because governance updates keep cost_models verbatim, but a length header is attacker
    // data wherever it comes from.
    //
    // No magic cap is needed: reading incrementally makes the allocation proportional to the bytes
    // actually present, and a header that overstates simply runs the reader out of input and throws
    // there. This is the same growth the indefinite-length branch above already uses.
    long[] costs = new long[(int) Math.min(len, 64)];
    int n = 0;
    for (long j = 0; j < len; j++) {
      if (n == costs.length) {
        costs = java.util.Arrays.copyOf(costs, Math.max(8, costs.length * 2));
      }
      costs[n++] = r.readInt();
    }
    return java.util.Arrays.copyOf(costs, n);
  }

  /**
   * Encode this value as the canonical Conway {@code cost_models} CBOR map.
   *
   * <p>Language keys are emitted in ascending order and vectors use definite-length arrays. Values
   * are signed integers as required by the ledger CDDL.
   */
  public byte[] encodeCbor() {
    CborWriter w = new CborWriter().writeMapHeader(byLanguage.size());
    for (int language : new java.util.TreeSet<>(byLanguage.keySet())) {
      w.writeUInt(language);
      long[] costs = byLanguage.get(language);
      w.writeArrayHeader(costs.length);
      for (long cost : costs) {
        w.writeInt(cost);
      }
    }
    return w.toByteArray();
  }

  /**
   * The {@code cost_models} a Conway or Dijkstra parameter change leaves behind: each language of
   * {@code update} over the languages {@code held}, and every language the update does not name
   * kept. This is {@code updateCostModels} (cardano-ledger {@code a8202cd7f3} {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:404-415}: {@code Map.union
   * modValid oldValid}, and {@code Map.union modUnk oldUnk} for the languages the node does not
   * know), which {@code conwayApplyPPUpdates} calls for this one field ({@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:1206-1210}). An Alonzo or Babbage update
   * replaces the whole map instead ({@code Core/PParams.hs:345-348}) and does not come here.
   *
   * <p>Both arguments and the result are the encoded map. A vector keeps the bytes it arrived with,
   * the held ones or the update's; the result is a definite-length map in ascending language order,
   * the order of {@link #encodeCbor}.
   *
   * @throws CborException when either argument is not a map keyed by a {@code Word8}
   */
  public static byte[] updateEncoded(byte[] held, byte[] update) {
    Map<Integer, byte[]> vectors = new TreeMap<>();
    readVectors(held, vectors);
    readVectors(update, vectors); // a language the update names replaces the held one
    CborWriter w = new CborWriter().writeMapHeader(vectors.size());
    vectors.forEach((language, vector) -> w.writeUInt(language).writeEncoded(vector));
    return w.toByteArray();
  }

  /** Put each language's vector, as its bytes, into {@code into}; a later entry replaces. */
  private static void readVectors(byte[] costModels, Map<Integer, byte[]> into) {
    CborReader r = new CborReader(MemorySegment.ofArray(costModels));
    long pairs = r.readMapHeader(); // -1 ⇒ indefinite
    for (long i = 0; pairs < 0 ? !r.tryReadBreak() : i < pairs; i++) {
      int language = readLanguage(r);
      into.put(language, CborSegments.bytes(r.readRawItem()));
    }
  }

  @Override
  public boolean equals(Object o) {
    if (this == o) {
      return true;
    }
    if (!(o instanceof CostModels other) || byLanguage.size() != other.byLanguage.size()) {
      return false;
    }
    for (Map.Entry<Integer, long[]> e : byLanguage.entrySet()) {
      long[] mine = e.getValue();
      long[] theirs = other.byLanguage.get(e.getKey());
      if (theirs == null || !Arrays.equals(mine, theirs)) {
        return false;
      }
    }
    return true;
  }

  @Override
  public int hashCode() {
    int h = 0;
    for (Map.Entry<Integer, long[]> e : byLanguage.entrySet()) {
      h += e.getKey() * 31 + Arrays.hashCode(e.getValue());
    }
    return h;
  }

  @Override
  public String toString() {
    StringBuilder sb = new StringBuilder("CostModels{");
    boolean first = true;
    for (Map.Entry<Integer, long[]> e : byLanguage.entrySet()) {
      if (!first) {
        sb.append(", ");
      }
      sb.append(e.getKey()).append("→[").append(e.getValue().length).append(" params]");
      first = false;
    }
    return sb.append('}').toString();
  }
}
