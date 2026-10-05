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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.mithril.MithrilCertificate;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S2e: {@link MithrilStoreVerifyMain} compares the two stores with certified roots. The stores are
 * real files: the CDB cache holds the committed real mainnet digests up to immutable file 9233; the
 * CTx store holds ten synthetic ranges whose expected roots are folded independently with {@link
 * MithrilMmr}.
 */
final class MithrilStoreVerifyMainTest {

  private static final int MAINNET_MAGIC = 764_824_073;
  private static final int RANGES = 10; // starts 0,15,..,135: settledEnd 150

  private static CertifiedRoots roots(FakeCertifyingAggregator agg, boolean chainOk) {
    return new CertifiedRoots(
        agg, new byte[32], (List<MithrilCertificate> chain, byte[] key) -> chainOk);
  }

  private static byte[] hash(int fill) {
    byte[] h = new byte[TxRangeRootStore.HASH_SIZE];
    Arrays.fill(h, (byte) fill);
    return h;
  }

  /** The real mainnet digests for files 0..9233 into {@code dir}/cdb-digests.bin(+.crc). */
  private static void writeCdbStore(Path dir) throws IOException {
    MithrilTestVectors.CdbVector v = MithrilTestVectors.cdb9233();
    HexFormat hex = HexFormat.of();
    List<ImmutableDigestCache.Trio> trios = new ArrayList<>();
    for (int f = 0; f <= v.immutableFileNumber(); f++) {
      List<String> d = v.digestsInOrder();
      trios.add(
          new ImmutableDigestCache.Trio(
              hex.parseHex(d.get(3 * f)),
              hex.parseHex(d.get(3 * f + 1)),
              hex.parseHex(d.get(3 * f + 2))));
    }
    try (FileImmutableDigestCache c = FileImmutableDigestCache.open(dir, MAINNET_MAGIC)) {
      c.appendAll(trios);
    }
  }

  private static void writeCtxStore(Path dir) throws IOException {
    try (TxRangeRootStoreFile s = TxRangeRootStoreFile.open(dir, MAINNET_MAGIC)) {
      for (int i = 0; i < RANGES; i++) {
        s.append(15L * i, hash(i + 1));
      }
    }
  }

  /** The independent root over the first {@code ranges} ranges. */
  private static String ctxRoot(int ranges) {
    List<byte[]> leaves = new ArrayList<>();
    for (int i = 0; i < ranges; i++) {
      leaves.add(TxRangeRootStoreFile.mapLeafFor(15L * i, hash(i + 1)));
    }
    return HexFormat.of().formatHex(MithrilMmr.bag(MithrilMmr.appendLeaves(List.of(), leaves)));
  }

  private static final class Result {
    int exit;
    String out;
  }

  private static Result run(Path dir, CertifiedRoots roots) {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    Result r = new Result();
    r.exit =
        MithrilStoreVerifyMain.run(
            new MithrilStoreVerifyMain.Args("mainnet", dir, null),
            roots,
            new PrintStream(buf, true, StandardCharsets.UTF_8));
    r.out = buf.toString(StandardCharsets.UTF_8);
    return r;
  }

  private static FakeCertifyingAggregator matchingAggregator() {
    return new FakeCertifyingAggregator()
        .addCdb(659, 9233, "cdb9233", MithrilTestVectors.cdb9233().expectedMerkleRootHex())
        .addCtx(659, 149, 149, "ctx149", ctxRoot(RANGES));
  }

  @Test
  void bothStoresMatchingTheirCertifiedRootsExitZero(@TempDir Path dir) throws IOException {
    writeCdbStore(dir);
    writeCtxStore(dir);

    Result r = run(dir, roots(matchingAggregator(), true));

    assertEquals(0, r.exit, r.out);
    assertTrue(r.out.contains("CardanoDatabase: VERIFIED at immutable file 9233"), r.out);
    assertTrue(r.out.contains("CardanoTransactions: VERIFIED at block 149"), r.out);
    assertTrue(r.out.contains("RESULT: VERIFIED"), r.out);
  }

  @Test
  void aCertificateBelowTheCtxFrontierIsComparedAgainstTheRebuiltPrefix(@TempDir Path dir)
      throws IOException {
    writeCdbStore(dir);
    writeCtxStore(dir);
    // block 134: bn+1 = 135 < settledEnd 150, so the root is over the nine ranges below 134
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator()
            .addCdb(659, 9233, "cdb9233", MithrilTestVectors.cdb9233().expectedMerkleRootHex())
            .addCtx(659, 134, 134, "ctx134", ctxRoot(9));

    Result r = run(dir, roots(agg, true));

    assertEquals(0, r.exit, r.out);
    assertTrue(r.out.contains("CardanoTransactions: VERIFIED at block 134"), r.out);
  }

