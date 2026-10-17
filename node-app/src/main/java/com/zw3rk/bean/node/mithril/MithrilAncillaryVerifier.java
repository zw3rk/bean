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

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.diagnostics.snapshot.SnapshotBundleLoader;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;

/**
 * Verifies, fail-closed, that the ancillary files bean loads from a Mithril Cardano-database
 * snapshot match an Ed25519-signed {@link AncillaryManifest} (ADR-0013 track 1, Tier 1). This
 * directly certifies the ledger-state bytes bean trusts ({@code state}/{@code tables}) — which the
 * stake-based multi-signature does <em>not</em> cover — against the published IOG ancillary
 * verification key.
 *
 * <p>Verification (mirrors mithril {@code AncillaryVerifier} + {@code AncillaryFilesManifest}):
 *
 * <ol>
 *   <li>every file named in the manifest is present under {@code baseDir} and its streamed SHA-256
 *       matches the manifest's hash;
 *   <li>the manifest signature is a valid Ed25519 signature, by the configured verification key,
 *       over {@link AncillaryManifest#computeHash()}.
 * </ol>
 *
 * Any failure throws {@link MithrilVerificationException}; the bootstrap path must abort rather
 * than load an unverified snapshot.
 */
public final class MithrilAncillaryVerifier {

  /** A check that must pass after manifest authentication and before snapshot selection binds. */
  @FunctionalInterface
  public interface ManifestAuthenticatedCheck {
    void run() throws IOException;
  }

  private static final int ED25519_VKEY_LEN = 32;

  private final byte[] verificationKey;

  public MithrilAncillaryVerifier(byte[] verificationKey) {
    if (verificationKey.length != ED25519_VKEY_LEN) {
      throw new IllegalArgumentException(
          "ancillary verification key must be "
              + ED25519_VKEY_LEN
              + " bytes, got "
              + verificationKey.length);
    }
    this.verificationKey = verificationKey.clone();
  }

  /**
   * Load the verifier from an {@code ancillary.vkey} file as published in the Mithril repo (the
   * hex-of-JSON-byte-array form) or the plain 32-byte hex form — both are accepted ({@link
   * AncillaryManifest#decodeProtocolKeyHex}).
   */
  public static MithrilAncillaryVerifier fromVkeyFile(Path vkeyFile) throws IOException {
    String content =
        new String(
                MithrilArchive.readBoundedRegularFile(vkeyFile, 64L * 1024, "ancillary.vkey"),
                StandardCharsets.UTF_8)
            .trim();
    return new MithrilAncillaryVerifier(
        AncillaryManifest.decodeProtocolKeyHex(content, ED25519_VKEY_LEN));
  }

  /** The configured Ed25519 verification key (defensive copy). */
  public byte[] verificationKey() {
    return verificationKey.clone();
  }

  /**
   * Verify the manifest against the files under {@code baseDir}. {@code baseDir} is the directory
   * the manifest's relative paths are rooted at (the unpacked ancillary base). Throws {@link
   * MithrilVerificationException} on any mismatch, missing file, or bad signature.
   */
  public void verify(Path baseDir, AncillaryManifest manifest) throws IOException {
    verifySignature(manifest);
    verifyFiles(baseDir, manifest);
  }

  /** Verify the manifest and bind one caller-selected ledger directory to its exact signed pair. */
  public SnapshotBundleLoader.VerifiedBundle verifySnapshot(
      Path baseDir, AncillaryManifest manifest, Path selectedSnapshot) throws IOException {
    return verifySnapshot(baseDir, manifest, selectedSnapshot, () -> {});
  }

  /**
   * Verify the manifest, run a dependent trust check, and bind the selected exact signed pair. This
   * keeps strict failure ordering without hashing a large tables file twice.
   */
  public SnapshotBundleLoader.VerifiedBundle verifySnapshot(
      Path baseDir,
      AncillaryManifest manifest,
      Path selectedSnapshot,
      ManifestAuthenticatedCheck authenticatedCheck)
      throws IOException {
    verifySignature(manifest);
    Map<Path, AncillaryManifest.Entry> files = verifyFiles(baseDir, manifest);
    authenticatedCheck.run();
    return bindSelected(baseDir, manifest, selectedSnapshot, files);
  }

  /**
   * Verify the manifest and select the highest numeric ledger directory that has both an exact
   * signed {@code state} and signed {@code tables} entry. Unlisted extracted directories never
   * participate in selection.
   */
  public SnapshotBundleLoader.VerifiedBundle verifyLatestSnapshot(
      Path baseDir, AncillaryManifest manifest) throws IOException {
    verifySignature(manifest);
    Map<Path, AncillaryManifest.Entry> files = verifyFiles(baseDir, manifest);
    Path normalizedBase = baseDir.toAbsolutePath().normalize();
    Path ledger = normalizedBase.resolve("ledger");
    Path selected = null;
    long highest = Long.MIN_VALUE;
    for (Path path : files.keySet()) {
      Path relative = normalizedBase.relativize(path);
      if (relative.getNameCount() != 3
          || !relative.getName(0).toString().equals("ledger")
          || !relative.getName(2).toString().equals("state")) {
        continue;
      }
      long slot;
      try {
        slot = Long.parseLong(relative.getName(1).toString());
      } catch (NumberFormatException ignored) {
        continue;
      }
      Path candidate = ledger.resolve(relative.getName(1));
      if (files.containsKey(candidate.resolve("tables")) && slot > highest) {
        highest = slot;
        selected = candidate;
      }
    }
    if (selected == null) {
      throw new MithrilVerificationException(
          "signed ancillary manifest contains no exact ledger state/tables pair");
    }
    return bindSelected(baseDir, manifest, selected, files);
  }

