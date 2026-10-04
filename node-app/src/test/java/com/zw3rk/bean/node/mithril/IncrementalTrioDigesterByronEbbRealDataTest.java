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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.ledger.byron.ByronBlock;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * COMMITTED (CI-wide, no scratchpad dependency) small real-data gate for {@link
 * IncrementalTrioDigester}'s Byron epoch-boundary-block (EBB) classification — round-2 review High
 * finding #2, re-verified per the supervisor's follow-up: the first pass compared against a
 * reference {@code .primary} <em>bean itself built</em> ({@link MithrilImmutableDigester} given the
 * correct classification by hand), which proves {@code classify()} sets {@code isEbb} but not that
 * the reconstructed trio is byte-exact with a real cardano-node. This version proves the latter.
 *
 * <p>Vendors the whole real preprod {@code 00000.chunk} (7,837 B — plan §8 item 9's "committed
 * fixtures are small excerpts", the same scale as the existing 7.7 KB {@code 27201.chunk}
 * precedent): this one real chunk holds the genesis EBB plus the chunk's 10 real main blocks (11
 * {@code .secondary} entries — {@code 616 B / SECONDARY_ENTRY_SIZE(56) = 11}, confirmed against the
 * real {@code 00000.secondary}). Splits it into its 11 block items with {@link
 * ImmutableChunk#blocks(byte[])} — the same chunk-splitting utility {@link
 * MithrilImmutableTrioByteExactTest} uses for the real preview {@code 27201} fixture — appends them
 * to a bean {@link ImmutableDb} in chain order, and seals chunk 0 with one more (synthetic-content,
 * real-geometry-slot) block landing in chunk 1 ({@link IncrementalTrioDigester} never inspects a
 * sealing block's content, only its slot). {@link IncrementalTrioDigester#extend} then reconstructs
 * chunk 0 from bean's own stored blocks and the three cached digests are compared against the
 * SHA-256 of the <b>real</b> {@code 00000.chunk}/{@code .primary}/{@code .secondary} bytes — ground
 * truth independent of bean's own reconstruction, computed once with {@code shasum -a 256} against
 * the vendored/real files and pinned as constants (only the 7.7 KB {@code .chunk} itself is
 * vendored; the 86 KB {@code .primary} and the {@code .secondary} are represented by their digest
 * only, per plan §8 item 9's "no large real-data blobs").
 *
 * <p>Kept as a sanity check (not the proof itself): forcing every block through {@link
 * ImmutableBlock#regular} — the pre-fix behaviour — must disagree with the real {@code .primary}
 * digest, so the fixture cannot silently pass by numeric coincidence (the genesis EBB's epoch and
 * absolute slot are both 0, so a misclassified {@code .secondary} entry happens to carry the same
 * trailing value either way; only {@code .primary}'s relative-slot-0 placement tells them apart,
 * same reasoning as the test this one replaces).
 */
final class IncrementalTrioDigesterByronEbbRealDataTest {

  private static final ImmutableChunkInfo PREPROD = ImmutableChunkInfo.forNetwork("preprod");

  // SHA-256 of the REAL cardano-node files for preprod chunk 0 (ws74-preprod/immutable/00000.*,
  // fetched read-only from a public Mithril/CDN snapshot) — independent of bean's own
  // reconstruction. The .chunk itself is vendored (below) so these three can all be checked
  // against bean's reconstruction without shipping the 86 KB .primary or the .secondary in the
  // repo.
  private static final String REAL_CHUNK_SHA256 =
      "836a1ba1c349e99dbaa470029dd5cd7260013084759bc5f8df4bcbbd18c7250b";
  private static final String REAL_PRIMARY_SHA256 =
      "c9f5fdd0130909b44faabc6d5b052aa2434ba879fe50bbcd17d169701841f917";
  private static final String REAL_SECONDARY_SHA256 =
      "78712484b1036062ec5f9a571ffdb1fb9fbe96588aecf7bf662d198f5d490dfb";

  private static byte[] resource(String name) throws IOException {
    try (InputStream in =
        IncrementalTrioDigesterByronEbbRealDataTest.class.getResourceAsStream(
            "/mithril/byron/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource: mithril/byron/" + name);
      }
      return in.readAllBytes();
    }
  }

  /**
   * A well-formed, non-Byron (arm=6, Conway-shaped) body — only its real-geometry SLOT matters here
   * (it seals chunk 0 by landing in chunk 1); same shape {@link IncrementalTrioDigesterTest}
   * already uses for its own synthetic fixtures. {@link IncrementalTrioDigester#extend} never
   * inspects a sealing block's content.
   */
  private static byte[] sealingBody() {
    return new byte[] {(byte) 0x82, 0x06, (byte) 0x82, 0x43, 0x10, 0x11, 0x12, 0x40};
  }

  private static byte[] sha256(byte[] data) throws NoSuchAlgorithmException {
    return MessageDigest.getInstance("SHA-256").digest(data);
  }

  private static String hex(byte[] data) {
    return java.util.HexFormat.of().formatHex(data);
  }

  @Test
  void extendReconstructsTheRealPreprodGenesisChunkByteExactIncludingItsEbb(@TempDir Path dir)
      throws IOException, NoSuchAlgorithmException {
    byte[] realChunk = resource("00000.chunk");
    assertEquals(
        REAL_CHUNK_SHA256, hex(sha256(realChunk)), "vendored fixture must be the real 00000.chunk");

    List<ImmutableChunk.Block> rawBlocks = ImmutableChunk.blocks(realChunk);
    assertEquals(11, rawBlocks.size(), "real preprod chunk 0 holds 11 blocks (616B/56B secondary)");

    List<ImmutableDb.StoredBlock> decoded = new ArrayList<>();
    ImmutableDb db = new ImmutableDb(dir.resolve("db"));
    for (int i = 0; i < rawBlocks.size(); i++) {
      byte[] raw = rawBlocks.get(i).raw();
      ByronBlock b = ByronBlock.decode(raw);
      long slot = b.absoluteSlot(PREPROD.numRegularBlocks());
      db.append(i, slot, b.hash(), new byte[] {0}, raw);
      decoded.add(db.atNumber(i).orElseThrow());
    }
    assertTrue(ByronBlock.decode(rawBlocks.get(0).raw()).ebb(), "block 0 must be the genesis EBB");
    for (int i = 1; i < rawBlocks.size(); i++) {
      assertFalse(
          ByronBlock.decode(rawBlocks.get(i).raw()).ebb(), "block " + i + " must be a main block");
    }

    // Seal chunk 0 with one more block landing in chunk 1 (11 real blocks are block numbers 0..10).
    db.append(
        rawBlocks.size(), PREPROD.firstSlotOfChunk(1), fillerHash(), new byte[] {0}, sealingBody());

    IncrementalTrioDigester digester = new IncrementalTrioDigester(PREPROD);
    try (FileImmutableDigestCache cache =
        FileImmutableDigestCache.open(dir.resolve("mithril"), 1)) {
      int appended = digester.extend(db, cache);
      assertEquals(1, appended); // chunk 0 only; chunk 1 (one block so far) is the open tip
      assertEquals(1L, cache.contiguousFrom0());

      byte[] actualChunk = cache.digest(0, ImmutableDigestCache.DigestKind.CHUNK).orElseThrow();
      byte[] actualPrimary = cache.digest(0, ImmutableDigestCache.DigestKind.PRIMARY).orElseThrow();
      byte[] actualSecondary =
          cache.digest(0, ImmutableDigestCache.DigestKind.SECONDARY).orElseThrow();

      // THE PROOF: bean's reconstruction from its own stored blocks matches the REAL cardano-node
      // files' digests, not a reference bean itself derived.
      assertEquals(
          REAL_CHUNK_SHA256, hex(actualChunk), "reconstructed .chunk vs the real 00000.chunk");
      assertEquals(
          REAL_PRIMARY_SHA256,
          hex(actualPrimary),
          "reconstructed .primary vs the real 00000.primary");
      assertEquals(
          REAL_SECONDARY_SHA256,
          hex(actualSecondary),
          "reconstructed .secondary vs the real 00000.secondary");

      // SANITY CHECK (not the proof): the pre-fix "every block is regular" classification must
      // disagree with the real .primary digest on this real data, so the three assertions above
      // cannot be silently vacuous (e.g. a wrong extend() happening to reproduce the real bytes
      // some other way).
      List<ImmutableBlock> forcedRegular = new ArrayList<>();
      for (ImmutableDb.StoredBlock sb : decoded) {
        forcedRegular.add(ImmutableBlock.regular(sb));
      }
      ImmutableFileReconstructor.Trio wrongTrio =
          new MithrilImmutableDigester(PREPROD).reconstructChunk(0, forcedRegular, true);
      assertNotEquals(
          REAL_PRIMARY_SHA256,
          hex(sha256(wrongTrio.primary())),
          "a real EBB misclassified as regular must NOT reproduce the real .primary digest");
    }
  }

  private static byte[] fillerHash() {
    byte[] h = new byte[32];
    java.util.Arrays.fill(h, (byte) 0x99);
    return h;
  }
}