  @Test
  void aDifferingCtxRootIsAMismatchNamingBothValuesAndExitsNonZero(@TempDir Path dir)
      throws IOException {
    writeCdbStore(dir);
    writeCtxStore(dir);
    String wrong = "ee".repeat(32);
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator()
            .addCdb(659, 9233, "cdb9233", MithrilTestVectors.cdb9233().expectedMerkleRootHex())
            .addCtx(659, 149, 149, "ctx149", wrong);

    Result r = run(dir, roots(agg, true));

    assertEquals(1, r.exit, r.out);
    assertTrue(r.out.contains("CardanoDatabase: VERIFIED"), r.out);
    assertTrue(
        r.out.contains(
            "CardanoTransactions: MISMATCH at block 149: store root "
                + ctxRoot(RANGES)
                + " but certified root "
                + wrong),
        r.out);
    assertTrue(r.out.contains("RESULT: NOT VERIFIED"), r.out);
  }

  @Test
  void aDifferingCdbRootIsAMismatch(@TempDir Path dir) throws IOException {
    writeCdbStore(dir);
    writeCtxStore(dir);
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator()
            .addCdb(659, 9233, "cdb9233", "ee".repeat(32))
            .addCtx(659, 149, 149, "ctx149", ctxRoot(RANGES));

    Result r = run(dir, roots(agg, true));

    assertEquals(1, r.exit, r.out);
    assertTrue(r.out.contains("CardanoDatabase: MISMATCH at immutable file 9233"), r.out);
  }

  @Test
  void anAbsentStoreIsNotVerifiedAndExitsNonZero(@TempDir Path dir) throws IOException {
    writeCtxStore(dir);

    Result r = run(dir, roots(matchingAggregator(), true));

    assertEquals(1, r.exit, r.out);
    assertTrue(r.out.contains("CardanoDatabase: NOT VERIFIED: cdb-digests.bin not found"), r.out);
    assertTrue(r.out.contains("CardanoTransactions: VERIFIED"), r.out);
  }

  @Test
  void aStoreThatCoversNoListedCertificateIsNotVerified(@TempDir Path dir) throws IOException {
    writeCdbStore(dir);
    writeCtxStore(dir);
    // the only listed CTx certificate is past the store's settledEnd 150
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator()
            .addCdb(659, 9233, "cdb9233", MithrilTestVectors.cdb9233().expectedMerkleRootHex())
            .addCtx(659, 299, 299, "ctx299", "11".repeat(32));

    Result r = run(dir, roots(agg, true));

    assertEquals(1, r.exit, r.out);
    assertTrue(
        r.out.contains("CardanoTransactions: NOT VERIFIED: the store settles blocks below 150"),
        r.out);
  }

  private static Result runWithCtxCertificate(Path dir, CertifiedRoots roots, String hash) {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    Result r = new Result();
    r.exit =
        MithrilStoreVerifyMain.run(
            new MithrilStoreVerifyMain.Args("mainnet", dir, null, hash, null),
            roots,
            new PrintStream(buf, true, StandardCharsets.UTF_8));
    r.out = buf.toString(StandardCharsets.UTF_8);
    return r;
  }

  @Test
  void aCtxCertificateGivenByHashVerifiesAlthoughTheListingIsAboveTheStore(@TempDir Path dir)
      throws IOException {
    writeCdbStore(dir);
    writeCtxStore(dir);
    // the listing holds only a block above settledEnd 150: without the flag this is NOT VERIFIED
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator()
            .addCdb(659, 9233, "cdb9233", MithrilTestVectors.cdb9233().expectedMerkleRootHex())
            .addCtx(659, 900, 900, "ctx900", "11".repeat(32))
            .addCtxCertificateOnly(659, 149, "ctx149", ctxRoot(RANGES));

    Result with = runWithCtxCertificate(dir, roots(agg, true), "ctx149");
    assertEquals(0, with.exit, with.out);
    assertTrue(with.out.contains("CardanoTransactions: VERIFIED at block 149"), with.out);

    Result without = run(dir, roots(agg, true));
    assertEquals(1, without.exit, without.out);
    assertTrue(without.out.contains("--ctx-certificate"), without.out);
  }

  @Test
  void aCtxCertificateAboveTheSettledFrontierOrWithAFailingChainIsNotVerified(@TempDir Path dir)
      throws IOException {
    writeCdbStore(dir);
    writeCtxStore(dir);
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator()
            .addCdb(659, 9233, "cdb9233", MithrilTestVectors.cdb9233().expectedMerkleRootHex())
            .addCtxCertificateOnly(659, 150, "ctx150", ctxRoot(RANGES))
            .addCtxCertificateOnly(659, 149, "ctx149", ctxRoot(RANGES))
            .addCdbCertificateOnly(659, 9233, "cdbOther", "aa".repeat(32));

    Result above = runWithCtxCertificate(dir, roots(agg, true), "ctx150");
    assertEquals(1, above.exit, above.out);
    assertTrue(above.out.contains("CardanoTransactions: NOT VERIFIED"), above.out);
    assertTrue(above.out.contains("above"), above.out);

    Result chain = runWithCtxCertificate(dir, roots(agg, false), "ctx149");
    assertEquals(1, chain.exit, chain.out);
    assertTrue(chain.out.contains("CardanoTransactions: NOT VERIFIED: certificate check failed"));

    Result kind = runWithCtxCertificate(dir, roots(agg, true), "cdbOther");
    assertEquals(1, kind.exit, kind.out);
    assertTrue(kind.out.contains("CardanoTransactions: NOT VERIFIED"), kind.out);
  }