  private Map<Path, AncillaryManifest.Entry> verifyFiles(Path baseDir, AncillaryManifest manifest)
      throws IOException {
    Path normalizedBase = baseDir.toAbsolutePath().normalize();
    if (!Files.isDirectory(normalizedBase, LinkOption.NOFOLLOW_LINKS)
        || Files.isSymbolicLink(normalizedBase)) {
      throw new MithrilVerificationException(
          "ancillary base is a symbolic link or non-directory: " + baseDir);
    }
    Map<Path, AncillaryManifest.Entry> files = new HashMap<>();
    for (AncillaryManifest.Entry e : manifest.sortedEntries()) {
      Path relative;
      try {
        relative = Path.of(e.path());
      } catch (RuntimeException invalid) {
        throw new MithrilVerificationException("invalid signed ancillary path: " + e.path());
      }
      if (relative.isAbsolute() || relative.getNameCount() == 0) {
        throw new MithrilVerificationException(
            "signed ancillary path is not relative: " + e.path());
      }
      Path normalizedRelative = relative.normalize();
      if (normalizedRelative.startsWith("..")) {
        throw new MithrilVerificationException(
            "signed ancillary path escapes its base: " + e.path());
      }
      Path file = normalizedBase.resolve(normalizedRelative).normalize();
      if (!file.startsWith(normalizedBase)) {
        throw new MithrilVerificationException(
            "signed ancillary path escapes its base: " + e.path());
      }
      requireNoLinkedComponent(normalizedBase, normalizedRelative, e.path());
      if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
        throw new MithrilVerificationException("signed ancillary file is missing: " + e.path());
      }
      if (files.putIfAbsent(file, e) != null) {
        throw new MithrilVerificationException(
            "signed ancillary manifest duplicates a resolved path: " + e.path());
      }
      String actual = HexFormat.of().formatHex(streamSha256(file));
      if (!actual.equalsIgnoreCase(e.sha256Hex())) {
        throw new MithrilVerificationException(
            "ancillary file hash mismatch for "
                + e.path()
                + ": manifest="
                + e.sha256Hex()
                + " actual="
                + actual);
      }
    }
    return Map.copyOf(files);
  }

  private void verifySignature(AncillaryManifest manifest) {
    byte[] signature = manifest.signature();
    if (signature == null) {
      throw new MithrilVerificationException("ancillary manifest has no signature");
    }
    if (!Ed25519.verify(verificationKey, manifest.computeHash(), signature)) {
      throw new MithrilVerificationException(
          "invalid ancillary manifest signature (not signed by the configured ancillary key)");
    }
  }

  private static SnapshotBundleLoader.VerifiedBundle bindSelected(
      Path baseDir,
      AncillaryManifest manifest,
      Path selectedSnapshot,
      Map<Path, AncillaryManifest.Entry> files) {
    Path normalizedBase = baseDir.toAbsolutePath().normalize();
    Path selected = selectedSnapshot.toAbsolutePath().normalize();
    if (!selected.startsWith(normalizedBase)) {
      throw new MithrilVerificationException(
          "selected snapshot is outside the signed ancillary base: " + selectedSnapshot);
    }
    if (Files.isSymbolicLink(selected)) {
      throw new MithrilVerificationException(
          "selected snapshot is a symbolic link: " + selectedSnapshot);
    }
    boolean directory = Files.isDirectory(selected, LinkOption.NOFOLLOW_LINKS);
    Path state = directory ? selected.resolve("state") : selected;
    Path parent = directory ? selected : selected.getParent();
    Path tables = parent == null ? null : parent.resolve("tables");
    AncillaryManifest.Entry stateEntry = files.get(state);
    AncillaryManifest.Entry tablesEntry = tables == null ? null : files.get(tables);
    if (stateEntry == null || tablesEntry == null) {
      throw new MithrilVerificationException(
          "selected snapshot is not an exact state/tables pair in the signed ancillary manifest: "
              + selectedSnapshot);
    }
    if (state.equals(tables)) {
      throw new MithrilVerificationException(
          "selected snapshot state and tables resolve to the same signed file");
    }
    return new SnapshotBundleLoader.VerifiedBundle(
        normalizedBase,
        state,
        tables,
        stateEntry.sha256Hex(),
        tablesEntry.sha256Hex(),
        HexFormat.of().formatHex(manifest.computeHash()),
        true);
  }

  private static void requireNoLinkedComponent(Path base, Path relative, String manifestPath)
      throws IOException {
    Path at = base;
    for (Path component : relative) {
      at = at.resolve(component);
      if (Files.isSymbolicLink(at)) {
        throw new MithrilVerificationException(
            "signed ancillary path contains a symbolic link: " + manifestPath);
      }
    }
  }

  private static byte[] streamSha256(Path file) throws IOException {
    MessageDigest md = AncillaryManifest.sha256();
    byte[] buf = new byte[64 * 1024];
    try (InputStream in = Files.newInputStream(file)) {
      int n;
      while ((n = in.read(buf)) != -1) {
        md.update(buf, 0, n);
      }
    }
    return md.digest();
  }
}
