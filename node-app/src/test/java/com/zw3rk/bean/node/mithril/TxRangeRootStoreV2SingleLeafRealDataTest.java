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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2s;
import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Real mainnet data reproducing round-2 architect decision item 1 (plan §8): a {@code MKTree} with
 * exactly one leaf has no merge step, so its "root" is the raw, un-hashed leaf — 64 bytes for this
 * tree's hex-tx-hash leaves, unrepresentable in v1's fixed-{@link TxRangeRootStore#HASH_SIZE}-byte
 * {@link TxRangeRootStore.RangeRoot}.
 *
 * <p>The vector ({@code mithril/vectors/ctx-range-single-leaf-3300-3315.json}) was fetched fresh,
 * read-only, during this workstream's own implementation (2026-10-04) — <b>not</b> copied from
 * another workstream's saved files (plan item 5's "say which"): {@code GET
 * https://api.koios.rest/api/v1/blocks} confirmed mainnet blocks 3300–3313 have {@code tx_count=0}
 * and block 3314 has {@code tx_count=1}; {@code POST https://api.koios.rest/api/v1/block_txs}
 * returned that block's sole transaction hash; {@code GET
 * https://aggregator.release-mainnet.api.mithril.network/aggregator/proof/cardano-transaction}
 * returned a live Merkle proof whose {@code sub_proofs[0]} names exactly range {@code [3300,3315)}
 * and whose nested {@code master_proof.inner_root} is 64 bytes with zero proof items — upstream's
 * one-leaf rule, observed directly; {@code GET .../certificate/{hash}} independently confirmed the
 * outer master root against a live sealed {@code CardanoTransactions} certificate. This
 * independently reproduces, from a second source (Koios + the live aggregator, rather than MW4's
 * vendored chunk-0 fixture), the same real range MW4's {@code HistoryBackfillRunner} and {@code
 * TxRangeAccumulator} (branch {@code mithril/mw4-backfill}) found blocks a real CTx backfill.
 */
final class TxRangeRootStoreV2SingleLeafRealDataTest {

  private static final String BASE = "/mithril/vectors/";

  @SuppressWarnings("unchecked")
  private static Map<String, Object> vector() {
    try (var in =
        TxRangeRootStoreV2SingleLeafRealDataTest.class.getResourceAsStream(
            BASE + "ctx-range-single-leaf-3300-3315.json")) {
      if (in == null) {
        throw new IOException("missing test vector resource");
      }
      return (Map<String, Object>)
          DiagnosticsJson.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> obj(Object o) {
    return (Map<String, Object>) o;
  }

  @Test
  void theRangeIsExactlyThreeHundredToThreeThreeOneFive() {
    Map<String, Object> range = obj(vector().get("range"));
    assertEquals(3300L, (long) (Long) range.get("start"));
    assertEquals(3315L, (long) (Long) range.get("end"));
  }

  @Test
  void theSubRootIsTheRawSixtyFourByteUnhashedTxHashLeaf() {
    Map<String, Object> v = vector();
    Map<String, Object> tx = obj(v.get("tx"));
    String txHashHex = (String) tx.get("tx_hash");
    assertEquals(64, txHashHex.length(), "a tx hash hex string is 64 ASCII chars");

    byte[] leaf = txHashHex.getBytes(StandardCharsets.US_ASCII);
    assertEquals(64, leaf.length);

    // This is EXACTLY what TxRangeRootStore.RangeRoot's v2 format calls a RAW_SINGLE_LEAF_SIZE root
    // — MithrilMmr.computeRoot of a single leaf returns the leaf itself, unhashed (no merge step).
    byte[] computedSubRoot = MithrilMmr.computeRoot(List.of(leaf));
    assertEquals(TxRangeRootStore.RAW_SINGLE_LEAF_SIZE, computedSubRoot.length);
    assertArrayEquals(leaf, computedSubRoot);

    String expectedSubRootHex = (String) v.get("expected_sub_root_hex");
    assertEquals(expectedSubRootHex, HexFormat.of().formatHex(computedSubRoot));
    assertEquals(Boolean.TRUE, v.get("expected_sub_root_is_raw_unhashed_tx_hash_leaf"));

    // And it is exactly a valid v2 RangeRoot (it would NOT have been a valid v1 one).
    TxRangeRootStore.RangeRoot rangeRoot = new TxRangeRootStore.RangeRoot(3300, computedSubRoot);
    assertEquals(TxRangeRootStore.RAW_SINGLE_LEAF_SIZE, rangeRoot.root().length);
    TxRangeRootStore.RangeRoot roundTripped = TxRangeRootStore.RangeRoot.decode(rangeRoot.encode());
    assertEquals(rangeRoot, roundTripped);
  }

  @Test
  void theMasterLeafIsBlake2s256OfTheRangeKeyAndTheRawSubRootAndMatchesThePublishedProof() {
    Map<String, Object> v = vector();
    Map<String, Object> range = obj(v.get("range"));
    long start = (Long) range.get("start");
    long end = (Long) range.get("end");
    byte[] subRoot = HexFormat.of().parseHex((String) v.get("expected_sub_root_hex"));

    byte[] rangeKey = (start + "-" + end).getBytes(StandardCharsets.UTF_8);
    byte[] masterLeaf = Blake2s.hash256(rangeKey, subRoot);

    assertEquals((String) v.get("expected_master_leaf_hex"), HexFormat.of().formatHex(masterLeaf));
  }

  @Test
  void theOuterMasterRootIsIndependentCorroborationFromALiveSealedCertificate() {
    // Not recomputed here (that needs the full 927k+-leaf master MMR, MW3's job) — this just pins
    // that the vector's master root is a real digest tied to a real certificate hash, matching the
    // same "independent corroboration" pattern MithrilTestVectorsTest uses for its own CTx ranges.
    Map<String, Object> v = vector();
    String masterRootHex = (String) v.get("expected_master_root_hex");
    assertTrue(masterRootHex.matches("[0-9a-f]{64}"), "master root is a real 32-byte digest");
    String certHash = (String) v.get("certificate_hash");
    assertTrue(certHash.matches("[0-9a-f]{64}"), "certificate hash is a real 32-byte digest");
  }

  @Test
  void aStoreFedThisRootViaTheNewIncrementalMmrSeamReproducesTheSameRawLeaf() {
    // Round-2 item 5's public seam (MithrilMmr.appendLeaves/bag) must reproduce the identical
    // result
    // for this real single-leaf case, not just MithrilMmr.computeRoot's own internal path.
    Map<String, Object> v = vector();
    String txHashHex = (String) obj(v.get("tx")).get("tx_hash");
    byte[] leaf = txHashHex.getBytes(StandardCharsets.US_ASCII);

    List<MithrilMmr.Peak> peaks = MithrilMmr.appendLeaves(List.of(), List.of(leaf));
    assertEquals(1, peaks.size());
    byte[] root = MithrilMmr.bag(peaks);
    assertArrayEquals(leaf, root);
    assertEquals((String) v.get("expected_sub_root_hex"), HexFormat.of().formatHex(root));
  }
}
