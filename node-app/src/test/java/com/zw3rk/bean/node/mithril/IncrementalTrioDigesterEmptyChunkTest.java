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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * An EMPTY chunk (no block landed in it) is an empty-file trio, not a gap. Evidence: real preprod
 * has 164 such chunks (00166..00489: {@code .chunk} and {@code .secondary} 0 B, {@code .primary}
 * 86,409 B = version byte then zeros), and the public preprod aggregator publishes digests for them
 * (00169.chunk = 00169.secondary = sha256 of empty, 00169.primary = f54a36e2...). Upstream writes
 * files for skipped chunks: ouroboros-consensus {@code Storage/ImmutableDB/Impl.hs:530-536}
 * ("possibly skipping some chunks", {@code replicateM_ startNewChunk}) and {@code :625-670}, read
 * at 259e00754b.
 *
 * <p>Vendors real preprod {@code 00167.chunk}, {@code 00168.chunk} and {@code 00170.chunk} (862 B
 * each, Babbage, one block each); chunk 169 is empty on the real network.
 */
final class IncrementalTrioDigesterEmptyChunkTest {

  private static final ImmutableChunkInfo PREPROD = ImmutableChunkInfo.forNetwork("preprod");
  private static final ImmutableChunkInfo TINY = new ImmutableChunkInfo(10, true);

  private static final String EMPTY_SHA256 =
      "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
  private static final String EMPTY_PRIMARY_SHA256 =
      "f54a36e21fc4ebc45abda1b76c9b72298b0c4c461fead5ed9591ecf0821e48f2";
  private static final String C168_CHUNK =
      "2a2ed01a7f576c512969b72432517aa47008b63d6d6124aec8d4c43baf859c2e";
  private static final String C168_PRIMARY =
      "64f0fd4bfdd40d0a38700ca40bc739653145c124db8d7a621d5bbac88ca90168";
  private static final String C168_SECONDARY =
      "4f349dbdae05631ae44362d1320612bed6ab1104ca9a0d8176ff83af5e125f3d";

  private static byte[] resource(String name) throws IOException {
    try (InputStream in =
        IncrementalTrioDigesterEmptyChunkTest.class.getResourceAsStream(
            "/mithril/preprod-empty/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing test resource: " + name);
      }
      return in.readAllBytes();
    }
  }

  private static String hex(byte[] b) throws Exception {
    return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(b));
  }

  /**
   * Append one real Babbage block (arm 6, {@code [6, [header, ...]]}); slot and identity are
   * decoded here directly from the real bytes: header = {@code [headerBody, sig]}, headerBody =
   * {@code [blockNo, slot, ...]}, identity = blake2b-256 of the header's own CBOR.
   */
  private static void appendReal(ImmutableDb db, long blockNo, byte[] chunk) {
    byte[] raw = ImmutableChunk.blocks(chunk).get(0).raw();
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    r.readArrayHeader(); // [arm, block]
    r.readUInt();
    r.readArrayHeader(); // block
    long headerStart = r.position();
    r.readArrayHeader(); // header
    r.readArrayHeader(); // headerBody
    r.readUInt(); // blockNo
    long slot = r.readUInt();
    r = new CborReader(MemorySegment.ofArray(raw));
    r.readArrayHeader();
    r.readUInt();
    r.readArrayHeader();
    r.skipValue(); // the header
    byte[] header = r.copyBytes(headerStart, r.position());
    db.append(blockNo, slot, Blake2b.hash256(header), new byte[] {0}, raw);
  }

  @Test
  void extendAppendsTheRealChunkThenTheEmptyChunkAndStopsAtTheOpenTip(@TempDir Path dir)
      throws Exception {
    ImmutableDb db = new ImmutableDb(dir.resolve("db"));
    appendReal(db, 100, resource("00167.chunk"));
    appendReal(db, 101, resource("00168.chunk"));
    appendReal(db, 102, resource("00170.chunk"));

    try (FileImmutableDigestCache cache =
        FileImmutableDigestCache.open(dir.resolve("mithril"), 1)) {
      byte[] seed = new byte[32];
      for (int i = 0; i < 168; i++) {
        cache.append(i, new ImmutableDigestCache.Trio(seed, seed, seed));
      }
      int appended = new IncrementalTrioDigester(PREPROD).extend(db, cache);
      assertEquals(2, appended, "chunks 168 and 169; 170 is the open tip");
      assertEquals(170L, cache.contiguousFrom0());

      assertEquals(
          C168_CHUNK,
          HexFormat.of()
              .formatHex(cache.digest(168, ImmutableDigestCache.DigestKind.CHUNK).orElseThrow()));
      assertEquals(
          C168_PRIMARY,
          HexFormat.of()
              .formatHex(cache.digest(168, ImmutableDigestCache.DigestKind.PRIMARY).orElseThrow()));
      assertEquals(
          C168_SECONDARY,
          HexFormat.of()
              .formatHex(
                  cache.digest(168, ImmutableDigestCache.DigestKind.SECONDARY).orElseThrow()));
      assertEquals(
          EMPTY_SHA256,
          HexFormat.of()
              .formatHex(cache.digest(169, ImmutableDigestCache.DigestKind.CHUNK).orElseThrow()));
      assertEquals(
          EMPTY_PRIMARY_SHA256,
          HexFormat.of()
              .formatHex(cache.digest(169, ImmutableDigestCache.DigestKind.PRIMARY).orElseThrow()));
      assertEquals(
          EMPTY_SHA256,
          HexFormat.of()
              .formatHex(
                  cache.digest(169, ImmutableDigestCache.DigestKind.SECONDARY).orElseThrow()));
    }
  }

  @Test
  void rebuildCrossesAnEmptyChunk(@TempDir Path dir) throws IOException {
    // chunk size 10: slots 0 -> chunk 0, 25 -> chunk 2 (chunk 1 empty), 35 -> chunk 3 (open tip)
    ImmutableDb db = new ImmutableDb(dir.resolve("db"));
    long[] slots = {0, 25, 35};
    for (int i = 0; i < slots.length; i++) {
      byte[] h = new byte[32];
      Arrays.fill(h, (byte) (0x40 + i));
      db.append(
          i,
          slots[i],
          h,
          new byte[] {0},
          new byte[] {(byte) 0x82, 0x06, (byte) 0x82, 0x43, (byte) i, 1, 2, 0x40});
    }
    try (FileImmutableDigestCache c =
        FileImmutableDigestCache.rebuild(
            dir.resolve("mithril"), 1, db, new IncrementalTrioDigester(TINY), 3)) {
      assertEquals(3L, c.contiguousFrom0());
      assertArrayEquals(
          MessageDigest.getInstance("SHA-256").digest(new byte[0]),
          c.digest(1, ImmutableDigestCache.DigestKind.CHUNK).orElseThrow());
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }
}