  @Test
  void aCdbCertificateGivenByHashIsUsed(@TempDir Path dir) throws IOException {
    writeCdbStore(dir);
    writeCtxStore(dir);
    FakeCertifyingAggregator agg =
        new FakeCertifyingAggregator()
            .addCdbCertificateOnly(
                659, 9233, "cdbOld", MithrilTestVectors.cdb9233().expectedMerkleRootHex())
            .addCtx(659, 149, 149, "ctx149", ctxRoot(RANGES));
    ByteArrayOutputStream buf = new ByteArrayOutputStream();

    int exit =
        MithrilStoreVerifyMain.run(
            new MithrilStoreVerifyMain.Args("mainnet", dir, null, null, "cdbOld"),
            roots(agg, true),
            new PrintStream(buf, true, StandardCharsets.UTF_8));

    String out = buf.toString(StandardCharsets.UTF_8);
    assertEquals(0, exit, out);
    assertTrue(out.contains("CardanoDatabase: VERIFIED at immutable file 9233"), out);
  }

  @Test
  void aCertificateChainThatFailsIsNotVerified(@TempDir Path dir) throws IOException {
    writeCdbStore(dir);
    writeCtxStore(dir);

    Result r = run(dir, roots(matchingAggregator(), false));

    assertEquals(1, r.exit, r.out);
    assertTrue(r.out.contains("NOT VERIFIED: certificate check failed"), r.out);
  }

  @Test
  void aCorruptCdbStoreIsRefusedOnOpenAndNotVerified(@TempDir Path dir) throws IOException {
    writeCdbStore(dir);
    writeCtxStore(dir);
    byte[] bin = Files.readAllBytes(dir.resolve("cdb-digests.bin"));
    bin[bin.length - 1] ^= 0x01;
    Files.write(dir.resolve("cdb-digests.bin"), bin);

    Result r = run(dir, roots(matchingAggregator(), true));

    assertEquals(1, r.exit, r.out);
    assertTrue(r.out.contains("CardanoDatabase: NOT VERIFIED:"), r.out);
  }

  @Test
  void theDirectoryIsLeftByteForByteUntouched(@TempDir Path dir) throws IOException {
    writeCdbStore(dir);
    writeCtxStore(dir);
    Map<String, byte[]> before = snapshot(dir);

    run(dir, roots(matchingAggregator(), true));

    Map<String, byte[]> after = snapshot(dir);
    assertEquals(before.keySet(), after.keySet(), "no file added or removed");
    for (String name : before.keySet()) {
      assertArrayEquals(before.get(name), after.get(name), name);
    }
  }

  private static Map<String, byte[]> snapshot(Path dir) throws IOException {
    Map<String, byte[]> m = new TreeMap<>();
    try (Stream<Path> s = Files.list(dir)) {
      for (Path p : (Iterable<Path>) s::iterator) {
        m.put(p.getFileName().toString(), Files.readAllBytes(p));
      }
    }
    return m;
  }

  @Test
  void argumentErrorsExitTwoAndDoNotTouchTheNetwork() {
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    PrintStream e = new PrintStream(err, true, StandardCharsets.UTF_8);
    PrintStream o = new PrintStream(out, true, StandardCharsets.UTF_8);

    assertEquals(2, MithrilStoreVerifyMain.run(new String[] {"--network", "mainnet"}, o, e));
    assertTrue(err.toString(StandardCharsets.UTF_8).contains("--dir is required"));
    assertEquals(2, MithrilStoreVerifyMain.run(new String[] {"--bogus", "x"}, o, e));
    assertEquals(2, MithrilStoreVerifyMain.run(new String[] {"--dir"}, o, e));
  }

  @Test
  void parseArgsReadsEveryFlag() {
    MithrilStoreVerifyMain.Args a =
        MithrilStoreVerifyMain.parseArgs(
            new String[] {"--network", "preprod", "--dir", "/x", "--aggregator", "http://h/a"});
    assertEquals("preprod", a.network());
    assertEquals(Path.of("/x"), a.dir());
    assertEquals("http://h/a", a.aggregator());
    MithrilStoreVerifyMain.Args c =
        MithrilStoreVerifyMain.parseArgs(
            new String[] {"--dir", "/x", "--ctx-certificate", "abc", "--cdb-certificate", "def"});
    assertEquals("abc", c.ctxCertificate());
    assertEquals("def", c.cdbCertificate());
    assertEquals(null, a.ctxCertificate());
    assertEquals(
        "mainnet", MithrilStoreVerifyMain.parseArgs(new String[] {"--dir", "/x"}).network());
    assertThrows(
        IllegalArgumentException.class,
        () -> MithrilStoreVerifyMain.parseArgs(new String[] {"--network"}));
  }
}
