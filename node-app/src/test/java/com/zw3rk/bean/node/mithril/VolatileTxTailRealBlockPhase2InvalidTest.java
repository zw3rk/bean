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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.InputStream;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * <b>Supervisor round 2 fix (REVIEW L3's own ask, not the hand-built block {@link
 * VolatileTxTailTest#decodeBlockSourceIncludesPhase2InvalidTransactionHashes} covers).</b> REVIEW
 * L3 ({@code lode/research/mithril/2026-10-04-full-signer-plan-review.md:226-229}) asks for "a
 * regression with a real invalid tx (from bean's own store) and a {@code
 * /proof/cardano-transaction} spot check for it". This test decodes a <b>real, byte-exact-verified
 * mainnet block</b> through {@link VolatileTxTail#decodeBlockSource} — not a synthetic one — and
 * asserts both of its real phase-2-invalid transaction hashes survive.
 *
 * <h2>Provenance</h2>
 *
 * <ul>
 *   <li><b>Block.</b> Mainnet block <b>12,760,446</b> (epoch 600, slot 173840672, header hash
 *       {@code 3703bef4e488bfe328c52f9143e8eeab0ba7b2813e0442d7fe89a391e3bd233a}). Its raw CBOR
 *       bytes ({@code mainnet-block-12760446-phase2-invalid.cbor}, this class's {@code
 *       mithril/ctx-real-data} test resource) were extracted byte-for-byte from the real mainnet
 *       ImmutableDB chunk {@code 08048.chunk}, fetched read-only 2026-10-04 from the public Mithril
 *       CDN ({@code
 *       https://storage.googleapis.com/cdn.aggregator.release-mainnet.api.mithril.network/cardano-database/immutable/08048.tar.zst}),
 *       and verified SHA-256-exact against the digest {@code
 *       2090a1a131c0411993fb5ea326c369c92f92d584754df357f4bb402d9b258e19} published in {@code
 *       mainnet-cdb-digests-latest.json} (the same CardanoDatabase artifact {@code
 *       cdb-real-immutable-09231-09233/PROVENANCE.txt} already used for MW5). The 40,068-byte slice
 *       was located by decoding every block in the chunk and matching block number 12,760,446.
 *   <li><b>Phase-2-invalid transactions.</b> Block 12,760,446 has 29 transactions; bean's own
 *       {@link com.zw3rk.bean.consensus.runtime.ConwayShapedBody#of} + {@code
 *       BlockTransaction#valid()} marks index 0 ({@code
 *       70d5c807f53a677fc129bffe283720744ddf595917759933ab3b5a43b77a55c8}) and index 2 ({@code
 *       7b5c24a33d588a311fc883d507714ccbc1ba504f670d7eff709224bad3d668a3}) phase-2-invalid. This
 *       was independently cross-checked two ways before trusting it: (1) Koios's public, documented
 *       {@code block_tx_cbor}/{@code tx_cbor} endpoint field {@code valid_contract} ("Whether
 *       contract is valid (or if there is no contract)", {@code koiosapi.yaml} schema {@code
 *       tx_cbor}) reports {@code false} for both of the same two hashes; (2) decoding the same raw
 *       transaction bytes Koios returned through bean's own standalone-envelope decoder ({@link
 *       ConwayTx#decodeTransaction}, which reads the wire tuple's own {@code is_valid} bool
 *       directly, with no dependence on Koios's field) agrees: {@code valid()==false}.
 *   <li><b>Aggregator spot check (REVIEW L3's second ask).</b> {@code GET
 *       /proof/cardano-transaction?transaction_hashes=70d5c8...,7b5c24...} against the public
 *       mainnet aggregator, fetched read-only 2026-10-04, returned both hashes under {@code
 *       certified_transactions} (certificate {@code
 *       13e5ac75c32015e9e42dd1f0703191ae42a1017298f8c8640d6c5069d23a0c50}, {@code
 *       non_certified_transactions} empty) — saved at {@code
 *       $G/data/mithril/mainnet-proof-ctx-invalidtx-block12760446.json}. Mithril signs over a
 *       phase-2-invalid transaction's hash exactly as it signs over a valid one (REVIEW L3's whole
 *       point), and this is a real, independently-certified example of that.
 * </ul>
 */
