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
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * THE MW5 incremental real-data acceptance gate (plan §5 MW5 "incremental append == published
 * digest for the next files, where available"; supervisor rework round, 2026-10-04). Unlike {@link
 * FileImmutableDigestCacheMainnetRealDataTest} (which proves the cache/MMR wiring from the saved
 * digest <b>list</b>, no block bytes), this test exercises {@link IncrementalTrioDigester}'s actual
 * block-reconstruction path end-to-end against real mainnet block bytes:
 *
 * <ol>
 *   <li>seed a fresh {@link FileImmutableDigestCache} with the saved published digests for files
 *       {@code [0, 9231]} ({@code mainnet-cdb-digests-latest.json}) — exactly what an off-box
 *       backfill (plan §5 MW4) would have handed a node before its own incremental digesting takes
 *       over (M6);
 *   <li>build a temporary {@link ImmutableDb} from <b>real</b> mainnet immutable-file bytes,
 *       fetched read-only from the public Mithril CDN 2026-10-04 and cached under the scratchpad
 *       (never vendored into the repo — see {@code
 *       scratchpad/grok/data/mithril/cdb-real-immutable-09231-09233/PROVENANCE.txt}): one real
 *       block from file 09231 (so the store's retained window starts before chunk 9232 — the M6
 *       contiguity gate), every real block of file 09232 (the chunk under test), and one real block
 *       from file 09233 (so the settled tip sits beyond chunk 9232, i.e. 9232 is sealed);
 *   <li>run {@link IncrementalTrioDigester#extend} and assert it appends <b>exactly one</b> trio
 *       (file 9232, stopping at the open tip chunk 9233) whose three digests are byte-for-byte the
 *       published {@code 09232.chunk}/{@code .primary}/{@code .secondary} digests, and that {@link
 *       ImmutableDigestCache#merkleRoot} over {@code [0, 9232]} reproduces the real aggregator's
 *       certified {@code cardano_database_merkle_root} for beacon {@code (epoch 659,
 *       immutable_file_number 9232)} from {@code mainnet-artifact_cardano-database.json}.
 * </ol>
 *
 * <p>This is the real-data counterpart the plan requires (§4: "Byte-exactness is gated by real-data
 * vectors, never by agent claims") to {@link IncrementalTrioDigesterTest
 * #appendsMatchAnIndependentDigestOfTheSameRange}'s synthetic-equivalence proof, which only showed
 * this class's orchestration agrees with {@link MithrilImmutableDigester} on synthetic data — it
 * never touched real block bytes or a real certified root. Per {@code CLAUDE-AGENT-RULES.md} /
 * plan's "real-data evidence (read-only)": skips (does not fail) when the scratchpad fixtures are
 * not present on this machine. ({@link FileImmutableDigestCacheMainnetRealDataTest} no longer
 * skips: it runs on committed vectors.)
 *
 * <p><b>Local-only gate (round-2 review finding, Low).</b> Unlike {@link
 * FileImmutableDigestCacheMainnetRealDataTest} (vector-backed, committed, runs everywhere), this
 * test still reads ~36 MB of real {@code .chunk} bytes from a per-machine directory — not vendored
 * into the repo (plan §8 item 9: "no large real-data blobs in the repo... larger real-data checks
 * may run as additional local-only gates, never as the only gate"). The directory is the system
 * property {@code -Dcardano.bean.mithril.realdata.dir}, defaulting to the scratchpad path this
 * workstream fetched the data into — a per-machine constant, not a hard-coded one, so another
 * machine (or a future vendored-fixture location) can point here without editing this file. It
 * {@code assumeTrue}-skips (reports {@code skipped}, never {@code failed}) wherever that
 * directory's fixtures are absent, including CI.
 *
 * <h2>Upstream citations (verified against the pinned Mithril clone, commit {@code 3f6cb73f})</h2>
 *
 * <ul>
 *   <li>Per-file digest = {@code SHA-256(file bytes)}, one leaf per immutable file, folded into the
 *       {@code CardanoDatabaseMerkleRoot} via {@code MKTree::new(&digests)} over {@code
 *       compute_immutables_digests}' per-file hashes — {@code
 *       internal/cardano-node/mithril-cardano-node-internal-database/src/digesters/
 *       cardano_immutable_digester.rs:119-144} ({@code compute_merkle_tree}).
 *   <li>Leaf order {@code chunk, primary, secondary} per file number — same file, {@code
 *       #[cfg(test)] mod tests} at line 184 ({@code use sha2::Sha256;}) and {@code ImmutableFile}'s
 *       {@code (number, filename)} ordering (re-derived independently by {@link
 *       CardanoDatabaseDigests}, whose javadoc also cites this).
 * </ul>
 */
final class IncrementalTrioDigesterMainnetRealDataTest {

  private static final String REALDATA_DIR_PROPERTY = "cardano.bean.mithril.realdata.dir";
  private static final Path SCRATCHPAD_MITHRIL_DATA =
      Path.of(
          System.getProperty(
              REALDATA_DIR_PROPERTY,
              "/private/tmp/claude-501/-Users-angerman-Projects-iohk-cardano-bean"
                  + "/5a269f82-f076-47d7-b2e0-64e2ec9c5f3e/scratchpad/grok/data/mithril"));
  private static final Path DIGESTS_JSON =
      SCRATCHPAD_MITHRIL_DATA.resolve("mainnet-cdb-digests-latest.json");
  private static final Path ARTIFACT_JSON =
      SCRATCHPAD_MITHRIL_DATA.resolve("mainnet-artifact_cardano-database.json");
  private static final Path REAL_IMMUTABLE_DIR =
      SCRATCHPAD_MITHRIL_DATA.resolve("cdb-real-immutable-09231-09233");

  private static final ImmutableChunkInfo MAINNET = ImmutableChunkInfo.forNetwork("mainnet");
  private static final long PRECEDING_CHUNK = 9231;
  private static final long TARGET_CHUNK = 9232;
  private static final long FOLLOWING_CHUNK = 9233;
  private static final int MAGIC = 764824073; // mainnet

  private static boolean realImmutableFilesPresent() {
    return Files.exists(REAL_IMMUTABLE_DIR.resolve("09231.chunk"))
        && Files.exists(REAL_IMMUTABLE_DIR.resolve("09232.chunk"))
        && Files.exists(REAL_IMMUTABLE_DIR.resolve("09233.chunk"));
  }

  @Test
  void incrementalAppendOfTheNextRealSealedChunkMatchesPublishedDigestsAndCertifiedRoot(
      @TempDir Path dir) throws IOException {
    assumeTrue(
        Files.exists(DIGESTS_JSON) && Files.exists(ARTIFACT_JSON) && realImmutableFilesPresent(),
        "real-data fixtures not present under "
            + SCRATCHPAD_MITHRIL_DATA
            + " — see class javadoc (-D"
            + REALDATA_DIR_PROPERTY
            + " to point elsewhere)");

    Map<Long, byte[][]> publishedByNumber = loadPublishedDigests();
    assertTrue(
        publishedByNumber.containsKey(TARGET_CHUNK),
        "the saved digest list must include the target file " + TARGET_CHUNK);

    try (FileImmutableDigestCache cache =
        FileImmutableDigestCache.open(dir.resolve("cache"), MAGIC)) {
      // Seed with the saved published digests for [0, 9231] inclusive — what an off-box backfill
      // would have handed this node (plan §2 decision 2) before incremental digesting takes over.
      // appendAll (round-2 review, Low): one force/sidecar-write for the whole 9,232-trio seed
      // instead of one per trio — see FileImmutableDigestCache#appendAll's javadoc.
      List<ImmutableDigestCache.Trio> seed = new ArrayList<>();
      for (long fileNo = 0; fileNo <= PRECEDING_CHUNK; fileNo++) {
        byte[][] slot = publishedByNumber.get(fileNo);
        if (slot == null) {
          continue; // tolerate a gap below the window we actually need (defensive, not expected)
        }
        seed.add(new ImmutableDigestCache.Trio(slot[0], slot[1], slot[2]));
      }
      cache.appendAll(seed);
      assertEquals(
          TARGET_CHUNK,
          cache.contiguousFrom0(),
          "cache must be seeded exactly up to (not including) the target chunk");

      try (ImmutableDb db = new ImmutableDb(dir.resolve("db"))) {
        long blockNo = 0;
        // One real block from the PRECEDING file: any block in 09231.chunk is, by construction,
        // in chunk 9231 — enough to put the store's retained window before the target chunk.
        List<ImmutableChunk.Block> preceding = realBlocks(PRECEDING_CHUNK);
        blockNo = appendOne(db, blockNo, preceding.get(0), false);

        // EVERY real block of the TARGET file, in chain order — reconstruction needs the whole
        // chunk, not a sample.
        List<ImmutableChunk.Block> target = realBlocks(TARGET_CHUNK);
        for (ImmutableChunk.Block b : target) {
          blockNo = appendOne(db, blockNo, b, false);
        }

        // One real block from the FOLLOWING file: puts the settled tip's chunk at 9233, sealing
        // 9232 (the digester refuses to digest the still-open tip chunk).
        List<ImmutableChunk.Block> following = realBlocks(FOLLOWING_CHUNK);
        appendOne(db, blockNo, following.get(0), true); // fsync the last one to make it durable
        db.sync();

        assertEquals(PRECEDING_CHUNK, MAINNET.chunkNoOfSlot(db.firstSlot().orElseThrow()));
        assertEquals(FOLLOWING_CHUNK, MAINNET.chunkNoOfSlot(db.tipSlot().orElseThrow()));

        IncrementalTrioDigester digester = new IncrementalTrioDigester(MAINNET);
        assertTrue(digester.canAppendNext(db, cache), "the target chunk must pass the M6 gate");

        int appended = digester.extend(db, cache);
        assertEquals(1, appended, "exactly one trio (file 9232) must be appended");
        assertEquals(TARGET_CHUNK + 1, cache.contiguousFrom0());
        assertFalse(
            digester.canAppendNext(db, cache),
            "chunk 9233 is the open tip — nothing more to append until the tip advances");

        // Byte-for-byte against the published digest list (the same source the real-data cache-root
        // gate already validated against the certified root for 9233 —
        // FileImmutableDigestCacheMainnetRealDataTest).
        byte[][] expected = publishedByNumber.get(TARGET_CHUNK);
        assertEquals(
            HexFormat.of().formatHex(expected[0]),
            HexFormat.of()
                .formatHex(
                    cache
                        .digest(TARGET_CHUNK, ImmutableDigestCache.DigestKind.CHUNK)
                        .orElseThrow()),
            "09232.chunk digest");
        assertEquals(
            HexFormat.of().formatHex(expected[1]),
            HexFormat.of()
                .formatHex(
                    cache
                        .digest(TARGET_CHUNK, ImmutableDigestCache.DigestKind.PRIMARY)
                        .orElseThrow()),
            "09232.primary digest");
        assertEquals(
            HexFormat.of().formatHex(expected[2]),
            HexFormat.of()
                .formatHex(
                    cache
                        .digest(TARGET_CHUNK, ImmutableDigestCache.DigestKind.SECONDARY)
                        .orElseThrow()),
            "09232.secondary digest");

        // merkleRoot([0,9232]) reproduces the real certified root for beacon (659, 9232).
        byte[] root = cache.merkleRoot(TARGET_CHUNK);
        assertEquals(
            certifiedMerkleRoot(TARGET_CHUNK),
            HexFormat.of().formatHex(root),
            "CDB root must equal the certified root for (659, " + TARGET_CHUNK + ")");
      }
    }
  }

  private static List<ImmutableChunk.Block> realBlocks(long fileNo) throws IOException {
    String name = String.format("%05d", fileNo) + ".chunk";
    byte[] bytes = Files.readAllBytes(REAL_IMMUTABLE_DIR.resolve(name));
    return ImmutableChunk.blocks(bytes);
  }

  /**
   * Append one real block, decoding its slot and identity hash independently (bean's own codec).
   */
  private static long appendOne(
      ImmutableDb db, long blockNo, ImmutableChunk.Block block, boolean fsync) {
    byte[] body = block.raw(); // verbatim [eraIdx, eraBlock] item == ImmutableDb.StoredBlock.body
    BlockView view = BlockView.decode(body);
    long slot = view.header().slot();
    byte[] headerHash = Blake2b.hash256(view.headerCbor());
    db.append(blockNo, slot, headerHash, new byte[] {0}, body, fsync);
    return blockNo + 1;
  }

  private static Map<Long, byte[][]> loadPublishedDigests() throws IOException {
    List<CardanoDatabaseDigests.Entry> entries =
        CardanoDatabaseDigests.parse(Files.readAllBytes(DIGESTS_JSON));
    Map<Long, byte[][]> byNumber = new TreeMap<>(); // [chunk, primary, secondary]
    for (CardanoDatabaseDigests.Entry e : entries) {
      byte[][] slot = byNumber.computeIfAbsent(e.number(), k -> new byte[3][]);
      slot[kindIndex(e.fileName())] = HexFormat.of().parseHex(e.digestHex());
    }
    return byNumber;
  }

  private static int kindIndex(String fileName) {
    if (fileName.endsWith(".chunk")) {
      return 0;
    }
    if (fileName.endsWith(".primary")) {
      return 1;
    }
    if (fileName.endsWith(".secondary")) {
      return 2;
    }
    throw new IllegalArgumentException("unrecognised immutable file name: " + fileName);
  }

  @SuppressWarnings("unchecked")
  private static String certifiedMerkleRoot(long immutableFileNumber) throws IOException {
    String json = Files.readString(ARTIFACT_JSON, StandardCharsets.UTF_8);
    Object parsed = DiagnosticsJson.parse(json);
    if (!(parsed instanceof List<?> artifacts)) {
      throw new IllegalArgumentException(
          "cardano-database artifact JSON must be a top-level array");
    }
    for (Object o : artifacts) {
      Map<String, Object> entry = (Map<String, Object>) o;
      Map<String, Object> beacon = (Map<String, Object>) entry.get("beacon");
      long number = ((Number) beacon.get("immutable_file_number")).longValue();
      if (number == immutableFileNumber) {
        return (String) entry.get("merkle_root");
      }
    }
    throw new IllegalArgumentException(
        "no cardano-database artifact entry for immutable_file_number=" + immutableFileNumber);
  }
}
