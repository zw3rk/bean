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
package com.zw3rk.bean.node.mithril;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.GZIPInputStream;

/**
 * Loader for the committed, real-data Mithril test vectors under {@code
 * node-app/src/test/resources/mithril/vectors/} (plan §5 MW6, {@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md}: "commit small real-data test vectors
 * ... with a loader"). Every value here was fetched read-only from the release-mainnet Mithril
 * aggregator and Koios on 2026-10-04 (upstream pin {@code 3f6cb73f491eb3195d}, aggregator 0.9.22) —
 * see each file's own {@code _provenance} object and {@link #manifest()}. This class only parses
 * the committed JSON; it never calls a network and it never recomputes a root (that is each
 * caller's job, against the primitives it owns — see {@code MithrilTestVectorsTest} for the
 * MW6-owned proof that these vectors reproduce their certified values with the primitives already
 * in {@code main}: {@link MithrilMmr}, {@link com.zw3rk.bean.crypto.Blake2s}, {@link
 * ProtocolMessage}).
 *
 * <p>Deliberately package-private: every Mithril test lives in {@code
 * com.zw3rk.bean.node.mithril} (test sources), so no wider visibility is needed, and future
 * workstreams' message-builder tests (CSD/CTx/CDB) can call these loaders directly instead of
 * reading the scratchpad path this vector set was captured from.
 */
final class MithrilTestVectors {

  private MithrilTestVectors() {}

  private static final String BASE = "/mithril/vectors/";

