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
package com.zw3rk.bean.network.protocols.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.blockfetch.FetchedBlockVerifier;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression: the {@code FRAMING=DEFINITE} fix (accept a definite-committed block whose wire tx-seq
 * is indefinite — block 67555) left the leios producer STILL stuck one block behind, now
 * VERIFY-failing an <b>INDEFINITE-committed</b> block (block 66035's class).
 *
 * <p><b>The mixed chain.</b> magic-164 is mixed-convention: bean forges
 * <em>definite</em>-committed blocks; the Haskell node forges <em>indefinite</em>-committed ones
 * (its {@code encodeSeq}/verbatim {@code MemoBytes} rule, threshold 23). A definite-only verify —
 * canonicalise the wire body to definite, then compare to the committed header hash — accepts
 * definite-committed blocks but <b>rejects</b> indefinite-committed ones: block 66035's header
 * commits {@code Blake2b256(indefinite/verbatim body)}, which a definite canonicalisation can never
 * reproduce (it yields {@code cbd45ee34d…}, one byte off).
 *
 * <p><b>The fix = ACCEPT-EITHER</b> — mirroring ouroboros-consensus {@code 93a137b61} (nfrisby's
 * {@code LeiosWibble}): the committed hash is valid iff it equals {@code Blake2b256} of EITHER the
 * <em>verbatim</em> received body OR the <em>definite-rewritten</em> body. Verbatim is tried first
 * (as the Haskell node's normal decode does); only a verbatim mismatch triggers the definite
 * rewrite-and-retry. This regression pins the accept side for the indefinite-committed class that
 * {@link Regression_dijkstra_nonseg_bodyhash_definite_txarray} (the definite-committed real block
 * 67555) does not cover.
 *
 * <p>The fixture is <b>synthetic</b> — a minimal but structurally real Dijkstra non-segregated
 * ranking block whose 10-field Praos header commits the <b>indefinite</b> body hash, so {@link
 * BlockView#decode}/{@link BlockHeader#decodeDijkstra} parse it and the production {@link
 * FetchedBlockVerifier} exercises the exact wedge site. We know the answer by construction (the
 * committed hash IS the verbatim hash), so no external oracle is needed.
 */
final class Regression_66035_dijkstra_nonseg_bodyhash_indefinite_committed {

  /** A synthetic "transaction": any opaque CBOR item (the codec never decodes a tx's interior). */
  private static byte[] fakeTx(int i) {
    return new CborWriter().writeArrayHeader(1).writeUInt(i).toByteArray();
  }

  private static List<byte[]> fakeTxs(int n) {
    List<byte[]> txs = new ArrayList<>(n);
    for (int i = 0; i < n; i++) {
      txs.add(fakeTx(i));
    }
    return txs;
  }

  /** A non-segregated {@code block_body} with the tx array INDEFINITE ({@code 0x9f … 0xff}). */
  private static byte[] indefiniteBody(List<byte[]> txs) {
    CborWriter w = new CborWriter().writeArrayHeader(4).writeNull().beginIndefiniteArray();
    for (byte[] tx : txs) {
      w.writeEncoded(tx);
    }
    return w.writeBreak().writeNull().writeNull().toByteArray();
  }

  /**
   * Assemble a minimal but structurally faithful Dijkstra (arm 8) non-segregated ranking block
   * {@code [8, [header, body]]} whose 10-field Praos {@code header_body} commits {@code
   * committedHash} in field 7 ({@code block_body_hash}). Only the fields a follower reads are
   * populated; the KES/VRF material is well-shaped filler ({@link BlockView} never verifies it).
   */
  private static byte[] dijkstraBlock(long slot, byte[] body, byte[] committedHash) {
    byte[] filler32 = new byte[32];
    byte[] headerBody =
        new CborWriter()
            .writeArrayHeader(10)
            .writeUInt(66035) // 0 block_number
            .writeUInt(slot) // 1 slot
            .writeNull() // 2 prev_hash (genesis-successor form — nil)
            .writeBytes(filler32) // 3 issuer cold vkey
            .writeBytes(filler32) // 4 vrf_vkey
            .writeArrayHeader(2)
            .writeBytes(new byte[64])
            .writeBytes(new byte[80]) // 5 vrf_cert = [output, proof]
            .writeUInt(body.length) // 6 block_body_size
            .writeBytes(committedHash) // 7 block_body_hash (the committed value)
            .writeArrayHeader(4)
            .writeBytes(filler32)
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(new byte[64]) // 8 operational_cert (sigma is 64 bytes)
            .writeArrayHeader(2)
            .writeUInt(12)
            .writeUInt(0) // 9 protocol_version (pv-12 Dijkstra)
            .toByteArray();
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeEncoded(headerBody)
            .writeBytes(new byte[448]) // body_signature (KES sig) — skipped
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(Era.DIJKSTRA.blockArm())
        .writeArrayHeader(2)
        .writeEncoded(header)
        .writeEncoded(body)
        .toByteArray();
  }

  /** An indefinite-committed block: the header commits the VERBATIM (indefinite) body hash. */
  private static byte[] block66035() {
    byte[] body = indefiniteBody(fakeTxs(330)); // > 23 so definite/indefinite framing differs
    return dijkstraBlock(1657000L, body, Blake2b.hash256(body));
  }

  /**
   * The synthetic fixture decodes as a non-segregated Dijkstra block committing the verbatim hash.
   */
  @Test
  void fixtureIsIndefiniteCommittedNonSegregatedDijkstra() {
    BlockView view = BlockView.decode(block66035());
    assertTrue(view.isNonSegregatedDijkstra(), "arm-8, single block_body element");
    byte[] wireBody = view.bodySegments().get(0);
    assertArrayEquals(
        Blake2b.hash256(wireBody),
        view.header().bodyHash(),
        "committed hash IS the verbatim (indefinite) body hash — 66035's class");
  }

  /**
   * The defect proof: the definite-only recomputation ({@link BlockView#computedBodyHash()}, which
   * canonicalises to definite) does NOT reproduce the indefinite-committed hash, so the old
   * definite-only verify would REJECT — this is why the {@code FRAMING=DEFINITE} bundle stayed
   * stuck at 66035.
   */
  @Test
  void definiteOnlyRecomputationDoesNotMatch() {
    BlockView view = BlockView.decode(block66035());
    assertFalse(
        Arrays.equals(view.computedBodyHash(), view.header().bodyHash()),
        "definite canonicalisation cannot reproduce an indefinite-committed hash");
  }

  /**
   * The FIX (accept-either): {@link BlockView#bodyHashMatches} accepts the indefinite-committed
   * block because the verbatim framing matches. RED on the definite-only code.
   */
  @Test
  void acceptEitherMatchesTheIndefiniteCommittedBlock() {
    BlockView view = BlockView.decode(block66035());
    assertTrue(
        view.bodyHashMatches(view.header().bodyHash()),
        "accept-either matches via the verbatim framing");
  }

  /**
   * The wedge site: the production block-fetch verifier now accepts the indefinite-committed block.
   */
  @Test
  void fetchedBlockVerifierAcceptsTheIndefiniteCommittedBlock() {
    byte[] raw = block66035();
    BlockHeader header = BlockView.decode(raw).header();
    Point point = Point.at(header.slot(), header.headerHash());
    assertDoesNotThrow(() -> FetchedBlockVerifier.verify(raw, header, point));
  }

  /**
   * Serve/store fidelity: an indefinite-committed body is preserved VERBATIM on the serve egress
   * (its verbatim framing already hashes to the header) — bean must NOT rewrite it to definite,
   * which would break the very block it just accepted.
   */
  @Test
  void serveEgressPreservesIndefiniteCommittedBodyVerbatim() {
    byte[] bare = BlockView.unwrapFetchedBlock(block66035());
    assertArrayEquals(
        bare,
        BlockView.canonicalBareBlock(bare),
        "an indefinite-committed block that already matches its header is served unchanged");
  }

  /**
   * Reject-invalid guard (do NOT over-accept): a body that hashes — under NEITHER framing — to the
   * committed header must still be rejected. Here the header commits a garbage hash.
   */
  @Test
  void genuinelyInvalidBodyIsStillRejected() {
    byte[] body = indefiniteBody(fakeTxs(330));
    byte[] wrongHash = new byte[32];
    Arrays.fill(wrongHash, (byte) 0xAB);
    byte[] raw = dijkstraBlock(1657000L, body, wrongHash);
    BlockHeader header = BlockView.decode(raw).header();
    Point point = Point.at(header.slot(), header.headerHash());
    assertThrows(
        ProtocolException.class,
        () -> FetchedBlockVerifier.verify(raw, header, point),
        "neither verbatim nor definite framing matches the committed hash — reject");
    assertFalse(
        BlockView.decode(raw).bodyHashMatches(header.bodyHash()),
        "accept-either does not over-accept a genuinely-wrong body");
  }
}
