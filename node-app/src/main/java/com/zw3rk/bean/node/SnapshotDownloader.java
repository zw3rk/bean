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
package com.zw3rk.bean.node;

import com.zw3rk.bean.diagnostics.snapshot.SnapshotBundleLoader;
import com.zw3rk.bean.node.mithril.AncillaryManifest;
import com.zw3rk.bean.node.mithril.CardanoDatabaseDigests;
import com.zw3rk.bean.node.mithril.MithrilAggregatorClient;
import com.zw3rk.bean.node.mithril.MithrilAncillaryVerifier;
import com.zw3rk.bean.node.mithril.MithrilArchive;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.List;
import java.util.Map;

/**
 * In-node Mithril snapshot download (ADR-0014): fetch the latest certified cardano-database
 * snapshot for a network, lay it out exactly where the boot path expects it, and re-verify it
 * fail-closed — replacing the external {@code mithril-client} binary in {@code fetch-snapshot.sh}.
 *
 * <p>Ancillary-first: bean loads the ledger {@code state} + {@code tables} and follows forward, so
 * we download only the <b>ancillary</b> archive (which also carries the {@code
 * ancillary_manifest.json} and the last immutable trio) — not the full immutable DB, and no {@code
 * utxo-hd snapshot-converter} (bean reads the restored mem-flavor directly). Trust anchors (the
 * genesis + ancillary vkeys) are <b>bundled</b> per-network as resources; the certificate chain,
 * digests, and manifest come from the aggregator. The layout produced is identical to {@code
 * fetch-snapshot.sh}'s, so the unchanged {@link MithrilSnapshotVerification#verify} re-verifies it
 * (and aborts on any failure).
 */
public final class SnapshotDownloader {

  private static final System.Logger LOG = System.getLogger(SnapshotDownloader.class.getName());

  private SnapshotDownloader() {}

  /** Per-network aggregator base URLs (Mithril's networks; bean's network names map to these). */
  private static final Map<String, String> AGGREGATORS =
      Map.of(
          "preview", "https://aggregator.pre-release-preview.api.mithril.network/aggregator",
          "preprod", "https://aggregator.release-preprod.api.mithril.network/aggregator",
          "mainnet", "https://aggregator.release-mainnet.api.mithril.network/aggregator");

  /**
   * Download + verify the latest certified snapshot for {@code network} into {@code dbRoot} (the
   * {@code db/<network>/db} directory the node loads from). Returns the ledger-state directory bean
   * should load. Fail-closed: throws {@link IOException} (or a verification exception) on any
   * problem, leaving a partial layout that a re-run overwrites.
   */
  public static Path download(String network, Path dbRoot) throws IOException {
    return download(network, dbRoot, null);
  }

