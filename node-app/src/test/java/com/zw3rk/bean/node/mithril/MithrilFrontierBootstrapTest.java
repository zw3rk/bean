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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The one-shot frontier bootstrap CLI ({@link MithrilFrontierBootstrapMain}): a certified digest
 * list / verified range prefix seeds the matching frontier only when its root refolds to the
 * chain-verified certificate's signed root, and the written files re-open through {@link
 * MithrilEntityWiring} in {@code additive} mode. Every mismatch, gap, or uncovered block is
 * refused fail-closed with nothing written.
 */
final class MithrilFrontierBootstrapTest {

  @TempDir Path dir;

  private static final int MAGIC = 764_824_073;

  private static byte[] sha256(String label) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(label.getBytes(StandardCharsets.UTF_8));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A certified digest list covering chunks {@code [0, chunks)}, optionally minus one file. */
  private static byte[] digestsJson(int chunks, String skipFile) {
    StringBuilder json = new StringBuilder("[");
    boolean first = true;
    for (long c = 0; c < chunks; c++) {
      for (String kind : new String[] {"chunk", "primary", "secondary"}) {
        String name = String.format("%05d", c) + "." + kind;
        if (name.equals(skipFile)) {
          continue;
        }
        if (!first) {
          json.append(',');
        }
        first = false;
        json.append("{\"immutable_file_name\":\"")
            .append(name)
            .append("\",\"digest\":\"")
            .append(HexFormat.of().formatHex(sha256("cdb-digest-" + name)))
            .append("\"}");
      }
    }
    return json.append(']').toString().getBytes(StandardCharsets.UTF_8);
  }

  private static CertifiedRoots.Certified cdbCert(long number, String rootHex) {
    return new CertifiedRoots.Certified(
        SignedEntityKind.CARDANO_DATABASE, 100L, number, "cdb-cert-hash", rootHex, 3);
  }

  private static CertifiedRoots.Certified ctxCert(long block, String rootHex) {
    return new CertifiedRoots.Certified(
        SignedEntityKind.CARDANO_TRANSACTIONS, 100L, block, "ctx-cert-hash", rootHex, 3);
  }

  // ------------------------------------------------------------ CardanoDatabase ---

  @Test
  void cdbHappyPathSeedsAVerifyingFrontier() throws IOException {
    byte[] digests = digestsJson(4, null);
    String root = CardanoDatabaseDigests.rootHex(digests);
    Path mithril = dir.resolve("mithril");

    CertifiedRoots.Certified seeded =
        MithrilFrontierBootstrapMain.bootstrapCdb(mithril, MAGIC, digests, cdbCert(3, root));

    assertEquals(3, seeded.number());
    assertTrue(CardanoDatabaseFrontier.exists(mithril));
    try (CardanoDatabaseFrontier check = CardanoDatabaseFrontier.open(mithril, MAGIC)) {
      assertEquals(4, check.contiguousFrom0());
      assertEquals(root, HexFormat.of().formatHex(check.merkleRoot(3)));
    }
  }

  @Test
  void cdbRootMismatchWritesNothing() throws IOException {
    byte[] digests = digestsJson(4, null);
    Path mithril = dir.resolve("mithril");

    IOException refused =
        assertThrows(
            IOException.class,
            () ->
                MithrilFrontierBootstrapMain.bootstrapCdb(
                    mithril, MAGIC, digests, cdbCert(3, "00".repeat(32))));
    assertTrue(refused.getMessage().contains("does not equal the certified root"));
    assertFalse(CardanoDatabaseFrontier.exists(mithril));
    assertFalse(Files.exists(mithril.resolve("cdb-frontier.ckpt")));
  }

  @Test
  void cdbBeaconMismatchWritesNothing() throws IOException {
    byte[] digests = digestsJson(4, null);
    String root = CardanoDatabaseDigests.rootHex(digests);
    Path mithril = dir.resolve("mithril");

    // The root is genuine, but the certificate is for an older beacon than the list's last chunk.
    IOException refused =
        assertThrows(
            IOException.class,
            () ->
                MithrilFrontierBootstrapMain.bootstrapCdb(mithril, MAGIC, digests, cdbCert(2, root)));
    assertTrue(refused.getMessage().contains("immutable file"));
    assertFalse(CardanoDatabaseFrontier.exists(mithril));
  }

