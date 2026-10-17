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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link MithrilAncillaryVerifier} — verify, fail-closed, that the ancillary files bean loads match
 * an Ed25519-signed Mithril ancillary manifest. The signed message is {@link
 * AncillaryManifest#computeHash()} (asserted byte-exact against upstream in {@link
 * AncillaryManifestTest}); here we exercise the full verify path with a generated key + real files.
 */
final class MithrilAncillaryVerifierTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] sha256(byte[] data) throws NoSuchAlgorithmException {
    return MessageDigest.getInstance("SHA-256").digest(data);
  }

  /** Write a file and return its lowercase SHA-256 hex (the manifest's expected hash). */
  private static String writeAndHash(Path dir, String rel, byte[] content) throws Exception {
    Path p = dir.resolve(rel);
    Files.createDirectories(p.getParent());
    Files.write(p, content);
    return HEX.formatHex(sha256(content));
  }

  /** A signed manifest over the given entries, plus the vkey to verify it with. */
  private record Signed(AncillaryManifest manifest, byte[] vkey) {}

  private static Signed signManifest(String[][] entries) {
    byte[] sk = new byte[32];
    Arrays.fill(sk, (byte) 0x42); // deterministic test secret key
    byte[] vkey = Ed25519.derivePublicKey(sk);
    AncillaryManifest unsigned = AncillaryManifest.of(entries, null);
    byte[] sig = Ed25519.sign(sk, unsigned.computeHash());
    return new Signed(AncillaryManifest.of(entries, sig), vkey);
  }

  @Test
  void verifiesGenuineSignatureAndFiles(@TempDir Path dir) throws Exception {
    String h1 = writeAndHash(dir, "ledger/42/state", "STATE".getBytes(StandardCharsets.UTF_8));
    String h2 = writeAndHash(dir, "ledger/42/tables", "TABLES".getBytes(StandardCharsets.UTF_8));
    Signed s = signManifest(new String[][] {{"ledger/42/state", h1}, {"ledger/42/tables", h2}});

    assertDoesNotThrow(() -> new MithrilAncillaryVerifier(s.vkey()).verify(dir, s.manifest()));
  }

  @Test
  void bindsTheExactSignedStateAndTablesPair(@TempDir Path dir) throws Exception {
    String state = writeAndHash(dir, "ledger/42/state", "STATE".getBytes(StandardCharsets.UTF_8));
    String tables =
        writeAndHash(dir, "ledger/42/tables", "TABLES".getBytes(StandardCharsets.UTF_8));
    Signed signed =
        signManifest(new String[][] {{"ledger/42/state", state}, {"ledger/42/tables", tables}});

    var bundle =
        new MithrilAncillaryVerifier(signed.vkey())
            .verifySnapshot(dir, signed.manifest(), dir.resolve("ledger/42"));

    assertEquals(dir.resolve("ledger/42/state").toAbsolutePath(), bundle.stateFile());
    assertEquals(dir.resolve("ledger/42/tables").toAbsolutePath(), bundle.tablesFile());
    assertTrue(bundle.authenticated());
  }

  @Test
  void rejectsManifestPathsThatEscapeTheSignedBase(@TempDir Path dir) throws Exception {
    Path base = Files.createDirectory(dir.resolve("base"));
    byte[] content = "OUTSIDE".getBytes(StandardCharsets.UTF_8);
    Files.write(dir.resolve("outside"), content);
    Signed signed = signManifest(new String[][] {{"../outside", HEX.formatHex(sha256(content))}});

    MithrilVerificationException failure =
        assertThrows(
            MithrilVerificationException.class,
            () -> new MithrilAncillaryVerifier(signed.vkey()).verify(base, signed.manifest()));
    assertTrue(failure.getMessage().contains("escapes"));
  }

  @Test
  void rejectsDistinctSignedPathsThatNormalizeToOneFile(@TempDir Path dir) throws Exception {
    String hash = writeAndHash(dir, "ledger/42/state", "STATE".getBytes(StandardCharsets.UTF_8));
    Signed signed =
        signManifest(new String[][] {{"ledger/42/state", hash}, {"ledger/42/./state", hash}});

    MithrilVerificationException failure =
        assertThrows(
            MithrilVerificationException.class,
            () -> new MithrilAncillaryVerifier(signed.vkey()).verify(dir, signed.manifest()));
    assertTrue(failure.getMessage().contains("duplicates a resolved path"));
  }

  @Test
  void rejectsStateAndTablesSignedForDifferentLedgerDirectories(@TempDir Path dir)
      throws Exception {
    String state = writeAndHash(dir, "ledger/42/state", "STATE".getBytes(StandardCharsets.UTF_8));
    String tables =
        writeAndHash(dir, "ledger/43/tables", "TABLES".getBytes(StandardCharsets.UTF_8));
    Signed signed =
        signManifest(new String[][] {{"ledger/42/state", state}, {"ledger/43/tables", tables}});

    MithrilVerificationException failure =
        assertThrows(
            MithrilVerificationException.class,
            () ->
                new MithrilAncillaryVerifier(signed.vkey())
                    .verifySnapshot(dir, signed.manifest(), dir.resolve("ledger/42")));
    assertTrue(failure.getMessage().contains("exact state/tables pair"));
  }

  @Test
  void rejectsTamperedFile(@TempDir Path dir) throws Exception {
    String h1 = writeAndHash(dir, "ledger/42/state", "STATE".getBytes(StandardCharsets.UTF_8));
    Signed s = signManifest(new String[][] {{"ledger/42/state", h1}});
    // Tamper the file AFTER the manifest was signed over the original hash.
    Files.write(dir.resolve("ledger/42/state"), "EVIL".getBytes(StandardCharsets.UTF_8));

    MithrilVerificationException e =
        assertThrows(
            MithrilVerificationException.class,
            () -> new MithrilAncillaryVerifier(s.vkey()).verify(dir, s.manifest()));
    assertTrue(e.getMessage().toLowerCase().contains("hash"), "should report a file-hash mismatch");
  }

  @Test
  void rejectsWrongVerificationKey(@TempDir Path dir) throws Exception {
    String h1 = writeAndHash(dir, "ledger/42/state", "STATE".getBytes(StandardCharsets.UTF_8));
    Signed s = signManifest(new String[][] {{"ledger/42/state", h1}});
    byte[] wrongVkey = Ed25519.derivePublicKey(new byte[32]); // all-zero sk → a different key

    MithrilVerificationException e =
        assertThrows(
            MithrilVerificationException.class,
            () -> new MithrilAncillaryVerifier(wrongVkey).verify(dir, s.manifest()));
    assertTrue(e.getMessage().toLowerCase().contains("signature"), "should report a bad signature");
  }

  @Test
  void rejectsTamperedManifestData(@TempDir Path dir) throws Exception {
    // Sign over the real hashes, then swap in a manifest claiming a different (matching) file hash:
    // the signature no longer covers compute_hash() of the altered data.
    String h1 = writeAndHash(dir, "ledger/42/state", "STATE".getBytes(StandardCharsets.UTF_8));
    Signed s = signManifest(new String[][] {{"ledger/42/state", h1}});
    // Rewrite the file + a manifest with the new (self-consistent) hash but the OLD signature.
    String evilHash = writeAndHash(dir, "ledger/42/state", "EVIL".getBytes(StandardCharsets.UTF_8));
    AncillaryManifest forged =
        AncillaryManifest.of(
            new String[][] {{"ledger/42/state", evilHash}}, s.manifest().signature());

    assertThrows(
        MithrilVerificationException.class,
        () -> new MithrilAncillaryVerifier(s.vkey()).verify(dir, forged));
  }

  @Test
  void missingFileIsRejected(@TempDir Path dir) throws Exception {
    Signed s =
        signManifest(new String[][] {{"ledger/42/state", HEX.formatHex(sha256(new byte[0]))}});
    // No file written at ledger/42/state.
    assertThrows(
        MithrilVerificationException.class,
        () -> new MithrilAncillaryVerifier(s.vkey()).verify(dir, s.manifest()));
  }

  /** End-to-end through the on-disk manifest JSON + vkey file, as bean will load them at boot. */
  @Test
  void verifiesViaOnDiskManifestAndVkeyFile(@TempDir Path dir) throws Exception {
    String h1 = writeAndHash(dir, "ledger/42/state", "STATE".getBytes(StandardCharsets.UTF_8));
    Signed s = signManifest(new String[][] {{"ledger/42/state", h1}});
    String manifestJson =
        "{\"data\":{\"ledger/42/state\":\""
            + h1
            + "\"},\"signature\":\""
            + HEX.formatHex(s.manifest().signature())
            + "\"}";
    Path manifestFile = dir.resolve("ancillary_manifest.json");
    Files.write(manifestFile, manifestJson.getBytes(StandardCharsets.UTF_8));
    // The vkey file: plain-hex form (bean's codec also accepts the json-hex form GitHub ships).
    Path vkeyFile = dir.resolve("ancillary.vkey");
    Files.writeString(vkeyFile, HEX.formatHex(s.vkey()));

    assertDoesNotThrow(
        () ->
            MithrilAncillaryVerifier.fromVkeyFile(vkeyFile)
                .verify(dir, AncillaryManifest.parse(Files.readAllBytes(manifestFile))));
  }

  /**
   * Golden, real-data proof: a real Mithril ancillary manifest + the real pre-release-preview
   * ancillary verification key (vendored under {@code src/test/resources/mithril/}, public
   * Apache-2.0 data). Exercises the full signature path on genuine bytes — parse, {@code
   * computeHash} over real {@code immutable/…} + {@code ledger/<slot>/…} paths, decode the GitHub
   * json-hex vkey, and Ed25519-verify the real signature. (The file-hash leg needs the ~600 MB
   * {@code tables}, not vendored — covered synthetically above.)
   */
  @Test
  void verifiesRealMithrilAncillarySignature() throws Exception {
    AncillaryManifest m = AncillaryManifest.parse(resource("real-preview-ancillary_manifest.json"));
    byte[] vkey =
        AncillaryManifest.decodeProtocolKeyHex(
            new String(resource("real-preview-ancillary.vkey"), StandardCharsets.UTF_8).trim(), 32);
    assertTrue(
        Ed25519.verify(vkey, m.computeHash(), m.signature()),
        "bean must verify the REAL Mithril ancillary signature against the published vkey");
  }

  private static byte[] resource(String name) throws IOException {
    try (var in = MithrilAncillaryVerifierTest.class.getResourceAsStream("/mithril/" + name)) {
      if (in == null) {
        throw new IOException("missing test resource: /mithril/" + name);
      }
      return in.readAllBytes();
    }
  }

  @Test
  void parsesGithubJsonHexVkeyFile(@TempDir Path dir) throws IOException {
    // The real ancillary.vkey on GitHub is hex-of-a-JSON-byte-array. Confirm bean parses that form.
    StringBuilder arr = new StringBuilder("[");
    for (int i = 0; i < 32; i++) arr.append(i == 0 ? "" : ",").append((i * 7) % 256);
    arr.append("]");
    String jsonHexVkey = HEX.formatHex(arr.toString().getBytes(StandardCharsets.US_ASCII));
    Path vkeyFile = dir.resolve("ancillary.vkey");
    Files.writeString(vkeyFile, jsonHexVkey);
    byte[] expected = new byte[32];
    for (int i = 0; i < 32; i++) expected[i] = (byte) ((i * 7) % 256);
    assertTrue(
        Arrays.equals(expected, MithrilAncillaryVerifier.fromVkeyFile(vkeyFile).verificationKey()),
        "json-hex vkey file must decode to the 32-byte Ed25519 key");
  }

  @Test
  void rejectsInvalidSignatureBeforeReadingOrHashingDiskFiles(@TempDir Path dir) throws Exception {
    Signed s =
        signManifest(
            new String[][] {
              {"ledger/42/state", "00".repeat(32)}, {"ledger/42/tables", "00".repeat(32)}
            });
    byte[] wrongVkey = Ed25519.derivePublicKey(new byte[32]);
    MithrilAncillaryVerifier verifier = new MithrilAncillaryVerifier(wrongVkey);

    // Neither ledger/42/state nor ledger/42/tables exists on disk. If verify checks the Ed25519
    // signature first, it fails with a signature error without touching disk files.
    MithrilVerificationException e1 =
        assertThrows(MithrilVerificationException.class, () -> verifier.verify(dir, s.manifest()));
    assertTrue(
        e1.getMessage().toLowerCase().contains("signature"),
        "verify must reject bad signature before checking disk files, got: " + e1.getMessage());

    MithrilVerificationException e2 =
        assertThrows(
            MithrilVerificationException.class,
            () -> verifier.verifySnapshot(dir, s.manifest(), dir.resolve("ledger/42")));
    assertTrue(
        e2.getMessage().toLowerCase().contains("signature"),
        "verifySnapshot must reject bad signature before checking disk files, got: "
            + e2.getMessage());

    MithrilVerificationException e3 =
        assertThrows(
            MithrilVerificationException.class,
            () -> verifier.verifyLatestSnapshot(dir, s.manifest()));
    assertTrue(
        e3.getMessage().toLowerCase().contains("signature"),
        "verifyLatestSnapshot must reject bad signature before checking disk files, got: "
            + e3.getMessage());
  }
}
