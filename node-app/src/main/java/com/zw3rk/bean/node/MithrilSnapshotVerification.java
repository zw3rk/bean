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

import com.zw3rk.bean.diagnostics.mithril.MithrilCertificate;
import com.zw3rk.bean.diagnostics.mithril.MithrilCertificateChain;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotBundleLoader;
import com.zw3rk.bean.node.mithril.AncillaryManifest;
import com.zw3rk.bean.node.mithril.CardanoDatabaseDigests;
import com.zw3rk.bean.node.mithril.MithrilAncillaryVerifier;
import com.zw3rk.bean.node.mithril.MithrilArchive;
import com.zw3rk.bean.node.mithril.MithrilVerificationException;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Optional;

/**
 * Bootstrap-time Mithril snapshot verification (ADR-0013 track 1, Tier 1): before bean trusts a
 * ledger snapshot, verify the Mithril ancillary Ed25519 signature over the {@code state}/{@code
 * tables} files it loads.
 *
 * <p>Policy:
 *
 * <ul>
 *   <li>{@link VerificationPolicy#STRICT} — public-network producer mode, plus public followers
 *       under the enforce posture, where the roots are also pinned to Bean's bundled keys (F4,
 *       {@link EnforcementPosture#resolvePinnedSnapshotRoots}; kill-switch {@code
 *       -Dcardano.bean.snapshot-roots.enforce=false}); missing or mismatched trust artifacts abort
 *       startup before snapshot bytes are loaded. CON-10: a STRICT boot with unpinned roots still
 *       enforces the full layout, but the vkeys it checks are the snapshot's own on-disk files
 *       (TOFU) — the pass is logged and bannered as a warning, never a clean STRICT pass.
 *   <li>{@link VerificationPolicy#WARN_ONLY} — non-public/dev flows; missing optional artifacts
 *       warn loudly while preserving legacy hand-built snapshot workflows.
 *   <li>{@link VerificationPolicy#INSECURE_DEV_OVERRIDE} — skip entirely for dev/test snapshots,
 *       logged loudly. Protected public-network nodes can reach this only through an additional
 *       explicit environment override in {@link NodeBootstrap#snapshotVerificationPolicy}.
 *   <li>an {@code ancillary_manifest.json} found (in the snapshot dir or an ancestor) is verified
 *       against its {@code ancillary.vkey} — any failure (bad signature, file mismatch, missing
 *       file, missing key) <b>aborts the boot</b>;
 *   <li>certificate chain, beacon binding, and cardano-database digests are required in strict mode
 *       and warning-only otherwise.
 * </ul>
 *
 * The manifest's file paths are relative to the directory the manifest sits in (the unpacked
 * ancillary base), so that directory is used as the verification base.
 */
final class MithrilSnapshotVerification {

  private static final System.Logger LOG =
      System.getLogger(MithrilSnapshotVerification.class.getName());

  private static final String MANIFEST = "ancillary_manifest.json";
  private static final String DEFAULT_VKEY = "ancillary.vkey";

  private MithrilSnapshotVerification() {}

  static long maxMetadataBytes() {
    return Long.getLong("cardano.bean.mithril.verify.maxMetadataBytes", 64L * 1024 * 1024);
  }

  enum VerificationPolicy {
    WARN_ONLY(false, false),
    STRICT(true, false),
    INSECURE_DEV_OVERRIDE(false, true);

    private final boolean strict;
    private final boolean insecureOverride;

    VerificationPolicy(boolean strict, boolean insecureOverride) {
      this.strict = strict;
      this.insecureOverride = insecureOverride;
    }

    boolean strict() {
      return strict;
    }

    boolean insecureOverride() {
      return insecureOverride;
    }
  }

  static SnapshotBundleLoader.VerifiedBundle verify(
      Path snapshotState, Path vkeyOverride, VerificationPolicy policy) throws IOException {
    return verify(snapshotState, vkeyOverride, policy, null);
  }

