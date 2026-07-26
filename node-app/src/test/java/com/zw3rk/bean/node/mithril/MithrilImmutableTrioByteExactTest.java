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

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * THE S2 acceptance gate ({@code lode/research/mithril/REVIEW.md} §3.3): reconstruct a cardano-node
 * {@code ImmutableDB} chunk trio from block bytes alone and assert it is <b>byte-for-byte</b> the
 * real {@code .chunk}/{@code .primary}/{@code .secondary} a cardano-node wrote. The fixture is a
 * <b>real</b> preview chunk ({@code 27201}, a Conway/Praos chunk) vendored from a real preview
 * ImmutableDB into {@code src/test/resources/mithril/immutable/}.
 *
 * <p>Because the reconstruction takes only the block bodies (bean's own settled {@code StoredBlock}
 * form) and decodes slot + identity hash via bean's independent {@link BlockView} — <em>not</em> the
 * index files it is reproducing — a byte-exact match proves the whole Praos-path framing at once:
 * the {@code .chunk} concatenation, the 56-byte {@code .secondary} entry layout (blockOffset,
 * headerOffset=3, headerSize, IEEE CRC-32, 32-byte Blake2b headerHash, blockOrEBB slot; all
 * big-endian), and the {@code .primary} version byte + {@code backfill}ed {@code u32be} offsets.
 *
 * <p>Residual (marked, not faked): this is a Conway chunk with no EBB. The Byron/EBB relative-slot-0
 * layout is pinned by a hand-computed known-answer in {@link ImmutableFileReconstructorTest}; a
 * <b>real Byron+EBB trio</b> (a mainnet/preprod {@code 00000} chunk) is still needed for byte-exact
 * confidence on real Byron block header nesting — see that test's Javadoc for the exact fixture.
 */
final class MithrilImmutableTrioByteExactTest {

  // Preview ImmutableDB chunk size = Byron genesis 10*k = 4320 (k=432), canContainEbb = true.
  private static final ImmutableChunkInfo PREVIEW = new ImmutableChunkInfo(4_320, true);
  private static final long CHUNK_NO = 27201;

  // SHA-256 goldens of the vendored real files (independent of reconstruction) — the per-file
  // digests a Mithril CardanoDatabase leaf is built from.
  private static final String CHUNK_SHA256 =
      "7e6ce3212cae5722bc289fa84763a621d08011d72be2020baded5f1ba3fdf958";
  private static final String PRIMARY_SHA256 =
      "9af173da09f7fea59d78e4814cd04e751e8ea6e125e4786d08cb366dbbd3d0db";
  private static final String SECONDARY_SHA256 =
      "1a0f388f6635134a7f17be980ea655ae00d1207d75cc9083db3ad24d42d4f54e";

  private static byte[] resource(String name) throws Exception {
    try (InputStream in =
        MithrilImmutableTrioByteExactTest.class.getResourceAsStream(
            "/mithril/immutable/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource: mithril/immutable/" + name);
      }
      return in.readAllBytes();
    }
  }

  /** Rebuild the reconstruction input from the real chunk's block bytes (bean's own decode path). */
  private static List<ImmutableBlock> blocksFromRealChunk(byte[] chunk) {
    List<ImmutableBlock> blocks = new ArrayList<>();
    for (ImmutableChunk.Block b : ImmutableChunk.blocks(chunk)) {
      byte[] body = b.raw(); // the verbatim [eraIdx, eraBlock] item — bean's StoredBlock.body form
      BlockView view = BlockView.decode(body);
      long slot = view.header().slot(); // decoded independently of the index we are reproducing
      byte[] headerHash = Blake2b.hash256(view.headerCbor()); // the block identity = .secondary hash
      blocks.add(new ImmutableBlock(slot, false, 0, headerHash, body));
    }
    return blocks;
  }

  @Test
  void reconstructsRealPreviewTrioByteForByte() throws Exception {
    byte[] realChunk = resource("27201.chunk");
    byte[] realPrimary = resource("27201.primary");
    byte[] realSecondary = resource("27201.secondary");

    List<ImmutableBlock> blocks = blocksFromRealChunk(realChunk);

    // The 27201 trio is the OPEN tip chunk (its primary is not backfilled to the 4320-slot chunk
    // size — 156 offsets, not 4322), so reconstruct it unsealed.
    ImmutableFileReconstructor.Trio trio =
        ImmutableFileReconstructor.reconstruct(blocks, PREVIEW, false);

    assertBytesEqual("27201.chunk", realChunk, trio.chunk());
    assertBytesEqual("27201.secondary", realSecondary, trio.secondary());
    assertBytesEqual("27201.primary", realPrimary, trio.primary());
  }

  @Test
  void reconstructedFileDigestsMatchGoldens() throws Exception {
    byte[] realChunk = resource("27201.chunk");
    List<ImmutableBlock> blocks = blocksFromRealChunk(realChunk);
    ImmutableFileReconstructor.Trio trio =
        ImmutableFileReconstructor.reconstruct(blocks, PREVIEW, false);

    assertEquals(CHUNK_SHA256, sha256Hex(trio.chunk()), "reconstructed .chunk digest");
    assertEquals(PRIMARY_SHA256, sha256Hex(trio.primary()), "reconstructed .primary digest");
    assertEquals(SECONDARY_SHA256, sha256Hex(trio.secondary()), "reconstructed .secondary digest");
  }

  @Test
  void chunkNumberContainingTheBlocksIs27201() throws Exception {
    // The chunk geometry places every block in file 27201 (the vendored file name), a cross-check
    // that ImmutableChunkInfo's per-network chunk size is the ImmutableDB chunk size (4320), not the
    // preview epoch length (86400).
    for (ImmutableBlock b : blocksFromRealChunk(resource("27201.chunk"))) {
      assertEquals(CHUNK_NO, b.chunkNo(PREVIEW), "block slot " + b.slot() + " chunk");
    }
  }

  private static void assertBytesEqual(String what, byte[] expected, byte[] actual) {
    HexFormat hex = HexFormat.of();
    // Compare lengths first for a readable failure, then full byte equality via hex (so a mismatch
    // prints the exact diverging bytes rather than an opaque array-equals failure).
    assertEquals(expected.length, actual.length, what + " length");
    assertEquals(hex.formatHex(expected), hex.formatHex(actual), what + " bytes");
  }

  private static String sha256Hex(byte[] data) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data));
  }
}