  /**
   * As {@link #download(String, Path)}, for the artifact {@code artifactHash} instead of the newest
   * one when it is not null (an older beacon the CDN still serves). Verification is unchanged: the
   * boot path re-verifies that artifact's certificate chain fail-closed.
   */
  public static Path download(String network, Path dbRoot, String artifactHash) throws IOException {
    String aggregator = AGGREGATORS.get(network);
    if (aggregator == null) {
      throw new IllegalArgumentException(
          "unknown network '" + network + "' (expected preview/preprod/mainnet)");
    }
    MithrilAggregatorClient client = new MithrilAggregatorClient(aggregator);

    LOG.log(
        System.Logger.Level.INFO,
        artifactHash == null
            ? "⤓ resolving the latest certified " + network + " cardano-database snapshot…"
            : "⤓ resolving " + network + " cardano-database artifact " + artifactHash + "…");
    Map<String, Object> artifact =
        artifactHash == null
            ? client.latestCardanoDatabaseArtifact()
            : client.cardanoDatabaseArtifact(artifactHash);
    String certHash = str(artifact, "certificate_hash");
    Map<String, Object> beacon = map(artifact, "beacon");
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "  beacon: epoch=%s immutable=%s  merkle_root=%s",
            beacon.get("epoch"), beacon.get("immutable_file_number"), artifact.get("merkle_root")));

    Files.createDirectories(dbRoot);

    // ① the ledger-state ancillary → state + tables + ancillary_manifest.json (+ the tail
    // immutables)
    LOG.log(System.Logger.Level.INFO, "  ① downloading + extracting the ledger-state ancillary…");
    try (InputStream in = client.openArchive(locations(artifact, "ancillary"))) {
      MithrilArchive.extractTarZst(in, dbRoot);
    }

    // ② the per-immutable digests list → cardano-database-digests.json (the Merkle-root content
    // bind)
    LOG.log(System.Logger.Level.INFO, "  ② downloading the cardano-database digests…");
    try (InputStream in = client.openArchive(locations(artifact, "digests"))) {
      writeBytesRefusingSymlink(
          dbRoot.resolve("cardano-database-digests.json"), MithrilArchive.extractSingleTarZst(in));
    }

    // ③ the certificate chain (tip → genesis), persisted verbatim for the boot path to re-verify
    LOG.log(System.Logger.Level.INFO, "  ③ walking the certificate chain to genesis…");
    List<byte[]> chain = client.certificateChainRaw(certHash);
    writeJsonArray(chain, dbRoot.resolve("certificate-chain.json"));
    LOG.log(
        System.Logger.Level.INFO,
        String.format("     %d certificates → certificate-chain.json", chain.size()));

    // ④ the bundled trust anchors (pinned in the binary — the genesis vkey is the trust root)
    copyBundledResource(
        "/mithril/vkeys/" + network + "/genesis.vkey", dbRoot.resolve("genesis.vkey"));
    copyBundledResource(
        "/mithril/vkeys/" + network + "/ancillary.vkey", dbRoot.resolve("ancillary.vkey"));

    // ⑤ native-free early sanity: the digests must reproduce the artifact's (stake-signed) Merkle
    // root — pure SHA-256/Blake2s/MMR (no libsodium/blst), so the download tool needs no native
    // libs.
    // The FULL chain-of-trust (STM BLS + Ed25519) is re-verified fail-closed at boot (`make node`,
    // which already resolves the native libs) — the download is untrusted plumbing by design.
    String recomputed =
        CardanoDatabaseDigests.rootHex(
            Files.readAllBytes(dbRoot.resolve("cardano-database-digests.json")));
    String signed = str(artifact, "merkle_root");
    if (!recomputed.equals(signed)) {
      throw new IOException(
          "downloaded digests do not reproduce the certified Merkle root (recomputed "
              + recomputed
              + " vs signed "
              + signed
              + ") — corrupt or mismatched download; re-run");
    }

    Path ledgerDir = signedLedgerDir(dbRoot);
    LOG.log(System.Logger.Level.INFO, "✓ downloaded + content-checked: " + ledgerDir);
    LOG.log(
        System.Logger.Level.INFO,
        "  the node re-verifies the full Mithril chain-of-trust (STM BLS + Ed25519) fail-closed at"
            + " boot — `make node`.");
    return ledgerDir;
  }

  // --- layout helpers ---------------------------------------------------------------------------

  /**
   * Write {@code bytes} to {@code target} without following a pre-planted symlink — the same threat
   * model the extractor one call earlier refuses ({@code MithrilArchive}: a directory that persists
   * between runs). A re-run overwrites a regular file, as before.
   */
  static void writeBytesRefusingSymlink(Path target, byte[] bytes) throws IOException {
    if (Files.isSymbolicLink(target)) {
      throw new IOException("refusing to write over a symlink at " + target);
    }
    Files.deleteIfExists(target);
    Files.write(target, bytes, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
  }

  /** Concatenate raw JSON objects into a JSON array file: {@code [obj0,obj1,…]}. */
  private static void writeJsonArray(List<byte[]> rawObjects, Path path) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write('[');
    for (int i = 0; i < rawObjects.size(); i++) {
      if (i > 0) {
        out.write(',');
      }
      out.write(rawObjects.get(i));
    }
    out.write(']');
    writeBytesRefusingSymlink(path, out.toByteArray());
  }

  private static void copyBundledResource(String resource, Path target) throws IOException {
    try (InputStream in = SnapshotDownloader.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IOException("bundled trust anchor missing from the jar: " + resource);
      }
      Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
    }
  }

  /** Select only the highest exact state/tables pair authenticated by the signed manifest. */
  static Path signedLedgerDir(Path dbRoot) throws IOException {
    AncillaryManifest manifest =
        AncillaryManifest.parse(
            MithrilArchive.readBoundedRegularFile(
                dbRoot.resolve("ancillary_manifest.json"),
                MithrilSnapshotVerification.maxMetadataBytes(),
                "ancillary_manifest.json"));
    MithrilAncillaryVerifier verifier =
        MithrilAncillaryVerifier.fromVkeyFile(dbRoot.resolve("ancillary.vkey"));
    SnapshotBundleLoader.VerifiedBundle verified = verifier.verifyLatestSnapshot(dbRoot, manifest);
    return verified.stateFile().getParent();
  }

  // --- typed JSON accessors (DiagnosticsJson returns Map/List/String/Long/…)
  // ------------------------

  @SuppressWarnings("unchecked")
  private static Map<String, Object> map(Map<String, Object> obj, String key) throws IOException {
    if (obj.get(key) instanceof Map<?, ?> m) {
      return (Map<String, Object>) m;
    }
    throw new IOException("artifact field '" + key + "' is not an object");
  }

  private static List<?> locations(Map<String, Object> artifact, String key) throws IOException {
    if (map(artifact, key).get("locations") instanceof List<?> l) {
      return l;
    }
    throw new IOException("artifact." + key + ".locations missing");
  }

  private static String str(Map<String, Object> obj, String key) throws IOException {
    if (obj.get(key) instanceof String s) {
      return s;
    }
    throw new IOException("artifact field '" + key + "' is not a string");
  }
}