final class VolatileTxTailRealBlockPhase2InvalidTest {

  private static final String REAL_INVALID_TX_1 =
      "70d5c807f53a677fc129bffe283720744ddf595917759933ab3b5a43b77a55c8";
  private static final String REAL_INVALID_TX_2 =
      "7b5c24a33d588a311fc883d507714ccbc1ba504f670d7eff709224bad3d668a3";

  private static byte[] loadRealBlock() throws IOException {
    String resource = "/mithril/ctx-real-data/mainnet-block-12760446-phase2-invalid.cbor";
    try (InputStream in =
        VolatileTxTailRealBlockPhase2InvalidTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IOException("test resource not found: " + resource);
      }
      return in.readAllBytes();
    }
  }

  private static ImmutableDb.StoredBlock asStoredBlock(byte[] raw) {
    BlockView view = BlockView.decode(raw);
    BlockHeader header = view.header();
    return new ImmutableDb.StoredBlock(
        header.blockNo(), header.slot(), view.headerHash(), view.headerCbor(), raw);
  }

  @Test
  void decodeBlockSourceIncludesBothRealPhase2InvalidTransactionHashesFromARealMainnetBlock()
      throws IOException {
    byte[] raw = loadRealBlock();
    ImmutableDb.StoredBlock stored = asStoredBlock(raw);

    // Sanity: this really is the block the provenance above names.
    assertEquals(12_760_446L, stored.blockNo());
    assertEquals(173_840_672L, stored.slotNo());

    BlockSource decoded = VolatileTxTail.decodeBlockSource(stored);

    assertEquals(29, decoded.txHashes().size(), "the real block carries exactly 29 transactions");
    HexFormat hex = HexFormat.of();
    List<String> hashesHex = decoded.txHashes().stream().map(hex::formatHex).toList();
    assertTrue(
        hashesHex.contains(REAL_INVALID_TX_1),
        "a real phase-2-invalid tx's hash must be present (REVIEW L3)");
    assertTrue(
        hashesHex.contains(REAL_INVALID_TX_2),
        "the block's second real phase-2-invalid tx's hash must also be present");

    // Cross-check (supervisor round 3): decode the same raw block directly through
    // ConwayShapedBody -- independently of VolatileTxTail.decodeBlockSource -- and confirm that
    // bean's own decoder marks exactly transactions 0 and 2 phase-2-invalid, and that those two
    // transactions' own ids (via ConwayTx.txId on their body bytes) are the two hashes above. This
    // proves the included hashes really do belong to invalid transactions in bean's own model,
    // rather than merely re-counting the same two constants against decoded.txHashes() (the
    // original version of this check did not establish that, and so proved nothing beyond the
    // `contains` assertions above it).
    List<ConwayBlockBody.BlockTransaction> transactions =
        ConwayShapedBody.of(BlockView.decode(raw)).transactions();
    assertEquals(29, transactions.size());
    assertFalse(transactions.get(0).valid(), "transaction 0 must be phase-2-invalid");
    assertFalse(transactions.get(2).valid(), "transaction 2 must be phase-2-invalid");
    assertEquals(
        REAL_INVALID_TX_1,
        hex.formatHex(ConwayTx.txId(transactions.get(0).bodyBytes())),
        "transaction 0's own id must be the first real phase-2-invalid hash");
    assertEquals(
        REAL_INVALID_TX_2,
        hex.formatHex(ConwayTx.txId(transactions.get(2).bodyBytes())),
        "transaction 2's own id must be the second real phase-2-invalid hash");
    long invalidCount = transactions.stream().filter(bt -> !bt.valid()).count();
    assertEquals(2, invalidCount, "exactly two transactions in this block are phase-2-invalid");
  }
}
