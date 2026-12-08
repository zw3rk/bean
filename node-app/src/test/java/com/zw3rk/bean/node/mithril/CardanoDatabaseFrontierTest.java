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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.ImmutableDigestCache.Trio;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Phase 4 ({@code lode/plan/2026-12-05-mithril-additive-signing.md} §3.3): the {@code
 * CardanoDatabase} v2 Merkle frontier. {@code additive} (bootstrapped at chunk {@code K}, then
 * appending {@code K+1 .. N}) must bag to the <em>exact</em> root {@code full} hashing {@code
 * [0 .. N]} from genesis computes — pinned here against both the from-genesis cache and the
 * independent {@link MithrilMmr#computeRoot} oracle — plus persistence round-trip,
 * rollback/re-append, and gap/discontinuity fail-closed refusal.
 */
final class CardanoDatabaseFrontierTest {

  @TempDir Path dir;

  private static final int MAGIC = 764_824_073;

  /** Deterministic stand-in trios (MMR math is data-independent; real bytes live elsewhere). */
  private static Trio trio(long chunk) {
    return new Trio(sha256("cdb-chunk-" + chunk), sha256("cdb-primary-" + chunk),
        sha256("cdb-secondary-" + chunk));
  }

  private static byte[] sha256(String s) {
    try {
      return MessageDigest.getInstance("SHA-256")
          .digest(s.getBytes(StandardCharsets.UTF_8));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** The exact v2 leaves for chunks {@code [0, n)}: ASCII hex digests, chunk/primary/secondary. */
  private static List<byte[]> allLeaves(int n) {
    List<byte[]> leaves = new ArrayList<>(n * 3);
    for (long c = 0; c < n; c++) {
      leaves.addAll(trio(c).leaves());
    }
    return leaves;
  }

  private static List<MithrilMmr.Peak> foldPrefix(int baseEnd) {
    return MithrilMmr.appendLeaves(List.of(), allLeaves(baseEnd));
  }

  private static Map<String, String> digestMap(int baseEnd) {
    HexFormat hex = HexFormat.of();
    Map<String, String> map = new LinkedHashMap<>();
    for (long c = 0; c < baseEnd; c++) {
      Trio t = trio(c);
      map.put(String.format("%05d", c) + ".chunk", hex.formatHex(t.chunk()));
      map.put(String.format("%05d", c) + ".primary", hex.formatHex(t.primary()));
      map.put(String.format("%05d", c) + ".secondary", hex.formatHex(t.secondary()));
    }
    return map;
  }

  @Test
  void additiveMatchesFullFromGenesisAndTheIndependentOracle() throws IOException {
    int chunks = 70; // 210 leaves: multi-mountain MMR, not a power of two
    int base = 37;
    List<Trio> trios = new ArrayList<>(chunks);
    for (long c = 0; c < chunks; c++) {
      trios.add(trio(c));
    }

    byte[] oracle = MithrilMmr.computeRoot(allLeaves(chunks));

    Path fullDir = dir.resolve("full");
    FileImmutableDigestCache full = FileImmutableDigestCache.open(fullDir, MAGIC);
    full.appendAll(trios);
    assertEquals(chunks, full.contiguousFrom0());
    assertArrayEquals(oracle, full.merkleRoot(chunks - 1), "from-genesis cache vs MMR oracle");
    full.close();

    Path frontierDir = dir.resolve("frontier");
    CardanoDatabaseFrontier frontier =
        CardanoDatabaseFrontier.bootstrap(frontierDir, MAGIC, base, foldPrefix(base));
    for (long c = base; c < chunks; c++) {
      frontier.append(c, trio(c));
    }
    assertEquals(chunks, frontier.contiguousFrom0());
    assertArrayEquals(
        oracle, frontier.merkleRoot(chunks - 1), "additive frontier vs the same oracle");
    assertArrayEquals(
        full.merkleRoot(chunks - 1), frontier.merkleRoot(chunks - 1), "additive vs full");
    // The certified prefix root is the bag of the base peaks alone.
    assertArrayEquals(
        MithrilMmr.bag(foldPrefix(base)), frontier.merkleRoot(base - 1));
    frontier.close();
  }

  @Test
  void certifiedDigestSeedingMatchesTheDirectFold() {
    int base = 37;
    List<MithrilMmr.Peak> fromDigests =
        CardanoDatabaseFrontier.basePeaksFromDigests(digestMap(base), base);
    assertEquals(
        foldPrefix(base).toString(), fromDigests.toString(), "peaks from the digest list");
    assertEquals(foldPrefix(base), fromDigests);
  }

  @Test
  void certifiedDigestSeedingRefusesAnythingPartial() {
    // A gap: chunk 1's secondary missing.
    Map<String, String> gap = digestMap(3);
    gap.remove("00001.secondary");
    assertThrows(
        IllegalArgumentException.class,
        () -> CardanoDatabaseFrontier.basePeaksFromDigests(gap, 3));
    // An extra file at the base: the list covers more than [0, baseEnd).
    assertThrows(
        IllegalArgumentException.class,
        () -> CardanoDatabaseFrontier.basePeaksFromDigests(digestMap(4), 3));
    // A malformed digest.
    Map<String, String> bad = digestMap(3);
    bad.put("00002.chunk", "not-hex");
    assertThrows(
        IllegalArgumentException.class,
        () -> CardanoDatabaseFrontier.basePeaksFromDigests(bad, 3));
    // baseEnd 0 with a non-empty map.
    assertThrows(
        IllegalArgumentException.class,
        () -> CardanoDatabaseFrontier.basePeaksFromDigests(digestMap(1), 0));
    assertEquals(List.of(), CardanoDatabaseFrontier.basePeaksFromDigests(Map.of(), 0));
  }

  @Test
  void persistenceRoundTripKeepsState() throws IOException {
    Path fdir = dir.resolve("f");
    CardanoDatabaseFrontier frontier =
        CardanoDatabaseFrontier.bootstrap(fdir, MAGIC, 5, foldPrefix(5));
    for (long c = 5; c < 10; c++) {
      frontier.append(c, trio(c));
    }
    byte[] root = frontier.merkleRoot(9);
    List<MithrilMmr.Peak> peaks = frontier.peaks();
    frontier.close();

    CardanoDatabaseFrontier reopened = CardanoDatabaseFrontier.open(fdir, MAGIC);
    assertEquals(5, reopened.baseEnd());
    assertEquals(10, reopened.contiguousFrom0());
    assertEquals(peaks, reopened.peaks());
    assertArrayEquals(root, reopened.merkleRoot(9));
    assertEquals(Optional.empty(), reopened.digest(4, ImmutableDigestCache.DigestKind.CHUNK),
        "below the base the frontier holds peaks, not per-file digests");
    assertArrayEquals(trio(7).chunk(),
        reopened.digest(7, ImmutableDigestCache.DigestKind.CHUNK).orElseThrow());
    // Appending still works after the reopen.
    reopened.append(10, trio(10));
    reopened.append(11, trio(11));
    assertEquals(12, reopened.contiguousFrom0());
    assertArrayEquals(MithrilMmr.computeRoot(allLeaves(12)), reopened.merkleRoot(11));
    reopened.close();
  }

  @Test
  void rollbackRefoldsExactRootsAndResumes() throws IOException {
    Path fdir = dir.resolve("f");
    CardanoDatabaseFrontier frontier =
        CardanoDatabaseFrontier.bootstrap(fdir, MAGIC, 5, foldPrefix(5));
    for (long c = 5; c < 13; c++) {
      frontier.append(c, trio(c));
    }
    byte[] rootAt8 = frontier.merkleRoot(8);
    byte[] rootAt12 = frontier.merkleRoot(12);

    frontier.truncateTo(9);
    assertEquals(9, frontier.contiguousFrom0());
    assertArrayEquals(rootAt8, frontier.merkleRoot(8), "rollback restores the earlier root");

    frontier.truncateTo(5);
    assertEquals(5, frontier.contiguousFrom0());
    assertArrayEquals(MithrilMmr.bag(foldPrefix(5)), frontier.merkleRoot(4),
        "rollback to the base restores the certified prefix root");

    // Re-appending after a rollback reproduces the from-genesis roots.
    for (long c = 5; c < 13; c++) {
      frontier.append(c, trio(c));
    }
    assertArrayEquals(rootAt12, frontier.merkleRoot(12));
    frontier.close();

    CardanoDatabaseFrontier reopened = CardanoDatabaseFrontier.open(fdir, MAGIC);
    assertArrayEquals(rootAt12, reopened.merkleRoot(12), "rollback persists across restarts");
    assertThrows(IllegalArgumentException.class, () -> reopened.truncateTo(4),
        "rollback across the certified base is refused");
    assertThrows(IllegalArgumentException.class, () -> reopened.truncateTo(14),
        "rollback past the contiguous end is refused");
    reopened.truncateTo(13); // no-op at the end
    assertEquals(13, reopened.contiguousFrom0());
    reopened.close();
  }

  @Test
  void outOfOrderAppendsAreRefused() throws IOException {
    Path fdir = dir.resolve("f");
    CardanoDatabaseFrontier frontier =
        CardanoDatabaseFrontier.bootstrap(fdir, MAGIC, 5, foldPrefix(5));
    assertThrows(IllegalArgumentException.class, () -> frontier.append(6, trio(6)),
        "skipping the base chunk is refused — a missed seal needs a re-bootstrap, never a skip");
    frontier.append(5, trio(5));
    assertThrows(IllegalArgumentException.class, () -> frontier.append(5, trio(5)));
    assertThrows(IllegalArgumentException.class, () -> frontier.append(7, trio(7)));
    assertEquals(6, frontier.contiguousFrom0(), "refused appends commit nothing");
    frontier.close();
  }

  @Test
  void bootstrapValidationIsFailClosed() {
    Path d = dir.resolve("b");
    assertThrows(IllegalArgumentException.class,
        () -> CardanoDatabaseFrontier.bootstrap(d, MAGIC, -1, List.of()));
    assertThrows(IllegalArgumentException.class,
        () -> CardanoDatabaseFrontier.bootstrap(d, MAGIC, 3, List.of()),
        "a base above zero with no peaks");
    assertThrows(IllegalArgumentException.class,
        () -> CardanoDatabaseFrontier.bootstrap(d, MAGIC, 0, foldPrefix(3)),
        "base zero with peaks");
    // A height-0 peak must be the 64-byte ASCII leaf, not a 32-byte digest.
    assertThrows(IllegalArgumentException.class,
        () -> CardanoDatabaseFrontier.bootstrap(d, MAGIC, 1,
            List.of(new MithrilMmr.Peak(0, new byte[32]))));
    // Peaks must descend strictly in height.
    assertThrows(IllegalArgumentException.class,
        () -> CardanoDatabaseFrontier.bootstrap(d, MAGIC, 2,
            List.of(new MithrilMmr.Peak(1, new byte[32]),
                new MithrilMmr.Peak(1, new byte[32]))));
  }

  @Test
  void existingFrontierIsNeverOverwritten() throws IOException {
    Path fdir = dir.resolve("f");
    CardanoDatabaseFrontier first =
        CardanoDatabaseFrontier.bootstrap(fdir, MAGIC, 2, foldPrefix(2));
    first.close();
    assertThrows(IOException.class,
        () -> CardanoDatabaseFrontier.bootstrap(fdir, MAGIC, 2, foldPrefix(2)));
    assertThrows(IOException.class,
        () -> CardanoDatabaseFrontier.open(dir.resolve("missing"), MAGIC));
  }

  @Test
  void merkleRootBoundsAreFailClosed() throws IOException {
    // Degenerate from-genesis frontier: nothing covered, no root exists.
    CardanoDatabaseFrontier empty =
        CardanoDatabaseFrontier.bootstrap(dir.resolve("e"), MAGIC, 0, List.of());
    assertThrows(IllegalArgumentException.class, () -> empty.merkleRoot(0));
    empty.close();

    CardanoDatabaseFrontier frontier =
        CardanoDatabaseFrontier.bootstrap(dir.resolve("f"), MAGIC, 5, foldPrefix(5));
    assertThrows(IllegalArgumentException.class, () -> frontier.merkleRoot(3),
        "below the certified prefix the peaks cannot be un-folded");
    assertThrows(IllegalArgumentException.class, () -> frontier.merkleRoot(5),
        "nothing appended yet");
    frontier.append(5, trio(5));
    assertThrows(IllegalArgumentException.class, () -> frontier.merkleRoot(6));
    frontier.close();
  }

  @Test
  void openRefusesACorruptCheckpoint() throws IOException {
    Path fdir = dir.resolve("f");
    CardanoDatabaseFrontier frontier =
        CardanoDatabaseFrontier.bootstrap(fdir, MAGIC, 3, foldPrefix(3));
    frontier.append(3, trio(3));
    frontier.append(4, trio(4));
    frontier.close();

    Path ckpt = fdir.resolve(CardanoDatabaseFrontier.CKPT_NAME);
    byte[] bytes = Files.readAllBytes(ckpt);
    byte[] corrupt = bytes.clone();
    corrupt[corrupt.length / 2] ^= 0x01;
    Files.write(ckpt, corrupt, StandardOpenOption.TRUNCATE_EXISTING);
    assertThrows(IOException.class, () -> CardanoDatabaseFrontier.open(fdir, MAGIC));
  }

  @Test
  void openRefusesATornCommittedRecord() throws IOException {
    Path fdir = dir.resolve("f");
    CardanoDatabaseFrontier frontier =
        CardanoDatabaseFrontier.bootstrap(fdir, MAGIC, 3, foldPrefix(3));
    frontier.append(3, trio(3));
    frontier.append(4, trio(4));
    frontier.close();

    Path data = fdir.resolve(CardanoDatabaseFrontier.DATA_NAME);
    byte[] bytes = Files.readAllBytes(data);
    Files.write(data, Arrays.copyOf(bytes, bytes.length - 10),
        StandardOpenOption.TRUNCATE_EXISTING);
    assertThrows(IOException.class, () -> CardanoDatabaseFrontier.open(fdir, MAGIC));
  }

  @Test
  void openRefusesADiscontinuousChunkSequence() throws IOException {
    Path fdir = dir.resolve("f");
    CardanoDatabaseFrontier frontier =
        CardanoDatabaseFrontier.bootstrap(fdir, MAGIC, 3, foldPrefix(3));
    frontier.append(3, trio(3));
    frontier.append(4, trio(4));
    frontier.close();

    // Rewrite the second record's chunk number 4 -> 7 (the checkpoint still claims 2 records).
    Path data = fdir.resolve(CardanoDatabaseFrontier.DATA_NAME);
    byte[] bytes = Files.readAllBytes(data);
    int second = bytes.length - CardanoDatabaseFrontier.RECORD_SIZE;
    ByteBuffer.wrap(bytes, second, 8).order(ByteOrder.BIG_ENDIAN).putLong(7L);
    Files.write(data, bytes, StandardOpenOption.TRUNCATE_EXISTING);
    assertThrows(IOException.class, () -> CardanoDatabaseFrontier.open(fdir, MAGIC));
  }

  @Test
  void openRefusesPeaksThatDoNotRefold() throws IOException {
    Path fdir = dir.resolve("f");
    CardanoDatabaseFrontier frontier =
        CardanoDatabaseFrontier.bootstrap(fdir, MAGIC, 3, foldPrefix(3));
    frontier.append(3, trio(3));
    frontier.close();

    // Flip a peak byte but repair the CRC, so the checkpoint is well-formed yet wrong.
    Path ckpt = fdir.resolve(CardanoDatabaseFrontier.CKPT_NAME);
    byte[] bytes = Files.readAllBytes(ckpt);
    int bodyLen = bytes.length - 4;
    byte[] body = Arrays.copyOf(bytes, bodyLen);
    body[body.length - 1] ^= 0x01;
    CRC32 crc = new CRC32();
    crc.update(body);
    ByteBuffer out = ByteBuffer.allocate(bytes.length).order(ByteOrder.BIG_ENDIAN);
    out.put(body);
    out.putInt((int) crc.getValue());
    Files.write(ckpt, out.array(), StandardOpenOption.TRUNCATE_EXISTING);
    assertThrows(IOException.class, () -> CardanoDatabaseFrontier.open(fdir, MAGIC),
        "checkpoint peaks must refold from the base peaks plus the committed records");
  }

  @Test
  void openRefusesAWrongNetworkAndAMissingCheckpoint() throws IOException {
    Path fdir = dir.resolve("f");
    CardanoDatabaseFrontier frontier =
        CardanoDatabaseFrontier.bootstrap(fdir, MAGIC, 3, foldPrefix(3));
    frontier.append(3, trio(3));
    frontier.close();

    assertThrows(IOException.class, () -> CardanoDatabaseFrontier.open(fdir, 1));
    Files.delete(fdir.resolve(CardanoDatabaseFrontier.CKPT_NAME));
    assertThrows(IOException.class, () -> CardanoDatabaseFrontier.open(fdir, MAGIC));
  }

  @Test
  void oneUncommittedTailIsToleratedAndOverwritten() throws IOException {
    Path fdir = dir.resolve("f");
    CardanoDatabaseFrontier frontier =
        CardanoDatabaseFrontier.bootstrap(fdir, MAGIC, 3, foldPrefix(3));
    frontier.append(3, trio(3));
    frontier.close();

    // A crash between the data fsync and the checkpoint replace: one complete tail record.
    Path data = fdir.resolve(CardanoDatabaseFrontier.DATA_NAME);
    byte[] tail = new byte[CardanoDatabaseFrontier.RECORD_SIZE];
    Arrays.fill(tail, (byte) 0xA5);
    Files.write(data, tail, StandardOpenOption.APPEND);

    CardanoDatabaseFrontier reopened = CardanoDatabaseFrontier.open(fdir, MAGIC);
    assertEquals(4, reopened.contiguousFrom0(), "the tail is not committed data");
    // The next append overwrites the tail bytes in place.
    reopened.append(4, trio(4));
    assertEquals(5, reopened.contiguousFrom0());
    assertArrayEquals(MithrilMmr.computeRoot(allLeaves(5)), reopened.merkleRoot(4));
    reopened.close();
  }

  @Test
  void moreThanOneTailRecordIsRefused() throws IOException {
    Path fdir = dir.resolve("f");
    CardanoDatabaseFrontier frontier =
        CardanoDatabaseFrontier.bootstrap(fdir, MAGIC, 3, foldPrefix(3));
    frontier.append(3, trio(3));
    frontier.close();

    Path data = fdir.resolve(CardanoDatabaseFrontier.DATA_NAME);
    byte[] tail = new byte[2 * CardanoDatabaseFrontier.RECORD_SIZE];
    Files.write(data, tail, StandardOpenOption.APPEND);
    assertThrows(IOException.class, () -> CardanoDatabaseFrontier.open(fdir, MAGIC));
  }

  @Test
  void builderReadsTheFrontierThroughTheCacheContract() throws IOException {
    Path fdir = dir.resolve("f");
    CardanoDatabaseFrontier frontier =
        CardanoDatabaseFrontier.bootstrap(fdir, MAGIC, 5, foldPrefix(5));
    for (long c = 5; c < 10; c++) {
      frontier.append(c, trio(c));
    }
    CdbMessageBuilder builder = new CdbMessageBuilder(frontier);
    TimePoint tp = new TimePoint(99L, 9L, Optional.of(1000L));
    Beacon beacon = builder.beaconFor(tp).orElseThrow();
    assertEquals(SignedEntityKind.CARDANO_DATABASE, beacon.kind());
    assertEquals(
        Optional.of(HexFormat.of().formatHex(MithrilMmr.computeRoot(allLeaves(10)))),
        builder.entityParts(beacon).part(
            com.zw3rk.bean.diagnostics.mithril.ProtocolMessage.PartKey
                .CARDANO_DATABASE_MERKLE_ROOT));
    assertTrue(builder.beaconFor(new TimePoint(99L, 10L, Optional.of(1000L))).isEmpty(),
        "no beacon past the contiguous end");
    frontier.close();
  }
}
