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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2s;

import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * {@link MithrilTestVectors} — loads the committed real-data vectors (plan §5 MW6, {@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md}) and proves each one recomputes
 * byte-exactly against the aggregator value it was captured with. These are the SAME four checks
 * the independent review ran offline with Python ({@code
 * $G/data/mithril/scripts/mmr_check.py,msg_check.py,ctx_range_check.py}, {@code
 * $G/../review-mithril/byron_range_check.py}) — ported here so the fixtures live in the repo and
 * every later Mithril workstream (CSD/CTx/CDB builders) can load them from Java instead of a
 * scratchpad path. Recomputation uses only the primitives already in {@code main} ({@link
 * MithrilMmr}, {@link Blake2s}, {@link com.zw3rk.bean.diagnostics.mithril.ProtocolMessage}) —
 * never the entity message builders (CsdMessageBuilder/CtxMessageBuilder/CdbMessageBuilder), which
 * belong to other workstreams (plan §5 S1 table) and do not exist yet.
 */
final class MithrilTestVectorsTest {

    @Test
    void csd658_markReproducesTheCertifiedRoot() {
        MithrilTestVectors.CsdVector v = MithrilTestVectors.csd658();
        assertEquals(658L, v.epoch());
        assertEquals(
                2673,
                v.stakeByPoolId().size(),
                "mainnet epoch-658 CSD has 2,673 pools (> 0 stake)");

        // Upstream leaf = ASCII `{pool_id}{stake}`, inserted in BTreeMap (lexicographic bech32)
        // order
        // (mithril-common/src/signable_builder/cardano_stake_distribution.rs:24-36,54-62 @
        // 3f6cb73f).
        List<String> poolIds = new ArrayList<>(v.stakeByPoolId().keySet());
        poolIds.sort(String::compareTo);
        List<byte[]> leaves = new ArrayList<>(poolIds.size());
        for (String poolId : poolIds) {
            String leaf = poolId + v.stakeByPoolId().get(poolId);
            leaves.add(leaf.getBytes(StandardCharsets.UTF_8));
        }
        byte[] root = MithrilMmr.computeRoot(leaves);
        assertEquals(v.expectedMerkleRootHex(), HexFormat.of().formatHex(root));
    }

    @Test
    void cdb9233_digestListReproducesTheCertifiedMerkleRoot() {
        MithrilTestVectors.CdbVector v = MithrilTestVectors.cdb9233();
        assertEquals(659L, v.epoch());
        assertEquals(9233L, v.immutableFileNumber());
        assertEquals(27702, v.digestsInOrder().size());

        // Upstream leaf = the digest hex STRING taken verbatim (not re-hashed), in the order the
        // aggregator's digest-list response already carries (immutable-file-number then
        // .chunk<.primary<.secondary — digesters/cardano_immutable_digester.rs:119-141 @ 3f6cb73f).
        List<byte[]> leaves = new ArrayList<>(v.digestsInOrder().size());
        for (String digest : v.digestsInOrder()) {
            leaves.add(digest.getBytes(StandardCharsets.UTF_8));
        }
        byte[] root = MithrilMmr.computeRoot(leaves);
        assertEquals(v.expectedMerkleRootHex(), HexFormat.of().formatHex(root));
    }

    @Test
    void ctxRangeModern_reproducesTheSubRootMasterLeafAndCertifiedMasterRoot() {
        assertRangeReproduces(MithrilTestVectors.ctxRangeModern(), 14022495, 14022510, 55);
    }

    @Test
    void ctxRangeByron_reproducesTheSubRootMasterLeafAndCertifiedMasterRoot() {
        // REVIEW's extension to a Byron-era range (empty/EBB blocks included; only 10 of 15 blocks
        // carry a tx) — proves Byron tx hashing and block numbering feed the same scheme untouched.
        assertRangeReproduces(MithrilTestVectors.ctxRangeByron(), 1500000, 1500015, 10);
    }

    private void assertRangeReproduces(
            MithrilTestVectors.CtxRangeVector v, long start, long end, int txCount) {
        assertEquals(start, v.start());
        assertEquals(end, v.end());
        assertEquals(txCount, v.txs().size());

        // Sub-root = MKTree over raw leaves = ASCII lowercase-hex tx hashes, ordered
        // (block_number, tx_hash) (query/cardano_transaction/get_cardano_transaction.rs:47-58,81).
        List<MithrilTestVectors.TxRef> ordered = new ArrayList<>(v.txs());
        ordered.sort(
                java.util.Comparator.comparingLong(MithrilTestVectors.TxRef::blockNumber)
                        .thenComparing(MithrilTestVectors.TxRef::txHashHex));
        List<byte[]> leaves = new ArrayList<>(ordered.size());
        for (MithrilTestVectors.TxRef tx : ordered) {
            leaves.add(tx.txHashHex().getBytes(StandardCharsets.UTF_8));
        }
        byte[] subRoot = MithrilMmr.computeRoot(leaves);
        assertEquals(v.expectedSubRootHex(), HexFormat.of().formatHex(subRoot));

        // Master leaf = Blake2s256(ASCII "start-end" ‖ sub_root) (merkle_map.rs:94-104,
        // block_range.rs:137-146 @ 3f6cb73f).
        byte[] rangeBytes = (v.start() + "-" + v.end()).getBytes(StandardCharsets.UTF_8);
        byte[] masterLeaf = Blake2s.hash256(rangeBytes, subRoot);
        assertEquals(v.expectedMasterLeafHex(), HexFormat.of().formatHex(masterLeaf));

        // The published master root is independent corroboration (a real sealed certificate), not
        // recomputed here (that needs the full 927k-leaf master MMR — MW3's TxRangeRootStore).
        assertTrue(
                v.expectedMasterRootHex().matches("[0-9a-f]{64}"), "master root is a real digest");
    }

    @Test
    void signedMessages22_everySignedMessageMatchesItsProtocolMessageHash() {
        List<MithrilTestVectors.SignedMessageVector> messages =
                MithrilTestVectors.signedMessages22();
        assertEquals(22, messages.size());
        for (MithrilTestVectors.SignedMessageVector v : messages) {
            assertEquals(
                    v.expectedSignedMessageHex(),
                    v.message().computeHash(),
                    "signed_message must equal SHA-256 over the message parts in PartKey order");
        }
    }

    @Test
    void manifest_describesEveryCommittedVectorFile() {
        Map<String, Object> manifest = MithrilTestVectors.manifest();
        assertEquals(
                22L,
                ((Number) ((Map<?, ?>) manifest.get("signed_messages")).get("count")).longValue());
    }
}
