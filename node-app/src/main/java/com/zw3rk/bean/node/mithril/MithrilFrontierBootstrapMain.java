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

import com.zw3rk.bean.node.NetworkTarget;
import com.zw3rk.bean.node.mithril.history.DigestList;
import com.zw3rk.bean.node.mithril.history.MithrilHistoryBackfillMain;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * One-shot, fail-closed bootstrap of the additive signing frontiers ({@code
 * lode/plan/2026-12-05-mithril-additive-signing.md} §3.2–§3.3): seeds {@code cdb-frontier.bin} /
 * {@code cdb-frontier.ckpt} from the certified digest list at a CardanoDatabase certificate, and/or
 * {@code ctx-frontier.bin} / {@code ctx-frontier.ckpt} from a verified {@code ctx-ranges.bin}
 * prefix at a CardanoTransactions certificate.
 *
 * <pre>
 *   --network &lt;net&gt;          mainnet|preprod|preview (default mainnet)
 *   --aggregator &lt;url&gt;       default: the network's public aggregator
 *   --db-dir &lt;dir&gt;           the node's Mithril dir receiving the frontier files (required)
 *   --cdb-certificate &lt;hash&gt; bootstrap the CardanoDatabase frontier at this certificate
 *   --cdb-digests-file &lt;file&gt; digest list source (default: fetch the aggregator's
 *                            {@code /artifact/cardano-database/digests})
 *   --cdb-digests-url &lt;url&gt;  fetch the digest list from this URL instead
 *   --ctx-certificate &lt;hash&gt; bootstrap the CardanoTransactions frontier at this certificate
 *   --ctx-store &lt;dir&gt;        dir holding the verified ctx-ranges.bin (+.ckpt) prefix
 *                            (required with --ctx-certificate)
 * </pre>
 *
 * <p>At least one of {@code --cdb-certificate} / {@code --ctx-certificate} is required. Every
 * seeded root is proven against the aggregator's chain-verified certificate <b>before</b> any
 * frontier file is written: the digest list's MMR root must equal the CardanoDatabase
 * certificate's signed {@code cardano_database_merkle_root} (at the list's last chunk, bound to
 * the certificate's beacon), and the prefix store's MMR root at the CardanoTransactions
 * certificate's signed block must equal its signed {@code cardano_transactions_merkle_root}. Any
 * mismatch, gap, missing certificate, or uncovered block fails closed — nothing is written. A
 * post-write re-open re-proves the written files before the tool reports success; a post-write
 * disagreement deletes the files it just created and still exits 1. An existing frontier is never
 * overwritten (delete it explicitly to re-bootstrap).
 *
 * <p>Exit code 0 means every requested frontier verified and was written; 1 means any mismatch,
 * gap, missing input, or verification failure; 2 means bad arguments.
 */
public final class MithrilFrontierBootstrapMain {

  private MithrilFrontierBootstrapMain() {}

  record Args(
      String network,
      String aggregator,
      Path dbDir,
      String cdbCertificate,
      Path cdbDigestsFile,
      String cdbDigestsUrl,
      String ctxCertificate,
      Path ctxStore) {}

