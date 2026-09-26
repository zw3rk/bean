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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for <b>C-KESOC</b> (2026-09-21 full-codebase adversarial review): {@link
 * PoolKeys#loadFrom} cross-checked only the optional public {@code vrf.vkey}/{@code cold.vkey}. It
 * never checked that {@code kes.skey} is the key {@code opcert.cert} authorizes, nor that the
 * op-cert's cold signature verifies. The forge signs with {@code kes.skey} while the header carries
 * {@code opcert.hotKesVKey()}, so an operator who regenerates one file and keeps the other booted
 * clean, won slots, and had every block rejected network-wide as {@code InvalidKesSignatureOCERT}
 * with no local signal.
 *
 * <p>{@link PoolKeys#loadForForging} is the producer-boot load: it must refuse both mismatches and
 * accept every internally consistent key set. {@link PoolKeys#loadFrom} stays the permissive load
 * for consumers that never KES-sign (the leadership-schedule emitter, the Mithril signer).
 */
final class Regression_c_kesoc_kes_key_must_match_the_opcert {

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static byte[] byteStringCbor(byte[] raw) {
    return new CborWriter().writeBytes(raw).toByteArray();
  }

  private static void writeEnvelope(Path file, byte[] cbor) throws IOException {
    Files.writeString(file, "{\"cborHex\":\"" + HexFormat.of().formatHex(cbor) + "\"}");
  }

  /** Write a three-secret pool key dir: {@code kes.skey}, {@code vrf.skey}, {@code opcert.cert}. */
  private static Path writeKeyDir(
      Path dir, Sum6Kes.SignKey kes, OperationalCert opcert, byte[] coldVkey) throws IOException {
    Files.createDirectories(dir);
    writeEnvelope(dir.resolve("kes.skey"), byteStringCbor(Sum6Kes.serialize(kes)));
    writeEnvelope(dir.resolve("vrf.skey"), byteStringCbor(bytes(90, 64)));
    writeEnvelope(
        dir.resolve("opcert.cert"),
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(4)
            .writeBytes(opcert.hotKesVKey())
            .writeUInt(opcert.counter())
            .writeUInt(opcert.kesPeriod())
            .writeBytes(opcert.coldSignature())
            .writeBytes(coldVkey)
            .toByteArray());
    return dir;
  }

  private static final byte[] COLD_SECRET = bytes(40, Ed25519.SECRET_KEY_SIZE);
  private static final byte[] COLD_VKEY = Ed25519.derivePublicKey(COLD_SECRET);

  private static Sum6Kes.SignKey kes(int seed) {
    return Sum6Kes.genKey(bytes(seed, Sum6Kes.SEED_SIZE));
  }

  private static void assertRefused(Path dir, String mustMention) {
    IOException refused = assertThrows(IOException.class, () -> PoolKeys.loadForForging(dir));
    String message = String.valueOf(refused.getMessage()).toLowerCase(Locale.ROOT);
    assertTrue(
        message.contains(mustMention),
        "the refusal must name the " + mustMention + " problem, got: " + refused.getMessage());
  }

  /**
   * (−) A {@code kes.skey} regenerated under a still-valid op-cert for a DIFFERENT hot key. The
   * op-cert verifies, so only the binding check can catch it. Red before the fix: the load succeeds
   * and the forge would sign every block with a key the header does not carry.
   */
  @Test
  void aKesKeyTheOpcertDoesNotAuthorizeIsRefused(@TempDir Path dir) throws IOException {
    Sum6Kes.SignKey onDisk = kes(1);
    byte[] otherHot = Sum6Kes.verificationKey(kes(2));
    OperationalCert opcert = OperationalCert.issue(COLD_SECRET, otherHot, 3, 5);
    assertRefused(writeKeyDir(dir, onDisk, opcert, COLD_VKEY), "kes.skey");
  }

  /**
   * (−) The binding holds but the cold signature does not verify — a corrupted or hand-edited
   * op-cert (here its counter was bumped after signing, the shape of a botched rotation). Every
   * header carrying it fails the network's op-cert check. Red before the fix: it loads.
   */
  @Test
  void anOpcertWhoseColdSignatureDoesNotVerifyIsRefused(@TempDir Path dir) throws IOException {
    Sum6Kes.SignKey key = kes(3);
    OperationalCert signed = OperationalCert.issue(COLD_SECRET, Sum6Kes.verificationKey(key), 3, 5);
    OperationalCert tampered =
        new OperationalCert(signed.hotKesVKey(), 4, signed.kesPeriod(), signed.coldSignature());
    assertRefused(writeKeyDir(dir, key, tampered, COLD_VKEY), "cold signature");
  }

  /**
   * (−) A valid op-cert signed by a different cold key than the pool's. Red before the fix: it
   * loads, and the network rejects the pool's every block.
   */
  @Test
  void anOpcertSignedByAnotherColdKeyIsRefused(@TempDir Path dir) throws IOException {
    Sum6Kes.SignKey key = kes(4);
    OperationalCert foreign =
        OperationalCert.issue(bytes(70, 32), Sum6Kes.verificationKey(key), 3, 5);
    assertRefused(writeKeyDir(dir, key, foreign, COLD_VKEY), "cold signature");
  }

  /** (+) A consistent key set loads, and loads to the same keys the permissive load returns. */
  @Test
  void aConsistentKeySetLoads(@TempDir Path dir) throws IOException {
    Sum6Kes.SignKey key = kes(5);
    OperationalCert opcert = OperationalCert.issue(COLD_SECRET, Sum6Kes.verificationKey(key), 7, 3);
    Path keys = writeKeyDir(dir, key, opcert, COLD_VKEY);
    PoolKeys forging = assertDoesNotThrow(() -> PoolKeys.loadForForging(keys));
    PoolKeys plain = PoolKeys.loadFrom(keys);
    assertArrayEquals(Sum6Kes.serialize(plain.kes()), Sum6Kes.serialize(forging.kes()));
    assertArrayEquals(plain.opcert().coldSignature(), forging.opcert().coldSignature());
  }

  /**
   * (+) A KES key already evolved past period 0 still matches its op-cert: the Sum-KES verification
   * key is the root hash, which evolution never changes. A check that re-derived a per-period key
   * would refuse a live producer's persisted key.
   */
  @Test
  void anEvolvedKesKeyStillMatchesItsOpcert(@TempDir Path dir) throws IOException {
    Sum6Kes.SignKey key = kes(6);
    byte[] hot = Sum6Kes.verificationKey(key);
    for (int period = 0; period < 9; period++) {
      key = Sum6Kes.update(key, period);
    }
    OperationalCert opcert = OperationalCert.issue(COLD_SECRET, hot, 0, 0);
    Path keys = writeKeyDir(dir, key, opcert, COLD_VKEY);
    assertDoesNotThrow(() -> PoolKeys.loadForForging(keys));
  }

  /**
   * (+) The permissive load is unchanged: a VRF-only consumer still loads a key set whose op-cert
   * is a placeholder (the shape the leadership-schedule tests write). The forging load refuses it.
   */
  @Test
  void thePermissiveLoadStillAcceptsAPlaceholderOpcert(@TempDir Path dir) throws IOException {
    OperationalCert placeholder = new OperationalCert(new byte[32], 0, 0, new byte[64]);
    Path keys = writeKeyDir(dir, kes(7), placeholder, COLD_VKEY);
    assertDoesNotThrow(() -> PoolKeys.loadFrom(keys));
    assertRefused(keys, "kes.skey");
  }

  /**
   * (+) The signature half accepts real cardano-cli op-certs. The two committed devnet pool dirs
   * carry {@code opcert.cert} files issued by stock {@code cardano-cli node issue-op-cert} (their
   * {@code kes.skey} secrets are not committed; the KES half is proven over the local key corpus by
   * {@link PoolKeysForgeBindingCorpusDiagnostic}). A one-bit flip of the same signature is refused,
   * so the positive arm cannot pass vacuously.
   */
  @Test
  void realCardanoCliOpcertsVerify() throws IOException {
    for (String pool : new String[] {"pool1", "pool2"}) {
      Path file =
          Path.of("src/integrationTest/resources/devnet/dev2bean/pools-keys", pool, "opcert.cert");
      PoolKeys.OpcertFile real = PoolKeys.readOpcert(file);
      assertTrue(
          PoolKeys.opcertSignatureVerifies(real.opcert(), real.coldVerificationKey()),
          pool + ": a cardano-cli-issued op-cert must verify under its own cold key");
      byte[] flipped = real.opcert().coldSignature().clone();
      flipped[0] ^= 1;
      OperationalCert corrupt =
          new OperationalCert(
              real.opcert().hotKesVKey(),
              real.opcert().counter(),
              real.opcert().kesPeriod(),
              flipped);
      assertTrue(
          !PoolKeys.opcertSignatureVerifies(corrupt, real.coldVerificationKey()),
          pool + ": a one-bit-flipped signature must not verify");
    }
  }
}
