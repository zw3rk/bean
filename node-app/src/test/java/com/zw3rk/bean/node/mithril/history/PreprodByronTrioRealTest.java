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
package com.zw3rk.bean.node.mithril.history;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.FileImmutableDigestCache;
import com.zw3rk.bean.node.mithril.ImmutableBlock;
import com.zw3rk.bean.node.mithril.ImmutableChunkInfo;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import com.zw3rk.bean.node.mithril.TxRangeRootStoreFile;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The always-on, byte-exact Byron trio check (plan section 8 item 9, OQ-1a) over the committed real
 * preprod chunk {@code mithril/byron/00000.chunk} (7,837 bytes: the genesis EBB and ten main
 * blocks). The expected digests below are of the REAL {@code 00000.primary}/{@code .secondary}
 * files the Mithril CDN serves for preprod (re-hashed 2026-10-05), not of anything this code built,
 * so a decoder that mis-reads the EBB flag or a wrong genesis link cannot pass.
 */
final class PreprodByronTrioRealTest {

  private static final ImmutableChunkInfo PREPROD = ImmutableChunkInfo.forNetwork("preprod");
  private static final int PREPROD_MAGIC = 1;

  /** preprod {@code ByronGenesisHash} (cardano-node configuration/cardano/preprod-config.json). */
  private static final String PREPROD_GENESIS_HEX =
      "d4b8de7a11d929a323373cbab6c1a9bdc931beffff11db111cf9d57356ee1937";

  private static final String CHUNK_SHA =
      "836a1ba1c349e99dbaa470029dd5cd7260013084759bc5f8df4bcbbd18c7250b";
  private static final String PRIMARY_SHA =
      "c9f5fdd0130909b44faabc6d5b052aa2434ba879fe50bbcd17d169701841f917";
  private static final String SECONDARY_SHA =
      "78712484b1036062ec5f9a571ffdb1fb9fbe96588aecf7bf662d198f5d490dfb";

  private static byte[] chunk() throws IOException {
    return HistoryFixtures.resource("byron/00000.chunk");
  }

  private static byte[] genesis() {
    return HexFormat.of().parseHex(PREPROD_GENESIS_HEX);
  }

  private static ImmutableFileReconstructor.Trio rebuild(List<DecodedBlock> blocks) {
    List<ImmutableBlock> sealed = new ArrayList<>();
    for (DecodedBlock b : blocks) {
      sealed.add(b.toImmutableBlock());
    }
    return ImmutableFileReconstructor.reconstruct(sealed, PREPROD, true);
  }

  @Test
  void theCommittedChunkIsTheRealOne() throws Exception {
    assertEquals(CHUNK_SHA, SyntheticChunkSource.sha256Hex(chunk()));
  }

  @Test
  void theEbbDecodesAndLinksToThePreprodGenesisHash() throws Exception {
    List<DecodedBlock> blocks = HistoryFixtures.decode(chunk(), PREPROD);
    assertEquals(11, blocks.size());
    assertTrue(blocks.get(0).isEbb(), "block 0 is the epoch-boundary block");
    assertEquals(0, blocks.get(0).eraTag());
    assertArrayEquals(genesis(), blocks.get(0).prevHash());
    for (int i = 0; i < blocks.size(); i++) {
      assertEquals(i, blocks.get(i).blockNo(), "blockNo at " + i);
      assertEquals(i == 0 ? 0 : 1, blocks.get(i).eraTag(), "Byron EBB is era index 0, main is 1");
      if (i > 0) {
        assertFalse(blocks.get(i).isEbb(), "block " + i + " is a main block");
        assertArrayEquals(blocks.get(i - 1).hash(), blocks.get(i).prevHash(), "link at " + i);
      }
    }
  }

  @Test
  void theReconstructedTrioHasTheDigestsOfTheRealFiles() throws Exception {
    ImmutableFileReconstructor.Trio rebuilt = rebuild(HistoryFixtures.decode(chunk(), PREPROD));
    assertEquals(CHUNK_SHA, SyntheticChunkSource.sha256Hex(rebuilt.chunk()));
    assertEquals(PRIMARY_SHA, SyntheticChunkSource.sha256Hex(rebuilt.primary()));
    assertEquals(SECONDARY_SHA, SyntheticChunkSource.sha256Hex(rebuilt.secondary()));
  }

