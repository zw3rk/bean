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
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;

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
    String content = Files.readString(vkeyFile).trim();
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
    for (AncillaryManifest.Entry e : manifest.sortedEntries()) {
      Path file = baseDir.resolve(e.path());
      if (!Files.isRegularFile(file)) {
        throw new MithrilVerificationException("signed ancillary file is missing: " + e.path());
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
    byte[] signature = manifest.signature();
    if (signature == null) {
      throw new MithrilVerificationException("ancillary manifest has no signature");
    }
    if (!Ed25519.verify(verificationKey, manifest.computeHash(), signature)) {
      throw new MithrilVerificationException(
          "invalid ancillary manifest signature (not signed by the configured ancillary key)");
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
