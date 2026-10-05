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
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.HexFormat;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * Read-only check of the two Mithril stores against certified roots (S2e). It compares {@code
 * cdb-digests.bin}'s Merkle root and {@code ctx-ranges.bin}'s MMR root with the roots of
 * chain-verified aggregator certificates ({@link CertifiedRoots}).
 *
 * <pre>
 *   --network &lt;net&gt;     mainnet|preprod|preview (default mainnet)
 *   --dir &lt;directory&gt;   holds ctx-ranges.bin(+.ckpt) and cdb-digests.bin(+.crc) (required)
 *   --aggregator &lt;url&gt;  default: the network's public aggregator
 *   --ctx-certificate &lt;hash&gt;  verify against this CardanoTransactions certificate
 *   --cdb-certificate &lt;hash&gt;  verify against this CardanoDatabase certificate
 * </pre>
 *
 * <p>With {@code --ctx-certificate} / {@code --cdb-certificate} the named certificate is fetched by
 * hash instead of picked from the listing. This is the only way to verify a CardanoTransactions
 * store: a store settles at most at the ImmutableDb tip (k blocks behind the chain tip), while the
 * aggregator lists only its 20 newest certificates, which are always newer (S2e).
 *
 * <p>The stores are copied to a scratch directory and opened there, so nothing in {@code --dir} is
 * modified and a running node's files are not locked. Per store the tool takes the newest listed
 * certificate the store covers (CDB: immutable file number below {@code contiguousFrom0}; CTx:
 * {@code blockNumber + 1 <= settledEnd}), checks its certificate chain down to the bundled genesis
 * key, and compares roots. It prints one verdict line per store, and a {@code RESULT} line. Exit
 * code 0 means both roots match; 1 means any mismatch, any store that is absent, refused on open,
 * or covers no listed certificate (NOT VERIFIED), or a chain that fails; 2 means bad arguments.
 */
public final class MithrilStoreVerifyMain {

  private MithrilStoreVerifyMain() {}

  record Args(
      String network, Path dir, String aggregator, String ctxCertificate, String cdbCertificate) {
    Args(String network, Path dir, String aggregator) {
      this(network, dir, aggregator, null, null);
    }
  }

