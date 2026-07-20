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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link PoolKeys#loadFrom} must work from the stock {@code cardano-node} <em>minimal</em> contract
 * — the three secrets {@code kes.skey}/{@code vrf.skey}/{@code opcert.cert} alone (what agenix
 * hands out on the ZW3RK mainnet producer) — deriving {@code vrf.vkey} / {@code cold.vkey} rather
 * than requiring cardano-cli to have pre-computed them. When those two files ARE present, they must
 * still be honored — but cross-checked against the derivation, so a stale or wrong file is a hard
 * load error rather than a silent divergence.
 *
 * <p>A synthetic, internally-consistent key bundle drives every case (KES via {@code
 * Sum6Kes.genKey}, VRF via {@code SodiumVrf.keypairFromSeed}, an Ed25519 cold key, and a real
 * {@code OperationalCert}) — the same construction {@code
 * consensus.BlockForgeTest#forgesASelfConsistentSignedHeader} uses — encoded into TextEnvelope
 * files exactly as {@link PoolKeys#loadFrom} decodes them (mirroring the {@code opcert.cert} shape
 * {@code PoolKeys}'s own class Javadoc documents: {@code [[hot_kes_vkey, counter, kes_period,
 * cold_signature], cold_vkey]}).
 */
final class PoolKeysTest {

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  /** A synthetic, internally-consistent pool key bundle (KES + VRF + cold + opcert). */
  private record Bundle(
      Sum6Kes.SignKey kesKey,
      byte[] kesSkeyBytes,
      SodiumVrf.KeyPair vrf,
      byte[] coldVkey,
      OperationalCert opcert) {}