  static Args parseArgs(String[] args) {
    String network = "mainnet";
    String aggregator = null;
    Path dbDir = null;
    String cdbCertificate = null;
    Path cdbDigestsFile = null;
    String cdbDigestsUrl = null;
    String ctxCertificate = null;
    Path ctxStore = null;
    for (int i = 0; i < args.length; i++) {
      if (i + 1 >= args.length && args[i].startsWith("--")) {
        throw new IllegalArgumentException(args[i] + " requires a value");
      }
      switch (args[i]) {
        case "--network" -> network = args[++i];
        case "--aggregator" -> aggregator = args[++i];
        case "--db-dir" -> dbDir = Path.of(args[++i]);
        case "--cdb-certificate" -> cdbCertificate = args[++i];
        case "--ctx-certificate" -> ctxCertificate = args[++i];
        case "--cdb-digests-file" -> cdbDigestsFile = Path.of(args[++i]);
        case "--cdb-digests-url" -> cdbDigestsUrl = args[++i];
        case "--ctx-store" -> ctxStore = Path.of(args[++i]);
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    if (dbDir == null) {
      throw new IllegalArgumentException("--db-dir is required");
    }
    if (cdbCertificate == null && ctxCertificate == null) {
      throw new IllegalArgumentException(
          "at least one of --cdb-certificate / --ctx-certificate is required");
    }
    if (ctxCertificate != null && ctxStore == null) {
      throw new IllegalArgumentException("--ctx-store is required with --ctx-certificate");
    }
    if (cdbDigestsFile != null && cdbDigestsUrl != null) {
      throw new IllegalArgumentException(
          "--cdb-digests-file and --cdb-digests-url exclude each other");
    }
    return new Args(
        network, aggregator, dbDir, cdbCertificate, cdbDigestsFile, cdbDigestsUrl, ctxCertificate,
        ctxStore);
  }

  public static void main(String[] args) {
    System.exit(run(args, System.out, System.err));
  }

  static int run(String[] argv, PrintStream out, PrintStream err) {
    Args a;
    try {
      a = parseArgs(argv);
      NetworkTarget.resolve(a.network());
    } catch (IllegalArgumentException e) {
      err.println("MithrilFrontierBootstrapMain: " + e.getMessage());
      return 2;
    }
    int magic = (int) NetworkTarget.resolve(a.network()).magic();
    CertifiedRoots roots;
    try {
      roots = CertifiedRoots.forNetwork(a.network(), a.aggregator());
    } catch (IllegalArgumentException | IOException e) {
      err.println("MithrilFrontierBootstrapMain: " + e.getMessage());
      return 2;
    }
    boolean ok = true;
    if (a.cdbCertificate() != null) {
      ok &= bootstrapCdbLive(a, magic, roots, out);
    }
    if (a.ctxCertificate() != null) {
      ok &= bootstrapCtxLive(a, magic, roots, out);
    }
    out.println(ok ? "RESULT: FRONTIERS BOOTSTRAPPED" : "RESULT: BOOTSTRAP REFUSED");
    return ok ? 0 : 1;
  }

  private static boolean bootstrapCdbLive(
      Args a, int magic, CertifiedRoots roots, PrintStream out) {
    String label = "CardanoDatabase frontier: ";
    try {
      byte[] digestsJson = readDigests(a, roots, out);
      Optional<CertifiedRoots.Certified> cert =
          roots.cdbByCertificate(a.cdbCertificate(), Long.MAX_VALUE);
      if (cert.isEmpty()) {
        // Unreachable for a real beacon (any immutable file number is below Long.MAX_VALUE);
        // kept as a fail-closed branch rather than an assumption.
        out.println(label + "REFUSED: aggregator has no CardanoDatabase certificate "
            + a.cdbCertificate());
        return false;
      }
      CertifiedRoots.Certified seeded = bootstrapCdb(a.dbDir(), magic, digestsJson, cert.get());
      out.println(label + "SEEDED at chunk " + seeded.number() + " (certificate "
          + seeded.certificateHash() + ", chain of " + seeded.chainLength()
          + " certificates verified to the genesis key)");
      return true;
    } catch (MithrilVerificationException e) {
      out.println(label + "REFUSED: certificate check failed: " + e.getMessage());
      return false;
    } catch (IOException | RuntimeException e) {
      out.println(label + "REFUSED: " + e.getMessage());
      return false;
    }
  }

  private static byte[] readDigests(Args a, CertifiedRoots roots, PrintStream out)
      throws IOException {
    if (a.cdbDigestsFile() != null) {
      out.println("digest list: reading " + a.cdbDigestsFile());
      return Files.readAllBytes(a.cdbDigestsFile());
    }
    String url = a.cdbDigestsUrl();
    if (url == null) {
      String aggregator =
          a.aggregator() != null ? a.aggregator() : CertifiedRoots.defaultAggregator(a.network());
      url = aggregator.replaceAll("/+$", "") + "/artifact/cardano-database/digests";
    }
    out.println("digest list: fetching " + url);
    try {
      return MithrilHistoryBackfillMain.fetchDigests(url);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("interrupted while fetching the digest list", e);
    }
  }

  private static boolean bootstrapCtxLive(
      Args a, int magic, CertifiedRoots roots, PrintStream out) {
    String label = "CardanoTransactions frontier: ";
    Path scratch = null;
    try {
      scratch = Files.createTempDirectory("bean-mithril-frontier-");
      copyIfPresent(a.ctxStore(), scratch, "ctx-ranges.bin");
      copyIfPresent(a.ctxStore(), scratch, "ctx-ranges.ckpt");
      TxRangeRootStoreFile prefix;
      try {
        prefix = TxRangeRootStoreFile.open(scratch, magic);
      } catch (IOException | RuntimeException e) {
        out.println(label + "REFUSED: cannot open the prefix store in " + a.ctxStore()
            + ": " + e.getMessage());
        return false;
      }
      try (prefix) {
        Optional<CertifiedRoots.Certified> cert =
            roots.ctxByCertificate(a.ctxCertificate(), Long.MAX_VALUE);
        if (cert.isEmpty()) {
          // Unreachable for a real block number (any bn + 1 is below Long.MAX_VALUE);
          // kept as a fail-closed branch rather than an assumption.
          out.println(label + "REFUSED: aggregator has no CardanoTransactions certificate "
              + a.ctxCertificate());
          return false;
        }
        CertifiedRoots.Certified seeded = bootstrapCtx(a.dbDir(), magic, prefix, cert.get());
        out.println(label + "SEEDED at block " + seeded.number() + " (certificate "
            + seeded.certificateHash() + ", chain of " + seeded.chainLength()
            + " certificates verified to the genesis key)");
        return true;
      }
    } catch (MithrilVerificationException e) {
      out.println(label + "REFUSED: certificate check failed: " + e.getMessage());
      return false;
    } catch (IOException | RuntimeException e) {
      out.println(label + "REFUSED: " + e.getMessage());
      return false;
    } finally {
      deleteQuietly(scratch);
    }
  }

  /**
   * Seed the CardanoDatabase frontier in {@code dbDir} from the certified digest list at {@code
   * cert} (already chain-verified by {@link CertifiedRoots}): the list's MMR root must equal the
   * certificate's signed root <b>and</b> the list must end exactly at the certificate's beacon, or
   * nothing is written. Returns the certificate the frontier chains off.
   */
  static CertifiedRoots.Certified bootstrapCdb(
      Path dbDir, int magic, byte[] digestsJson, CertifiedRoots.Certified cert)
      throws IOException {
    if (cert.kind() != SignedEntityKind.CARDANO_DATABASE) {
      throw new IllegalArgumentException(
          "certificate " + cert.certificateHash() + " is not a CardanoDatabase certificate");
    }
    String listRoot;
    try {
      listRoot = CardanoDatabaseDigests.rootHex(digestsJson);
    } catch (RuntimeException e) {
      throw new IOException("the digest list is malformed: " + e.getMessage(), e);
    }
    if (!listRoot.equals(cert.rootHex())) {
      throw new IOException(
          "the digest list's Merkle root " + listRoot + " does not equal the certified root "
              + cert.rootHex() + " of certificate " + cert.certificateHash()
              + " — refusing (fail closed)");
    }
    Map<String, String> digests;
    try {
      digests = DigestList.parse(digestsJson);
    } catch (RuntimeException e) {
      throw new IOException("the digest list is malformed: " + e.getMessage(), e);
    }
    long baseEnd = lastChunkInDigests(digests) + 1;
    if (cert.number() != baseEnd - 1) {
      throw new IOException(
          "the digest list ends at immutable file " + (baseEnd - 1) + " but certificate "
              + cert.certificateHash() + " is for immutable file " + cert.number()
              + " — refusing (fail closed)");
    }
    List<MithrilMmr.Peak> peaks;
    try {
      peaks = CardanoDatabaseFrontier.basePeaksFromDigests(digests, baseEnd);
    } catch (RuntimeException e) {
      throw new IOException("the digest list has a gap or a malformed entry: " + e.getMessage(), e);
    }
    try (CardanoDatabaseFrontier frontier =
        CardanoDatabaseFrontier.bootstrap(dbDir, magic, baseEnd, peaks)) {
      // The bootstrap call above wrote the files; the try-with-resources only closes the handle.
    }
    CardanoDatabaseFrontier check;
    try {
      check = CardanoDatabaseFrontier.open(dbDir, magic);
    } catch (IOException | RuntimeException e) {
      // The re-open itself failed after a successful bootstrap: the files on disk may be
      // complete, but an unverifiable bootstrap is worthless — remove them fail-closed.
      deleteFrontierFiles(dbDir, true);
      throw new IOException(
          "the written frontier does not re-open and verify (files deleted): " + e.getMessage(),
          e);
    }
    try (check) {
      String written = HexFormat.of().formatHex(check.merkleRoot(baseEnd - 1));
      if (!written.equals(cert.rootHex())) {
        deleteFrontierFiles(dbDir, true);
        throw new IOException(
            "the written frontier's root " + written + " does not refold to the certified root "
                + cert.rootHex() + " — the files were deleted, refusing (fail closed)");
      }
    }
    return cert;
  }

  /**
   * Seed the CardanoTransactions frontier in {@code dbDir} from the verified {@code prefix} store
   * at {@code cert} (already chain-verified by {@link CertifiedRoots}): the prefix's MMR root at
   * the certificate's signed block must equal the certificate's signed root, or nothing is
   * written. The frontier starts at the prefix tip ({@code settledEnd}, always grid-aligned), so
   * the node keeps appending from exactly where the verified prefix ends — a pruned node can never
   * fill a gap it drops, so dropping the tail is not an option. Returns the certificate the
   * frontier chains off.
   *
   * <p>The certificate anchors the prefix at its signed block; windows above that block are trusted
   * through the prefix's own provenance ({@code --ctx-store} must be the history-backfill output,
   * whose every range decodes from digest-verified archives), never re-derived here. The
   * post-write check proves the written files re-derive exactly the verified prefix state (same
   * tip, same peak list).
   */
  static CertifiedRoots.Certified bootstrapCtx(
      Path dbDir, int magic, TxRangeRootStore prefix, CertifiedRoots.Certified cert)
      throws IOException {
    if (cert.kind() != SignedEntityKind.CARDANO_TRANSACTIONS) {
      throw new IllegalArgumentException(
          "certificate " + cert.certificateHash() + " is not a CardanoTransactions certificate");
    }
    long settled = prefix.settledEnd();
    if (settled < 0 || settled % TxRangeRootStore.BLOCK_RANGE_LENGTH != 0) {
      throw new IOException(
          "the prefix store settles blocks below " + settled
              + " (not grid-aligned) — refusing (fail closed)");
    }
    if (cert.number() < 0 || cert.number() + 1 > settled) {
      throw new IOException(
          "the prefix store settles blocks below " + settled
              + " but the certified block number of certificate " + cert.certificateHash()
              + " is " + cert.number() + " — refusing (fail closed)");
    }
    Optional<byte[]> own = CtxMessageBuilder.rootCoveredBySettled(prefix, cert.number(), settled);
    if (own.isEmpty()) {
      throw new IOException(
          "block " + cert.number() + " is not covered by the prefix store — refusing"
              + " (fail closed)");
    }
    String ownHex = HexFormat.of().formatHex(own.get());
    if (!ownHex.equals(cert.rootHex())) {
      throw new IOException(
          "the prefix store's root " + ownHex + " at block " + cert.number()
              + " does not equal the certified root " + cert.rootHex() + " of certificate "
              + cert.certificateHash() + " — refusing (fail closed)");
    }
    // Record-derived (never checkpoint-derived): the base peaks refold from the same records the
    // root check above just anchored to the certificate.
    List<MithrilMmr.Peak> base = new ArrayList<>();
    for (TxRangeRootStore.Peak p : prefix.rebuildPeaksAt(settled)) {
      base.add(new MithrilMmr.Peak(p.height(), p.root()));
    }
    try (CardanoTransactionsFrontier frontier =
        CardanoTransactionsFrontier.bootstrap(dbDir, magic, settled, base)) {
      // The bootstrap call above wrote the files; the try-with-resources only closes the handle.
    }
    CardanoTransactionsFrontier check;
    try {
      check = CardanoTransactionsFrontier.open(dbDir, magic);
    } catch (IOException | RuntimeException e) {
      deleteFrontierFiles(dbDir, false);
      throw new IOException(
          "the written frontier does not re-open and verify (files deleted): " + e.getMessage(),
          e);
    }
    try (check) {
      // The frontier holds no history below its base, so the old certificate's root is not
      // re-provable from it — what IS provable is exact state identity with the verified prefix.
      if (check.settledEnd() != settled || !check.peaks().equals(prefix.peaks())) {
        deleteFrontierFiles(dbDir, false);
        throw new IOException(
            "the written frontier's peaks do not equal the verified prefix peaks at blocks below "
                + settled + " — the files were deleted, refusing (fail closed)");
      }
    }
    return cert;
  }

  /** The highest {@code NNNNN} chunk number in the digest map; -1 when the map covers nothing. */
  private static long lastChunkInDigests(Map<String, String> digests) {
    long last = -1;
    for (String name : digests.keySet()) {
      int dot = name.indexOf('.');
      if (dot <= 0) {
        continue;
      }
      try {
        long n = Long.parseLong(name, 0, dot, 10);
        if (n > last) {
          last = n;
        }
      } catch (NumberFormatException ignored) {
        // Non-immutable entries never occur in a certified list (basePeaksFromDigests refuses
        // them); skipped here so the beacon check names the real disagreement.
      }
    }
    return last;
  }

  private static void copyIfPresent(Path from, Path to, String name) throws IOException {
    Path src = from.resolve(name);
    if (Files.isRegularFile(src)) {
      Files.copy(src, to.resolve(name), StandardCopyOption.REPLACE_EXISTING);
    }
  }

  /** Delete the frontier files this tool may have created (true = CDB, false = CTx). */
  private static void deleteFrontierFiles(Path dbDir, boolean cdb) {
    try {
      if (cdb) {
        Files.deleteIfExists(dbDir.resolve(CardanoDatabaseFrontier.DATA_NAME));
        Files.deleteIfExists(dbDir.resolve(CardanoDatabaseFrontier.CKPT_NAME));
      } else {
        Files.deleteIfExists(dbDir.resolve(CardanoTransactionsFrontier.DATA_NAME));
        Files.deleteIfExists(dbDir.resolve(CardanoTransactionsFrontier.CKPT_NAME));
      }
    } catch (IOException ignored) {
      // Best effort: the error below already names the refusal; a leftover is caught by the
      // next open's fail-closed checks, never silently trusted.
    }
  }

  private static void deleteQuietly(Path dir) {
    if (dir == null) {
      return;
    }
    try (var s = Files.walk(dir)) {
      for (Path p : (Iterable<Path>) s.sorted(java.util.Comparator.reverseOrder())::iterator) {
        Files.deleteIfExists(p);
      }
    } catch (IOException ignored) {
      // Scratch under java.io.tmpdir; the OS cleans it.
    }
  }
}