  static Args parseArgs(String[] args) {
    String network = "mainnet";
    Path dir = null;
    String aggregator = null;
    String ctxCertificate = null;
    String cdbCertificate = null;
    for (int i = 0; i < args.length; i++) {
      if (i + 1 >= args.length && args[i].startsWith("--")) {
        throw new IllegalArgumentException(args[i] + " requires a value");
      }
      switch (args[i]) {
        case "--network" -> network = args[++i];
        case "--dir" -> dir = Path.of(args[++i]);
        case "--aggregator" -> aggregator = args[++i];
        case "--ctx-certificate" -> ctxCertificate = args[++i];
        case "--cdb-certificate" -> cdbCertificate = args[++i];
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    if (dir == null) {
      throw new IllegalArgumentException("--dir is required");
    }
    return new Args(network, dir, aggregator, ctxCertificate, cdbCertificate);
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
      err.println("MithrilStoreVerifyMain: " + e.getMessage());
      return 2;
    }
    CertifiedRoots roots;
    try {
      roots = CertifiedRoots.forNetwork(a.network(), a.aggregator());
    } catch (IllegalArgumentException | IOException e) {
      err.println("MithrilStoreVerifyMain: " + e.getMessage());
      return 2;
    }
    return run(a, roots, out);
  }

  /** The verification itself, over an injected {@link CertifiedRoots} (tests use a fake). */
  static int run(Args a, CertifiedRoots roots, PrintStream out) {
    out.println(
        "MithrilStoreVerifyMain: network=" + a.network() + " dir=" + a.dir() + " (read-only)");
    int magic = (int) NetworkTarget.resolve(a.network()).magic();
    Path scratch = null;
    boolean ok;
    try {
      scratch = Files.createTempDirectory("bean-mithril-verify-");
      boolean cdb = verifyCdb(a.dir(), scratch, magic, roots, a.cdbCertificate(), out);
      boolean ctx = verifyCtx(a.dir(), scratch, magic, roots, a.ctxCertificate(), out);
      ok = cdb && ctx;
    } catch (IOException e) {
      out.println("RESULT: NOT VERIFIED (scratch directory: " + e.getMessage() + ")");
      return 1;
    } finally {
      deleteQuietly(scratch);
    }
    out.println(ok ? "RESULT: VERIFIED" : "RESULT: NOT VERIFIED");
    return ok ? 0 : 1;
  }

  private static boolean verifyCdb(
      Path dir, Path scratch, int magic, CertifiedRoots roots, String cert, PrintStream out) {
    String label = "CardanoDatabase: ";
    try {
      if (!copyIfPresent(dir, scratch, "cdb-digests.bin", "cdb-digests.bin.crc")) {
        out.println(label + "NOT VERIFIED: cdb-digests.bin not found in " + dir);
        return false;
      }
      return verifyCdbCopy(scratch, magic, roots, cert, out, label);
    } catch (IOException | RuntimeException e) {
      out.println(label + "NOT VERIFIED: " + e.getMessage());
      return false;
    }
  }

  private static boolean verifyCdbCopy(
      Path scratch,
      int magic,
      CertifiedRoots roots,
      String certHash,
      PrintStream out,
      String label) {
    try (FileImmutableDigestCache cache = FileImmutableDigestCache.open(scratch, magic)) {
      long covered = cache.contiguousFrom0();
      Optional<CertifiedRoots.Certified> cert =
          certHash != null
              ? roots.cdbByCertificate(certHash, covered)
              : roots.newestCdbWithin(covered);
      if (cert.isEmpty()) {
        out.println(
            label
                + "NOT VERIFIED: the store covers immutable files 0.."
                + (covered - 1)
                + (certHash != null
                    ? " but certificate " + certHash + " is for a later immutable file"
                    : " and no listed CardanoDatabase certificate is at or below that"
                        + " (pass --cdb-certificate <hash> of an older one)"));
        return false;
      }
      CertifiedRoots.Certified c = cert.get();
      String own = HexFormat.of().formatHex(cache.merkleRoot(c.number()));
      return report(out, label, "immutable file " + c.number(), own, c);
    } catch (MithrilVerificationException e) {
      out.println(label + "NOT VERIFIED: certificate check failed: " + e.getMessage());
      return false;
    } catch (IOException | RuntimeException e) {
      out.println(label + "NOT VERIFIED: " + e.getMessage());
      return false;
    }
  }

  private static boolean verifyCtx(
      Path dir, Path scratch, int magic, CertifiedRoots roots, String cert, PrintStream out) {
    String label = "CardanoTransactions: ";
    try {
      if (!copyIfPresent(dir, scratch, "ctx-ranges.bin", "ctx-ranges.ckpt")) {
        out.println(label + "NOT VERIFIED: ctx-ranges.bin not found in " + dir);
        return false;
      }
      return verifyCtxCopy(scratch, magic, roots, cert, out, label);
    } catch (IOException | RuntimeException e) {
      out.println(label + "NOT VERIFIED: " + e.getMessage());
      return false;
    }
  }

  private static boolean verifyCtxCopy(
      Path scratch,
      int magic,
      CertifiedRoots roots,
      String certHash,
      PrintStream out,
      String label) {
    try (TxRangeRootStoreFile store = TxRangeRootStoreFile.open(scratch, magic)) {
      long settled = store.settledEnd();
      Optional<CertifiedRoots.Certified> cert =
          certHash != null
              ? roots.ctxByCertificate(certHash, settled)
              : roots.newestCtxWithin(settled);
      if (cert.isEmpty()) {
        out.println(
            label
                + "NOT VERIFIED: the store settles blocks below "
                + settled
                + (certHash != null
                    ? " but the signed block number of certificate " + certHash + " is above that"
                    : " and no listed CardanoTransactions certificate is at or below that"
                        + " (the listed ones are newer than any settled store; pass"
                        + " --ctx-certificate <hash> of an older one)"));
        return false;
      }
      CertifiedRoots.Certified c = cert.get();
      Optional<byte[]> own = CtxMessageBuilder.rootCoveredBySettled(store, c.number(), settled);
      if (own.isEmpty()) {
        out.println(label + "NOT VERIFIED: block " + c.number() + " is not covered by the store");
        return false;
      }
      return report(out, label, "block " + c.number(), HexFormat.of().formatHex(own.get()), c);
    } catch (MithrilVerificationException e) {
      out.println(label + "NOT VERIFIED: certificate check failed: " + e.getMessage());
      return false;
    } catch (IOException | RuntimeException e) {
      out.println(label + "NOT VERIFIED: " + e.getMessage());
      return false;
    }
  }

  private static boolean report(
      PrintStream out, String label, String at, String own, CertifiedRoots.Certified c) {
    if (own.equals(c.rootHex())) {
      out.println(
          label
              + "VERIFIED at "
              + at
              + " (epoch "
              + c.epoch()
              + "): root "
              + own
              + " equals the certified root of certificate "
              + c.certificateHash()
              + " (chain of "
              + c.chainLength()
              + " certificates verified to the genesis key)");
      return true;
    }
    out.println(
        label
            + "MISMATCH at "
            + at
            + ": store root "
            + own
            + " but certified root "
            + c.rootHex()
            + " (certificate "
            + c.certificateHash()
            + ")");
    return false;
  }

  /** Copies the named files that exist; true when the first (the data file) exists. */
  private static boolean copyIfPresent(Path from, Path to, String data, String companion)
      throws IOException {
    {
      Path d = from.resolve(data);
      if (!Files.isRegularFile(d)) {
        return false;
      }
      Files.copy(d, to.resolve(data), StandardCopyOption.REPLACE_EXISTING);
      Path c = from.resolve(companion);
      if (Files.isRegularFile(c)) {
        Files.copy(c, to.resolve(companion), StandardCopyOption.REPLACE_EXISTING);
      }
      return true;
    }
  }

  private static void deleteQuietly(Path dir) {
    if (dir == null) {
      return;
    }
    try (Stream<Path> s = Files.walk(dir)) {
      for (Path p : (Iterable<Path>) s.sorted(java.util.Comparator.reverseOrder())::iterator) {
        Files.deleteIfExists(p);
      }
    } catch (IOException ignored) {
      // scratch under java.io.tmpdir; the OS cleans it
    }
  }
}