  private static Bundle bundle(int seedBase) {
    Sum6Kes.SignKey kesKey = Sum6Kes.genKey(bytes(seedBase, Sum6Kes.SEED_SIZE));
    byte[] kesSkeyBytes = Sum6Kes.serialize(kesKey);
    byte[] kesVkey = Sum6Kes.verificationKey(kesKey);
    byte[] coldSecret = bytes(seedBase + 1, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(seedBase + 2, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 7, 3);
    return new Bundle(kesKey, kesSkeyBytes, vrf, coldVkey, opcert);
  }

  private static byte[] byteStringCbor(byte[] raw) {
    return new CborWriter().writeBytes(raw).toByteArray();
  }

  private static void writeEnvelope(Path file, byte[] cbor) throws IOException {
    Files.writeString(file, "{\"cborHex\":\"" + HexFormat.of().formatHex(cbor) + "\"}");
  }

  /**
   * Write a pool key dir for {@code bundle}: always the three secrets ({@code kes.skey}, {@code
   * vrf.skey}, {@code opcert.cert}); additionally {@code vrf.vkey}/{@code cold.vkey} when {@code
   * withVerificationKeyFiles}, using {@code vrfVkeyOverride}/{@code coldVkeyOverride} in place of
   * the bundle's real values when non-null (to construct a deliberately mismatching file).
   */
  private static void writeKeyDir(
      Path dir,
      Bundle bundle,
      boolean withVerificationKeyFiles,
      byte[] vrfVkeyOverride,
      byte[] coldVkeyOverride)
      throws IOException {
    Files.createDirectories(dir);
    writeEnvelope(dir.resolve("kes.skey"), byteStringCbor(bundle.kesSkeyBytes()));
    writeEnvelope(dir.resolve("vrf.skey"), byteStringCbor(bundle.vrf().secretKey()));

    byte[] opcertCbor =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(4)
            .writeBytes(bundle.opcert().hotKesVKey())
            .writeUInt(bundle.opcert().counter())
            .writeUInt(bundle.opcert().kesPeriod())
            .writeBytes(bundle.opcert().coldSignature())
            .writeBytes(bundle.coldVkey())
            .toByteArray();
    writeEnvelope(dir.resolve("opcert.cert"), opcertCbor);

    if (withVerificationKeyFiles) {
      byte[] vrfVkey = vrfVkeyOverride != null ? vrfVkeyOverride : bundle.vrf().verificationKey();
      byte[] coldVkey = coldVkeyOverride != null ? coldVkeyOverride : bundle.coldVkey();
      writeEnvelope(dir.resolve("vrf.vkey"), byteStringCbor(vrfVkey));
      writeEnvelope(dir.resolve("cold.vkey"), byteStringCbor(coldVkey));
    }
  }

  /** Deep field-by-field equality — {@code PoolKeys}/{@code OperationalCert} carry raw arrays. */
  private static void assertSameKeys(PoolKeys a, PoolKeys b) {
    assertArrayEquals(Sum6Kes.serialize(a.kes()), Sum6Kes.serialize(b.kes()), "kes.skey");
    assertArrayEquals(a.vrfSecretKey(), b.vrfSecretKey(), "vrf.skey");
    assertArrayEquals(a.vrfVerificationKey(), b.vrfVerificationKey(), "vrf.vkey");
    assertArrayEquals(a.coldVerificationKey(), b.coldVerificationKey(), "cold.vkey");
    assertArrayEquals(a.opcert().hotKesVKey(), b.opcert().hotKesVKey(), "opcert hot kes vkey");
    assertEquals(a.opcert().counter(), b.opcert().counter(), "opcert counter");
    assertEquals(a.opcert().kesPeriod(), b.opcert().kesPeriod(), "opcert kes period");
    assertArrayEquals(
        a.opcert().coldSignature(), b.opcert().coldSignature(), "opcert cold signature");
  }

  // ── positive: the minimal three-file contract ──────────────────────────────────────────────

  @Test
  void minimalThreeFileDirLoadsAndMatchesFiveFileDir(@TempDir Path root) throws IOException {
    Bundle bundle = bundle(1);
    Path threeFileDir = root.resolve("three");
    Path fiveFileDir = root.resolve("five");
    writeKeyDir(threeFileDir, bundle, false, null, null);
    writeKeyDir(fiveFileDir, bundle, true, null, null);

    PoolKeys fromThree = PoolKeys.loadFrom(threeFileDir);
    PoolKeys fromFive = PoolKeys.loadFrom(fiveFileDir);

    assertSameKeys(fromThree, fromFive);
    // The derived verification keys are exactly what cardano-cli would have written to disk.
    assertArrayEquals(bundle.vrf().verificationKey(), fromThree.vrfVerificationKey());
    assertArrayEquals(bundle.coldVkey(), fromThree.coldVerificationKey());
  }

  @Test
  void fiveFileDirStillWorks(@TempDir Path dir) throws IOException {
    Bundle bundle = bundle(20);
    writeKeyDir(dir, bundle, true, null, null);

    PoolKeys keys = PoolKeys.loadFrom(dir);

    assertArrayEquals(Sum6Kes.serialize(bundle.kesKey()), Sum6Kes.serialize(keys.kes()));
    assertArrayEquals(bundle.vrf().secretKey(), keys.vrfSecretKey());
    assertArrayEquals(bundle.vrf().verificationKey(), keys.vrfVerificationKey());
    assertArrayEquals(bundle.coldVkey(), keys.coldVerificationKey());
    assertEquals(bundle.opcert().counter(), keys.opcert().counter());
    assertEquals(bundle.opcert().kesPeriod(), keys.opcert().kesPeriod());
  }

  // ── negative: a present-but-wrong vkey file must never silently win ────────────────────────

  @Test
  void mismatchingVrfVkeyIsAHardError(@TempDir Path dir) throws IOException {
    Bundle bundle = bundle(40);
    byte[] wrongVrfVkey = bytes(200, 32); // deliberately NOT bundle.vrf().verificationKey()
    writeKeyDir(dir, bundle, true, wrongVrfVkey, null);

    IOException ex = assertThrows(IOException.class, () -> PoolKeys.loadFrom(dir));
    assertTrue(ex.getMessage().contains("vrf.vkey"), "error names the offending file: " + ex);
  }

  @Test
  void mismatchingColdVkeyIsAHardError(@TempDir Path dir) throws IOException {
    Bundle bundle = bundle(60);
    byte[] wrongColdVkey = bytes(210, 32); // deliberately NOT bundle.coldVkey()
    writeKeyDir(dir, bundle, true, null, wrongColdVkey);

    IOException ex = assertThrows(IOException.class, () -> PoolKeys.loadFrom(dir));
    assertTrue(ex.getMessage().contains("cold.vkey"), "error names the offending file: " + ex);
  }

  // ── negative: the three secrets are still mandatory ─────────────────────────────────────────

  @Test
  void missingKesSkeyStillErrorsClearly(@TempDir Path dir) throws IOException {
    writeKeyDir(dir, bundle(80), false, null, null);
    Files.delete(dir.resolve("kes.skey"));

    assertThrows(IOException.class, () -> PoolKeys.loadFrom(dir));
  }

  @Test
  void missingVrfSkeyStillErrorsClearly(@TempDir Path dir) throws IOException {
    writeKeyDir(dir, bundle(90), false, null, null);
    Files.delete(dir.resolve("vrf.skey"));

    assertThrows(IOException.class, () -> PoolKeys.loadFrom(dir));
  }

  @Test
  void missingOpcertStillErrorsClearly(@TempDir Path dir) throws IOException {
    writeKeyDir(dir, bundle(100), false, null, null);
    Files.delete(dir.resolve("opcert.cert"));

    assertThrows(IOException.class, () -> PoolKeys.loadFrom(dir));
  }
}