  static SnapshotBundleLoader.VerifiedBundle verify(
      Path snapshotState, Path vkeyOverride, VerificationPolicy policy, String pinnedNetwork)
      throws IOException {
    Path snapshotDir = Files.isDirectory(snapshotState) ? snapshotState : snapshotState.getParent();
    if (policy.insecureOverride()) {
      LOG.log(
          System.Logger.Level.INFO,
          "⚠ Mithril snapshot verification SKIPPED by explicit dev/test override"
              + " (--insecure-snapshot) — the snapshot is trusted unverified");
      return SnapshotBundleLoader.unverifiedSelection(snapshotState);
    }
    if (snapshotDir == null) {
      unverified("snapshot path has no directory", policy);
      return SnapshotBundleLoader.unverifiedSelection(snapshotState);
    }
    if (policy.strict()) {
      requireCompleteLayout(snapshotDir, vkeyOverride, pinnedNetwork);
    }

    // The manifest lives at the ancillary base, which may be the snapshot dir or an ancestor (the
    // ledger snapshot sits at <db>/ledger/<slot> while the manifest roots at <db>). Walk up a few.
    Path manifestFile = findUpwards(snapshotDir, MANIFEST, 3);
    if (manifestFile == null) {
      unverified("no " + MANIFEST + " found in or above " + snapshotDir, policy);
      return SnapshotBundleLoader.unverifiedSelection(snapshotState);
    }
    Path baseDir = manifestFile.getParent();

    Path vkeyFile = vkeyOverride != null ? vkeyOverride : baseDir.resolve(DEFAULT_VKEY);
    if (!Files.isRegularFile(vkeyFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalStateException(
          "Mithril ancillary manifest "
              + manifestFile
              + " is present but its verification key ("
              + vkeyFile
              + ") is not — pass --mithril-ancillary-vkey <path>, or use --insecure-snapshot only"
              + " with an explicit dev/test override");
    }

    AncillaryManifest manifest =
        AncillaryManifest.parse(
            MithrilArchive.readBoundedRegularFile(manifestFile, maxMetadataBytes(), MANIFEST));
    MithrilAncillaryVerifier verifier = MithrilAncillaryVerifier.fromVkeyFile(vkeyFile);
    requirePinnedRoot(verifier.verificationKey(), pinnedNetwork, DEFAULT_VKEY);
    SnapshotBundleLoader.VerifiedBundle verified =
        verifier.verifySnapshot(
            baseDir,
            manifest,
            snapshotState,
            () -> verifyCertificateChain(snapshotDir, manifest, policy, pinnedNetwork));
    if (policy.strict() && pinnedNetwork == null) {
      // CON-10: the full STRICT layout above was enforced, but against the snapshot directory's
      // own on-disk vkey files (TOFU) — never log a clean pass for that.
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠ Mithril ancillary signature verified against on-disk vkey files only (%d files,"
                  + " base %s): TOFU — bundled trust roots not pinned, so this STRICT pass is"
                  + " weaker than a pinned one. %s",
              manifest.sortedEntries().size(), baseDir, fetchHint(null)));
    } else {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "✓ Mithril ancillary signature verified (%d files, base %s)",
              manifest.sortedEntries().size(), baseDir));
    }
    return verified;
  }

  private static final String CHAIN = "certificate-chain.json";
  private static final String GENESIS_VKEY = "genesis.vkey";
  private static final java.util.regex.Pattern IMMUTABLE =
      java.util.regex.Pattern.compile("(?:^|/)immutable/(\\d+)\\.");

  /**
   * Tier 2: verify the snapshot's STM certificate chain back to the pinned genesis vkey (the
   * stake-majority chain-of-trust), if persisted, AND bind it to the loaded snapshot — the tip
   * certificate's Cardano-database beacon must reference the same immutable-file number the
   * (IOG-signed) ancillary manifest carries, so the stake-certified cert is provably for the bytes
   * bean loads. Missing artifacts fail in strict mode and warn in warning-only mode.
   */
  private static void verifyCertificateChain(
      Path snapshotDir, AncillaryManifest manifest, VerificationPolicy policy, String pinnedNetwork)
      throws IOException {
    Path chainFile = findUpwards(snapshotDir, CHAIN, 3);
    if (chainFile == null) {
      unverified(
          "Mithril certificate chain not present — snapshot stake-certification not verified",
          policy);
      return;
    }
    Path genesisVkeyFile = chainFile.getParent().resolve(GENESIS_VKEY);
    if (!Files.isRegularFile(genesisVkeyFile, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalStateException(
          "certificate chain "
              + chainFile
              + " is present but the genesis vkey ("
              + genesisVkeyFile
              + ") is not. "
              + fetchHint(pinnedNetwork));
    }
    byte[] genesisVkey =
        AncillaryManifest.decodeProtocolKeyHex(
            new String(
                    MithrilArchive.readBoundedRegularFile(
                        genesisVkeyFile, 64L * 1024, GENESIS_VKEY),
                    StandardCharsets.UTF_8)
                .trim(),
            32);
    requirePinnedRoot(genesisVkey, pinnedNetwork, GENESIS_VKEY);
    var chain =
        MithrilCertificateChain.parseChain(
            MithrilArchive.readBoundedRegularFile(chainFile, maxMetadataBytes(), CHAIN));
    if (!MithrilCertificateChain.verifyChain(chain, genesisVkey)) {
      throw new MithrilVerificationException(
          "Mithril certificate chain failed verification: " + chainFile);
    }
    bindBeaconToSnapshot(chain.get(0), manifest, chainFile, policy);
    bindDigestsToCertificate(chain.get(0), chainFile, policy);
    // Say which key the chain was checked against: "pinned" only when it was compared with Bean's
    // bundled root.
    LOG.log(
        System.Logger.Level.INFO,
        pinnedNetwork != null
            ? "✓ Mithril certificate chain verified to Bean's bundled "
                + pinnedNetwork
                + " genesis key (pinned)"
            : "✓ Mithril certificate chain verified to the genesis key in "
                + genesisVkeyFile
                + " (NOT pinned: not compared with a bundled trust root)");
  }

  static void requirePinnedRoot(byte[] actual, String network, String rootName) throws IOException {
    if (network == null) {
      return;
    }
    String resource = "/mithril/vkeys/" + network + "/" + rootName;
    byte[] expected;
    try (InputStream input = MithrilSnapshotVerification.class.getResourceAsStream(resource)) {
      if (input == null) {
        throw new IllegalStateException("bundled Mithril trust root is missing: " + resource);
      }
      expected =
          AncillaryManifest.decodeProtocolKeyHex(
              new String(input.readAllBytes(), StandardCharsets.UTF_8).trim(), 32);
    }
    if (!Arrays.equals(actual, expected)) {
      throw new MithrilVerificationException(
          "Mithril " + rootName + " does not equal Bean's bundled " + network + " trust root");
    }
  }

  private static final String DIGESTS = "cardano-database-digests.json";

  /**
   * The maximal content binding: recompute the cardano-database Merkle root from the per-immutable
   * digests list and require it to equal the (stake-certified) tip certificate's signed {@code
   * cardano_database_merkle_root}. The chain verify already authenticates that signed value, so a
   * match proves the digests list — the content-addressed description of the certified immutable DB
   * — is exactly the one stake-majority signed. Missing or unbound digests fail in strict mode and
   * warn in warning-only mode. This is upstream {@code mithril-client}'s {@code
   * download_and_verify_digests} "Phase A": a bounded-fetch client needs only the (small) digests
   * list, not the full immutable DB. (Per-file MKProof membership — "Phase B" — would bind bean's
   * individually held immutable files, but bean loads the ledger snapshot and follows forward
   * rather than trusting those bytes.)
   */
  static void bindDigestsToCertificate(
      MithrilCertificate tip, Path chainFile, VerificationPolicy policy) throws IOException {
    Path digestsFile = chainFile.getParent().resolve(DIGESTS);
    if (!Files.isRegularFile(digestsFile)) {
      unverified(
          "Mithril cardano-database digests not present — the certified Merkle root is not"
              + " recomputed",
          policy);
      return;
    }
    Optional<String> certRoot =
        tip.protocolMessage().part(ProtocolMessage.PartKey.CARDANO_DATABASE_MERKLE_ROOT);
    if (certRoot.isEmpty()) {
      unverified(
          "tip certificate carries no cardano_database_merkle_root — digests present but not bound",
          policy);
      return;
    }
    byte[] digestsBytes =
        MithrilArchive.readBoundedRegularFile(
            digestsFile.toRealPath(), maxMetadataBytes(), DIGESTS);
    // R5-S3-20: parse the digests list once — the beacon binding and the MMR root below share it.
    CardanoDatabaseDigests.ParsedDigests digests =
        CardanoDatabaseDigests.parseDigests(digestsBytes);
    // SEC-F-1: bind the digests list to the tip certificate's Cardano-database beacon. The highest
    // immutable file the list covers must equal the beacon's certified immutable-file number —
    // otherwise a genuine (stake-certified) cert for a different beacon could be paired with these
    // (IOG-signed) digests. Fail closed on mismatch or a list with no immutable number.
    if (tip.cardanoDatabaseBeacon() != null) {
      java.util.OptionalLong maxImmutable = digests.maxImmutableNumber();
      if (maxImmutable.isEmpty()
          || maxImmutable.getAsLong() != tip.cardanoDatabaseBeacon().immutableFileNumber()) {
        throw new MithrilVerificationException(
            "cardano-database digests cover immutable file "
                + (maxImmutable.isEmpty() ? "none" : maxImmutable.getAsLong())
                + " but the tip certificate's beacon certifies immutable file "
                + tip.cardanoDatabaseBeacon().immutableFileNumber()
                + " — the digests list is not the certified one: "
                + digestsFile
                + ". "
                + fetchHint(null));
      }
    }
    String recomputed = digests.rootHex();
    if (!recomputed.equals(certRoot.get())) {
      throw new MithrilVerificationException(
          "cardano-database Merkle root recomputed from the digests ("
              + recomputed
              + ") does not match the certificate's signed cardano_database_merkle_root ("
              + certRoot.get()
              + ") — the digests list is not the certified one: "
              + digestsFile
              + ". "
              + fetchHint(null));
    }
    LOG.log(
        System.Logger.Level.INFO,
        "✓ Mithril cardano-database Merkle root recomputed from digests matches the certificate"
            + " (content binding)");
  }

  /**
   * Bind the verified tip certificate to the loaded snapshot: its Cardano-database beacon's
   * immutable-file number must equal the immutable file the ancillary manifest signs. Otherwise a
   * genuine (stake-certified) cert for a different beacon could be paired with the loaded
   * (IOG-signed) ledger state. Fail closed on mismatch; missing binding data fails in strict mode
   * and warns in warning-only mode.
   */
  static void bindBeaconToSnapshot(
      MithrilCertificate tip,
      AncillaryManifest manifest,
      Path chainFile,
      VerificationPolicy policy) {
    long manifestImmutable = -1;
    for (AncillaryManifest.Entry e : manifest.sortedEntries()) {
      var matcher = IMMUTABLE.matcher(e.path());
      if (matcher.find()) {
        manifestImmutable = Math.max(manifestImmutable, Long.parseLong(matcher.group(1)));
      }
    }
    MithrilCertificate.CardanoDatabaseBeacon beacon = tip.cardanoDatabaseBeacon();
    if (beacon == null || manifestImmutable < 0) {
      unverified(
          "Mithril beacon binding not checked (no Cardano-database beacon / no immutable file in"
              + " the manifest)",
          policy);
      return;
    }
    if (!ancillaryImmutableMatchesBeacon(manifestImmutable, beacon.immutableFileNumber())) {
      throw new MithrilVerificationException(
          "certificate beacon (immutable file "
              + beacon.immutableFileNumber()
              + ") does not match the loaded snapshot — expected ancillary immutable file "
              + (beacon.immutableFileNumber() + 1)
              + " but the manifest has "
              + manifestImmutable
              + " — "
              + chainFile);
    }
  }

  /**
   * Whether the ancillary archive's immutable file matches the certified beacon. The certified
   * beacon covers the FINALIZED immutable files up to {@code beaconImmutable} (the last immutable
   * file is excluded from the certified Merkle root); the ancillary archive instead carries that
   * last / still-being-created immutable file, {@code beaconImmutable + 1}, for node resume. So the
   * ancillary's immutable file must be exactly {@code beacon + 1} — confirmed on real preview
   * snapshots (beacon 26577 ↔ ancillary 26578; beacon 26580 ↔ 26581).
   */
  static boolean ancillaryImmutableMatchesBeacon(long manifestImmutable, long beaconImmutable) {
    return manifestImmutable == beaconImmutable + 1;
  }

  /** Find {@code name} in {@code start} or up to {@code maxUp} ancestor directories; else null. */
  private static Path findUpwards(Path start, String name, int maxUp) {
    Path dir = start;
    for (int up = 0; up <= maxUp && dir != null; up++, dir = dir.getParent()) {
      Path candidate = dir.resolve(name);
      if (Files.isRegularFile(candidate, java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
        return candidate;
      }
    }
    return null;
  }

  /**
   * The trust artifacts a STRICT boot requires, each with what it is. {@code ancillary.vkey} is
   * listed separately because {@code --mithril-ancillary-vkey} may name it elsewhere.
   */
  private static final java.util.List<java.util.Map.Entry<String, String>> REQUIRED_ARTIFACTS =
      java.util.List.of(
          java.util.Map.entry(MANIFEST, "the signed ancillary manifest"),
          java.util.Map.entry(CHAIN, "the Mithril certificate chain"),
          java.util.Map.entry(GENESIS_VKEY, "the chain's genesis key"),
          java.util.Map.entry(DIGESTS, "the certified cardano-database digests"));

  /**
   * Under STRICT every trust artifact is required, so name every one that is missing in a single
   * refusal, with the command that fetches a complete layout, instead of one missing file per boot
   * attempt. It refuses nothing the checks after it would accept: each file is looked for in the
   * snapshot directory and up to three parents, which includes every place those checks read it
   * from, and a symbolic link to a regular file counts as present (the digests binding reads
   * through one; the other checks refuse one with their own message).
   */
  static void requireCompleteLayout(Path snapshotDir, Path vkeyOverride, String network) {
    java.util.List<String> missing = new java.util.ArrayList<>();
    for (java.util.Map.Entry<String, String> artifact : REQUIRED_ARTIFACTS) {
      if (!presentUpwards(snapshotDir, artifact.getKey())) {
        missing.add(artifact.getKey() + " (" + artifact.getValue() + ")");
      }
    }
    if (vkeyOverride != null) {
      if (!Files.isRegularFile(vkeyOverride)) {
        missing.add(vkeyOverride + " (the ancillary key named by --mithril-ancillary-vkey)");
      }
    } else if (!presentUpwards(snapshotDir, DEFAULT_VKEY)) {
      missing.add(DEFAULT_VKEY + " (the ancillary manifest's key)");
    }
    if (!missing.isEmpty()) {
      throw new IllegalStateException(
          "Mithril snapshot verification required but incomplete: "
              + snapshotDir
              + " (and up to three parent directories) has no "
              + String.join(", no ", missing)
              + ". "
              + fetchHint(network));
    }
  }

  /**
   * Whether {@code name} is a regular file, links followed, in {@code start} or up to three
   * ancestor directories: the range of {@link #findUpwards} with {@code maxUp = 3}.
   */
  private static boolean presentUpwards(Path start, String name) {
    Path dir = start;
    for (int up = 0; up <= 3 && dir != null; up++, dir = dir.getParent()) {
      if (Files.isRegularFile(dir.resolve(name))) {
        return true;
      }
    }
    return false;
  }

  /**
   * What an operator runs to get a complete layout: bean's in-node downloader ({@code
   * SnapshotMain}, the {@code downloadSnapshot} task in {@code node-app/build.gradle.kts}), which
   * writes the manifest, both keys, the chain and the digests next to {@code ledger/<slot>}.
   *
   * @param network the network name, or {@code null} when the caller does not know it
   */
  static String fetchHint(String network) {
    return "Fetch a complete snapshot with `gradle :node-app:downloadSnapshot"
        + " -PsnapshotArgs=\"--network "
        + (network != null ? network : "<mainnet|preprod|preview>")
        + " --db <dir>\"` and pass --snapshot <dir>/ledger/<slot>; use --insecure-snapshot only"
        + " with an explicit dev/test override.";
  }

  private static void unverified(String why, VerificationPolicy policy) {
    if (policy.strict()) {
      throw new IllegalStateException(
          "Mithril snapshot verification required but incomplete ("
              + why
              + "). "
              + fetchHint(null));
    }
    warnUnverified(why);
  }

  private static void warnUnverified(String why) {
    LOG.log(
        System.Logger.Level.INFO,
        "⚠ snapshot NOT cryptographically verified ("
            + why
            + "). "
            + fetchHint(null)
            + " See ADR-0013.");
  }
}
