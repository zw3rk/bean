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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * L-KEYREG1ST — the tag-19 registration tool must never silently pick one key out of a rotation
 * pair.
 *
 * <p>Since {@code prototype-2026w38} a pool's {@code leios-bls.skey} may hold a JSON <b>array</b>
 * of key envelopes so the pool keeps voting across the boundary where its registered key expires
 * (374 epochs ≈ 93 days). The runbook writes that array <b>previous first</b>:
 *
 * <pre>[ {"cborHex": "5820&lt;previous&gt;"}, {"cborHex": "5820&lt;current&gt;"} ]</pre>
 *
 * <p>The tool used to call {@code LeiosOperatorBlsKey.loadFromPoolDir}, which answers {@code
 * all.get(0)} — the <b>previous, superseded</b> key. A pool certificate is a FULL REPLACEMENT, so
 * submitting that certificate rolls the pool back onto the key it is rotating away from and the
 * pool goes mute at exactly the boundary the pair exists to cover. That is the same class of
 * silent muting as an omitted {@code leios_key} (5 of 10 magic-164 pools, 0 votes and 0 forges,
 * on-chain registration state rather than diffusion).
 *
 * <p>So: with more than one key on disk the tool REFUSES and names every key, and the operator
 * selects one explicitly with {@code --pubkey}. One key on disk is unambiguous and still works
 * with no new argument.
 */
final class Regression_l_keyreg1st_registration_tool_refuses_a_rotation_pair {

  private static final HexFormat HEX = HexFormat.of();

  /** Two distinct, deterministic operator scalars: the rotation pair, previous first. */
  private static final BigInteger PREVIOUS = BigInteger.valueOf(0x9e3779b9L);
  private static final BigInteger CURRENT = BigInteger.valueOf(0x7f4a7c15L);

  /**
   * (−) The rotation pair. Before the fix the tool exited 0 and printed a certificate over the
   * PREVIOUS key — the superseded one. It must refuse instead, and no certificate may be printed.
   */
  @Test
  void aRotationPairIsRefusedRatherThanRegisteringTheFirstKey(@TempDir Path root) throws Exception {
    Path dir = poolDir(root, 31);
    writeKeyArray(dir, PREVIOUS, CURRENT);

    Run r = run("--pool-keys", dir.toString());

    assertNotEquals(0, r.status(), "a rotation pair must not silently register one of its keys");
    assertFalse(
        r.out().contains("certificate           "),
        "no certificate may be emitted for an unselected key:\n" + r.out());
    // The refusal names BOTH keys, so the operator can pass the right one back in.
    assertTrue(r.out().contains(vkeyHex(PREVIOUS)), "prints the previous key:\n" + r.out());
    assertTrue(r.out().contains(vkeyHex(CURRENT)), "prints the current key:\n" + r.out());
    assertTrue(r.err().contains("--pubkey"), "names the way out:\n" + r.err());
  }

  /** (+) With {@code --pubkey} naming the CURRENT key, the certificate is over that key. */
  @Test
  void pubkeySelectsTheNamedKeyOfThePair(@TempDir Path root) throws Exception {
    Path dir = poolDir(root, 37);
    writeKeyArray(dir, PREVIOUS, CURRENT);

    Run r = run("--pool-keys", dir.toString(), "--pubkey", vkeyHex(CURRENT));

    assertEquals(0, r.status(), r.err());
    assertTrue(
        r.out().contains("bls_pubkey            " + vkeyHex(CURRENT)),
        "the certificate is over the SELECTED key:\n" + r.out());
    assertFalse(
        r.out().contains("bls_pubkey            " + vkeyHex(PREVIOUS)),
        "and never over the superseded one:\n" + r.out());
  }

  /** (−) A {@code --pubkey} this pool does not hold is refused, not silently ignored. */
  @Test
  void anUnheldPubkeyIsRefused(@TempDir Path root) throws Exception {
    Path dir = poolDir(root, 41);
    writeKeyArray(dir, PREVIOUS, CURRENT);

    Run r = run("--pool-keys", dir.toString(), "--pubkey", vkeyHex(BigInteger.valueOf(0xabcdefL)));

    assertNotEquals(0, r.status(), "an unheld key must not be registered");
    assertFalse(r.out().contains("certificate           "), r.out());
  }