  /**
   * The runner end to end: the "download" serves the committed real chunk with the reconstruction
   * as its index files, and the certified digest list holds the three REAL digests, so the runner's
   * digest check and its OQ-1a comparison are byte-exact proofs against the real files.
   */
  @Test
  void theRunnerAcceptsTheRealChunkAgainstTheRealDigestsAndTheGenesisLink(@TempDir Path work)
      throws Exception {
    ImmutableFileReconstructor.Trio rebuilt = rebuild(HistoryFixtures.decode(chunk(), PREPROD));
    ImmutableChunkSource source =
        n -> {
          if (n != 0) {
            throw new IOException("only chunk 0");
          }
          return new ImmutableFileReconstructor.Trio(
              chunk(), rebuilt.primary(), rebuilt.secondary());
        };
    Map<String, String> digests =
        Map.of(
            "00000.chunk", CHUNK_SHA,
            "00000.primary", PRIMARY_SHA,
            "00000.secondary", SECONDARY_SHA);
    Path cursor = work.resolve("backfill.cursor");
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.open(work, PREPROD_MAGIC);
        FileImmutableDigestCache cache = FileImmutableDigestCache.open(work, PREPROD_MAGIC)) {
      new HistoryBackfillRunner(source, digests, ranges, cache, cursor, genesis(), PREPROD)
          .run(0, 0);
      assertEquals(1, cache.contiguousFrom0());
    }
    BackfillCursor saved = BackfillCursor.load(cursor).orElseThrow();
    assertEquals(0, saved.lastProcessedChunk());
    assertEquals(10, saved.lastBlockNo());
    assertEquals(
        HexFormat.of().formatHex(HistoryFixtures.decode(chunk(), PREPROD).get(10).hash()),
        HexFormat.of().formatHex(saved.lastBlockHash()));
  }

  @Test
  void theRunnerRefusesTheRealChunkUnderAWrongGenesisHash(@TempDir Path work) throws Exception {
    ImmutableFileReconstructor.Trio rebuilt = rebuild(HistoryFixtures.decode(chunk(), PREPROD));
    ImmutableChunkSource source =
        n -> new ImmutableFileReconstructor.Trio(chunk(), rebuilt.primary(), rebuilt.secondary());
    Map<String, String> digests =
        Map.of(
            "00000.chunk", CHUNK_SHA,
            "00000.primary", PRIMARY_SHA,
            "00000.secondary", SECONDARY_SHA);
    byte[] wrong = GenesisAnchors.forNetwork("mainnet").orElseThrow();
    try (TxRangeRootStoreFile ranges = TxRangeRootStoreFile.open(work, PREPROD_MAGIC);
        FileImmutableDigestCache cache = FileImmutableDigestCache.open(work, PREPROD_MAGIC)) {
      var runner =
          new HistoryBackfillRunner(
              source, digests, ranges, cache, work.resolve("backfill.cursor"), wrong, PREPROD);
      IOException e =
          org.junit.jupiter.api.Assertions.assertThrows(IOException.class, () -> runner.run(0, 0));
      assertTrue(e.getMessage().contains("hash-chain break"), e.getMessage());
    }
  }

  /** The pinned mainnet anchor equals the repo's own conformance vector HFK-37. */
  @Test
  void theMainnetAnchorMatchesTheConformanceVector() throws Exception {
    Path dir = Path.of(System.getProperty("user.dir")).toAbsolutePath();
    Path vector = null;
    for (Path p = dir; p != null && vector == null; p = p.getParent()) {
      Path c = p.resolve("conformance/vectors/hardfork/HFK-37.json");
      if (Files.isRegularFile(c)) {
        vector = c;
      }
    }
    assertTrue(vector != null, "conformance/vectors/hardfork/HFK-37.json not found above " + dir);
    String json = Files.readString(vector, StandardCharsets.UTF_8);
    assertTrue(
        json.contains("\"hash\": \"" + GenesisAnchors.MAINNET_HEX + "\""),
        "GenesisAnchors.MAINNET_HEX is not the Byron hash in HFK-37");
  }
}