  private static byte[] resourceBytes(String name) {
    try (var in = MithrilTestVectors.class.getResourceAsStream(BASE + name)) {
      if (in == null) {
        throw new IOException("missing test vector resource: " + BASE + name);
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static byte[] gzipResourceBytes(String name) {
    try (var in = MithrilTestVectors.class.getResourceAsStream(BASE + name)) {
      if (in == null) {
        throw new IOException("missing test vector resource: " + BASE + name);
      }
      try (var gz = new GZIPInputStream(in)) {
        return gz.readAllBytes();
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static String resourceJson(String name) {
    return new String(resourceBytes(name), StandardCharsets.UTF_8);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> obj(Object o) {
    if (!(o instanceof Map<?, ?> m)) {
      throw new IllegalArgumentException("expected a JSON object, got " + o);
    }
    return (Map<String, Object>) m;
  }

  private static List<Object> arr(Object o) {
    if (!(o instanceof List<?> l)) {
      throw new IllegalArgumentException("expected a JSON array, got " + o);
    }
    return List.copyOf(l);
  }

  private static long longOf(Map<String, Object> o, String key) {
    Object v = o.get(key);
    if (!(v instanceof Long l)) {
      throw new IllegalArgumentException("expected an integral field \"" + key + "\", got " + v);
    }
    return l;
  }

  private static String stringOf(Map<String, Object> o, String key) {
    Object v = o.get(key);
    if (!(v instanceof String s)) {
      throw new IllegalArgumentException("expected a string field \"" + key + "\", got " + v);
    }
    return s;
  }

  private static double doubleOf(Map<String, Object> o, String key) {
    Object v = o.get(key);
    // GEN14-1: DiagnosticsJson.number() returns BigDecimal for fractional JSON numbers.
    if (v instanceof Number n) {
      return n.doubleValue();
    }
    throw new IllegalArgumentException("expected a numeric field \"" + key + "\", got " + v);
  }

  /** The loader's index — provenance and the expected value for every committed vector. */
  static Map<String, Object> manifest() {
    return obj(DiagnosticsJson.parse(resourceJson("manifest.json")));
  }

  /**
   * CSD epoch 658's {@code mark} snapshot (GET {@code /artifact/cardano-stake-distributions/658}):
   * 2,673 pools' stakes (bech32 pool id → lovelace, {@code > 0} filter already applied upstream),
   * and the root the real {@code CardanoStakeDistribution} certificate carries.
   */
  record CsdVector(long epoch, Map<String, Long> stakeByPoolId, String expectedMerkleRootHex) {}

  static CsdVector csd658() {
    Map<String, Object> root =
        obj(DiagnosticsJson.parse(resourceJson("csd-658-stake-distribution.json")));
    long epoch = longOf(root, "epoch");
    Map<String, Object> sd = obj(root.get("stake_distribution"));
    Map<String, Long> stakeByPoolId = new LinkedHashMap<>();
    for (Map.Entry<String, Object> e : sd.entrySet()) {
      if (!(e.getValue() instanceof Long stake)) {
        throw new IllegalArgumentException("non-integral stake for pool " + e.getKey());
      }
      stakeByPoolId.put(e.getKey(), stake);
    }
    Map<String, Object> csd = obj(manifest().get("csd"));
    return new CsdVector(epoch, stakeByPoolId, stringOf(csd, "expected_merkle_root_hex"));
  }

  /**
   * CDB beacon {@code (659, 9233)}'s digest list (GET {@code /artifact/cardano-database/digests}):
   * 27,702 {@code hex(SHA-256(file))} leaves — three per sealed immutable file number
   * (.chunk/.primary/.secondary), already in the aggregator's own {@code (number, path)} order —
   * and the root the real {@code CardanoDatabase} artifact carries.
   */
  record CdbVector(
      long epoch,
      long immutableFileNumber,
      List<String> digestsInOrder,
      String expectedMerkleRootHex) {}

  static CdbVector cdb9233() {
    Object parsed =
        DiagnosticsJson.parse(
            new String(gzipResourceBytes("cdb-9233-digests.json.gz"), StandardCharsets.UTF_8));
    List<Object> list = arr(parsed);
    List<String> digests = new ArrayList<>(list.size());
    for (Object o : list) {
      digests.add(stringOf(obj(o), "digest"));
    }
    Map<String, Object> artifact =
        obj(DiagnosticsJson.parse(resourceJson("cdb-9233-artifact.json")));
    Map<String, Object> beacon = obj(artifact.get("beacon"));
    return new CdbVector(
        longOf(beacon, "epoch"),
        longOf(beacon, "immutable_file_number"),
        List.copyOf(digests),
        stringOf(artifact, "merkle_root"));
  }

  /** One {@code (block_number, tx_hash)} pair — a CardanoTransactions tree leaf's source row. */
  record TxRef(long blockNumber, String txHashHex) {}

  /**
   * One CardanoTransactions block range: its tx set and the three published values a correct
   * implementation must reproduce — the range's sub-root, the master-tree leaf built from it, and
   * (as independent corroboration, from a real sealed certificate) the master root.
   */
  record CtxRangeVector(
      long start,
      long end,
      List<TxRef> txs,
      String expectedSubRootHex,
      String expectedMasterLeafHex,
      String expectedMasterRootHex) {}

  /**
   * Range {@code [14022495, 14022510)}, Conway era, 55 txs (GET {@code
   * /proof/cardano-transaction}).
   */
  static CtxRangeVector ctxRangeModern() {
    return ctxRange("ctx-range-modern-14022495-14022510.json");
  }

  /**
   * Range {@code [1500000, 1500015)}, Byron era (epoch 69), 10 txs — the independent review's
   * extension proving Byron tx hashing/block numbering feed the identical scheme.
   */
  static CtxRangeVector ctxRangeByron() {
    return ctxRange("ctx-range-byron-1500000-1500015.json");
  }

  private static CtxRangeVector ctxRange(String file) {
    Map<String, Object> root = obj(DiagnosticsJson.parse(resourceJson(file)));
    Map<String, Object> range = obj(root.get("range"));
    List<Object> rawTxs = arr(root.get("txs"));
    List<TxRef> txs = new ArrayList<>(rawTxs.size());
    for (Object o : rawTxs) {
      Map<String, Object> t = obj(o);
      txs.add(new TxRef(longOf(t, "block_number"), stringOf(t, "tx_hash")));
    }
    Map<String, Object> cert = obj(root.get("certificate"));
    return new CtxRangeVector(
        longOf(range, "start"),
        longOf(range, "end"),
        List.copyOf(txs),
        stringOf(root, "expected_sub_root_hex"),
        stringOf(root, "expected_master_leaf_hex"),
        stringOf(cert, "expected_master_root_hex"));
  }

  /**
   * One real certificate's {@code ProtocolMessage} and the {@code signed_message} it must hash to.
   */
  record SignedMessageVector(ProtocolMessage message, String expectedSignedMessageHex) {}

  /**
   * All 22 signed messages the independent review's {@code msg_check.py} verified: the 20 newest
   * {@code CardanoTransactions} certificates (GET {@code /certificates}) plus the CSD-658 and
   * CDB-9233 certificates (GET {@code /certificate/<hash>}) — every signed-entity kind bean must
   * eventually sign, each with its real {@code next_aggregate_verification_key} / {@code
   * next_protocol_parameters} seed parts.
   */
  static List<SignedMessageVector> signedMessages22() {
    Map<String, Object> root = obj(DiagnosticsJson.parse(resourceJson("signed-messages-22.json")));
    List<Object> rawMessages = arr(root.get("messages"));
    List<SignedMessageVector> out = new ArrayList<>(rawMessages.size());
    for (Object o : rawMessages) {
      Map<String, Object> m = obj(o);
      Map<String, Object> wrapped = new LinkedHashMap<>();
      wrapped.put("message_parts", m.get("message_parts"));
      ProtocolMessage message = ProtocolMessage.parse(wrapped);
      out.add(new SignedMessageVector(message, stringOf(m, "signed_message_hex")));
    }
    return List.copyOf(out);
  }

  /**
   * One real {@code GET /protocol-configuration/{epoch}} response (plan §3 M2's real-data anchor),
   * reduced to the {@link SignerAggregatorClient.ProtocolParams} {@link SeedPartsProvider} reads.
   */
  record ProtocolConfigurationVector(
      long epoch, SignerAggregatorClient.ProtocolParams protocolParameters) {}

  /**
   * The real {@code GET /protocol-configuration/{658,659,660}} responses (verbatim mainnet data,
   * fetched 2026-10-04, {@code protocol-configuration-658-659-660.json}) — M2's real-data anchor
   * (REVIEW follow-up): {@code k/m/phi_f} happen to be identical across all three epochs today, so
   * this alone cannot distinguish {@code protocol-configuration(E-1)} from {@code
   * protocol-configuration(E)} (the synthetic fake in {@code
   * Regression_mithril_seed_parts_use_protocol_configuration_e_minus_1} does that); it instead ties
   * {@link SeedPartsProvider#nextProtocolParametersHex}'s hash computation to
   * mainnet-cert-msd-659.json's real published {@code next_protocol_parameters} field — see this
   * resource's own {@code _provenance}.
   */
  static Map<Long, ProtocolConfigurationVector> protocolConfiguration658To660() {
    Map<String, Object> root =
        obj(DiagnosticsJson.parse(resourceJson("protocol-configuration-658-659-660.json")));
    Map<String, Object> byEpoch = obj(root.get("by_epoch"));
    Map<Long, ProtocolConfigurationVector> out = new LinkedHashMap<>();
    for (Map.Entry<String, Object> e : byEpoch.entrySet()) {
      long epoch = Long.parseLong(e.getKey());
      Map<String, Object> pp = obj(obj(e.getValue()).get("protocol_parameters"));
      out.put(
          epoch,
          new ProtocolConfigurationVector(
              epoch,
              new SignerAggregatorClient.ProtocolParams(
                  longOf(pp, "k"), longOf(pp, "m"), doubleOf(pp, "phi_f"))));
    }
    return Map.copyOf(out);
  }
}