  /** (+) One key on disk is unambiguous: the tool still works with no new argument. */
  @Test
  void aSingleKeyStillNeedsNoArgument(@TempDir Path root) throws Exception {
    Path dir = poolDir(root, 43);
    new LeiosOperatorBlsKey(CURRENT).writeTo(dir.resolve(LeiosOperatorBlsKey.FILE_NAME));

    Run r = run("--pool-keys", dir.toString());

    assertEquals(0, r.status(), r.err());
    assertTrue(r.out().contains("bls_pubkey            " + vkeyHex(CURRENT)), r.out());
    assertTrue(r.out().contains("certificate           "), r.out());
  }

  // ---- harness -------------------------------------------------------------------------------

  private record Run(int status, String out, String err) {}

  private static Run run(String... args) throws IOException {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int status;
    try (PrintStream o = new PrintStream(out, true, StandardCharsets.UTF_8);
        PrintStream e = new PrintStream(err, true, StandardCharsets.UTF_8)) {
      status = LeiosKeyRegistrationMain.run(args, o, e);
    }
    return new Run(
        status, out.toString(StandardCharsets.UTF_8), err.toString(StandardCharsets.UTF_8));
  }

  private static String vkeyHex(BigInteger secret) {
    return HEX.formatHex(new LeiosOperatorBlsKey(secret).verificationKey());
  }

  /** {@code leios-bls.skey} holding the w38 array, previous first — exactly the runbook shape. */
  private static void writeKeyArray(Path dir, BigInteger previous, BigInteger current)
      throws IOException {
    Files.writeString(
        dir.resolve(LeiosOperatorBlsKey.FILE_NAME),
        "[\n" + envelope(previous) + ",\n" + envelope(current) + "\n]\n");
  }

  private static String envelope(BigInteger secret) {
    byte[] scalar = new byte[LeiosOperatorBlsKey.SCALAR_LENGTH];
    byte[] be = secret.toByteArray();
    int from = Math.max(0, be.length - scalar.length);
    int len = be.length - from;
    System.arraycopy(be, from, scalar, scalar.length - len, len);
    return "{\"type\":\"LeiosBlsSigningKey_bls12381\",\"description\":\"\",\"cborHex\":\""
        + HEX.formatHex(new CborWriter().writeBytes(scalar).toByteArray())
        + "\"}";
  }

  /** A synthetic but internally consistent pool key directory (kes/vrf/opcert + cold vkey). */
  private static Path poolDir(Path root, int seedBase) throws IOException {
    Path dir = Files.createDirectories(root.resolve("pool-" + seedBase));
    Sum6Kes.SignKey kes = Sum6Kes.genKey(seedBytes(seedBase, Sum6Kes.SEED_SIZE));
    byte[] coldSecret = seedBytes(seedBase + 1, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(seedBytes(seedBase + 2, Vrf.SEED_SIZE));
    OperationalCert opcert =
        OperationalCert.issue(coldSecret, Sum6Kes.verificationKey(kes), 7, 3);

    writeEnvelope(dir.resolve("kes.skey"), Sum6Kes.serialize(kes));
    writeEnvelope(dir.resolve("vrf.skey"), vrf.secretKey());
    Files.writeString(
        dir.resolve("opcert.cert"),
        "{\"cborHex\":\""
            + HEX.formatHex(
                new CborWriter()
                    .writeArrayHeader(2)
                    .writeArrayHeader(4)
                    .writeBytes(opcert.hotKesVKey())
                    .writeUInt(opcert.counter())
                    .writeUInt(opcert.kesPeriod())
                    .writeBytes(opcert.coldSignature())
                    .writeBytes(coldVkey)
                    .toByteArray())
            + "\"}");
    return dir;
  }

  private static void writeEnvelope(Path file, byte[] raw) throws IOException {
    Files.writeString(
        file,
        "{\"cborHex\":\""
            + HEX.formatHex(new CborWriter().writeBytes(raw).toByteArray())
            + "\"}");
  }

  private static byte[] seedBytes(int base, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (base + i);
    }
    return a;
  }
}