  @Test
  void cdbGappedDigestListWritesNothing() throws IOException {
    // One file missing: the list's own root is genuine for the gapped list, but the map can
    // never form the exact [0, baseEnd) prefix the frontier needs.
    byte[] gapped = digestsJson(4, "00002.primary");
    String root = CardanoDatabaseDigests.rootHex(gapped);
    Path mithril = dir.resolve("mithril");

    IOException refused =
        assertThrows(
            IOException.class,
            () ->
                MithrilFrontierBootstrapMain.bootstrapCdb(mithril, MAGIC, gapped, cdbCert(3, root)));
    assertFalse(CardanoDatabaseFrontier.exists(mithril));
  }

  @Test
  void cdbWrongKindIsRefused() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            MithrilFrontierBootstrapMain.bootstrapCdb(
                dir.resolve("mithril"), MAGIC, digestsJson(1, null), ctxCert(14, "ab")));
  }

  // ------------------------------------------------------- CardanoTransactions ---

  private static TxRangeRootStoreFile prefixStore(Path storeDir, List<byte[]> rangeRoots)
      throws IOException {
    TxRangeRootStoreFile store = TxRangeRootStoreFile.open(storeDir, MAGIC);
    for (int w = 0; w < rangeRoots.size(); w++) {
      store.append((long) w * TxRangeRootStore.BLOCK_RANGE_LENGTH, rangeRoots.get(w));
    }
    return store;
  }

  private static List<byte[]> rangeRoots(int windows) {
    List<byte[]> roots = new ArrayList<>();
    for (int w = 0; w < windows; w++) {
      roots.add(sha256("ctx-range-" + w));
    }
    return roots;
  }

  @Test
  void ctxHappyPathSeedsAVerifyingFrontier() throws IOException {
    Path prefixDir = dir.resolve("prefix");
    Path mithril = dir.resolve("mithril");
    List<byte[]> roots = rangeRoots(2);
    List<TxRangeRootStore.Peak> prefixPeaks;
    CertifiedRoots.Certified cert;
    try (TxRangeRootStoreFile prefix = prefixStore(prefixDir, roots)) {
      assertEquals(30, prefix.settledEnd());
      prefixPeaks = prefix.peaks();
      // A window-end beacon (block 29 settles windows [0,15) and [15,30)): the live shape.
      String own =
          HexFormat.of()
              .formatHex(CtxMessageBuilder.rootCoveredBySettled(prefix, 29, 30).orElseThrow());
      cert = ctxCert(29, own);
      CertifiedRoots.Certified seeded =
          MithrilFrontierBootstrapMain.bootstrapCtx(mithril, MAGIC, prefix, cert);
      assertEquals(29, seeded.number());
    }
    assertTrue(CardanoTransactionsFrontier.exists(mithril));
    try (CardanoTransactionsFrontier check = CardanoTransactionsFrontier.open(mithril, MAGIC)) {
      assertEquals(30, check.settledEnd());
      assertEquals(prefixPeaks, check.peaks());
      // The old certificate's root is anchored pre-write; below its base the frontier holds no
      // history to refold it from — the boundary is loud, never silent.
      assertThrows(
          IllegalArgumentException.class,
          () -> CtxMessageBuilder.rootCoveredBySettled(check, 20, check.settledEnd()));
    }
  }

  @Test
  void ctxRootMismatchWritesNothing() throws IOException {
    Path prefixDir = dir.resolve("prefix");
    Path mithril = dir.resolve("mithril");
    try (TxRangeRootStoreFile prefix = prefixStore(prefixDir, rangeRoots(2))) {
      IOException refused =
          assertThrows(
              IOException.class,
              () ->
                  MithrilFrontierBootstrapMain.bootstrapCtx(
                      mithril, MAGIC, prefix, ctxCert(29, "00".repeat(32))));
      assertTrue(refused.getMessage().contains("does not equal the certified root"));
    }
    assertFalse(CardanoTransactionsFrontier.exists(mithril));
    assertFalse(Files.exists(mithril.resolve("ctx-frontier.ckpt")));
  }

  @Test
  void ctxUncoveredBlockWritesNothing() throws IOException {
    Path prefixDir = dir.resolve("prefix");
    Path mithril = dir.resolve("mithril");
    try (TxRangeRootStoreFile prefix = prefixStore(prefixDir, rangeRoots(2))) {
      String own =
          HexFormat.of()
              .formatHex(CtxMessageBuilder.rootCoveredBySettled(prefix, 29, 30).orElseThrow());
      // The root is genuine at block 29, but the certificate claims block 45 the prefix never
      // settled.
      IOException refused =
          assertThrows(
              IOException.class,
              () ->
                  MithrilFrontierBootstrapMain.bootstrapCtx(
                      mithril, MAGIC, prefix, ctxCert(45, own)));
      assertTrue(refused.getMessage().contains("settles blocks below"));
    }
    assertFalse(CardanoTransactionsFrontier.exists(mithril));
  }

  // ------------------------------------------------- additive wiring round-trip ---

  @Test
  void seededFrontiersWireInAdditiveMode() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir.resolve("h"));
    Path mithril = dir.resolve("mithril");

    byte[] digests = digestsJson(4, null);
    MithrilFrontierBootstrapMain.bootstrapCdb(
        mithril, MAGIC, digests, cdbCert(3, CardanoDatabaseDigests.rootHex(digests)));
    Path prefixDir = dir.resolve("prefix");
    try (TxRangeRootStoreFile prefix = prefixStore(prefixDir, rangeRoots(2))) {
      String own =
          HexFormat.of()
              .formatHex(CtxMessageBuilder.rootCoveredBySettled(prefix, 29, 30).orElseThrow());
      MithrilFrontierBootstrapMain.bootstrapCtx(mithril, MAGIC, prefix, ctxCert(29, own));
    }

    MithrilEntityFlags flags = new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.SHADOW, Mode.SHADOW);
    try (ImmutableDb imm = new ImmutableDb(dir.resolve("imm"));
        ChainDb chain = new ChainDb(imm, 2000)) {
      Optional<MithrilEntityRuntime> built =
          MithrilEntityWiring.build(
              new MithrilEntityWiring.Inputs(
                  flags,
                  h.aggregator,
                  new EntityRuntimeHarness.FixedObserver(),
                  h.custody,
                  h.context(),
                  new LotteryParamsSource(new SeedPartsProvider(h.aggregator)),
                  e -> true,
                  chain,
                  null,
                  imm,
                  ImmutableChunkInfo.forNetwork("mainnet"),
                  764_824_073L,
                  mithril,
                  true,
                  MithrilMode.ADDITIVE));
      assertTrue(built.isPresent(), "both seeded frontiers wire in additive mode");
      MithrilSignerLoop.TickOutcome outcome = built.get().run(true);
      assertNotEquals(
          MithrilSignerLoop.TickOutcome.CARDANO_DATABASE_UNAVAILABLE,
          outcome,
          "the seeded CDB frontier backs CardanoDatabase, never UNAVAILABLE");
      assertNotEquals(
          MithrilSignerLoop.TickOutcome.CARDANO_TRANSACTIONS_UNAVAILABLE,
          outcome,
          "the seeded CTx frontier backs CardanoTransactions, never UNAVAILABLE");
      built.get().close();
    }
  }

  // ------------------------------------------------------------------ args ---

  @Test
  void argsRequireDbDirAndACertificate() {
    assertThrows(
        IllegalArgumentException.class,
        () -> MithrilFrontierBootstrapMain.parseArgs(new String[] {"--cdb-certificate", "x"}));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            MithrilFrontierBootstrapMain.parseArgs(
                new String[] {"--db-dir", "/tmp/x", "--ctx-certificate", "y"}),
        "--ctx-store is required with --ctx-certificate");
    assertThrows(
        IllegalArgumentException.class,
        () -> MithrilFrontierBootstrapMain.parseArgs(new String[] {"--db-dir", "/tmp/x"}));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            MithrilFrontierBootstrapMain.parseArgs(
                new String[] {
                  "--db-dir", "/tmp/x", "--whatever", "y", "--cdb-certificate", "z"
                }));
  }

  @Test
  void cdbDigestListSourcesExcludeEachOther() {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            MithrilFrontierBootstrapMain.parseArgs(
                new String[] {
                  "--db-dir", "/tmp/x", "--cdb-certificate", "z",
                  "--cdb-digests-file", "/tmp/a", "--cdb-digests-url", "http://x"
                }));
  }

}
