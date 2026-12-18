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
package com.zw3rk.bean.node.wallet;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqSignatures;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code bean-wallet --profile iog}: raw ML-DSA-44 keygen/address/sign/opcert (no CIP-0206
 * framing; credential = Blake2b-224 of the raw key), the IOG KES keygen, and profile/algorithm
 * pairing refusals. Expectations are recomputed from the raw keys with {@link PqSignatures},
 * not taken from the code under test.
 */
final class WalletCliMainPqIogTest {

  private static final HexFormat HEX = HexFormat.of();

  @TempDir Path dir;

  private record Result(int status, String out, String err) {}

  private static Result run(String... args) throws Exception {
    ByteArrayOutputStream outBytes = new ByteArrayOutputStream();
    ByteArrayOutputStream errBytes = new ByteArrayOutputStream();
    int status =
        WalletCliMain.run(
            args,
            new PrintStream(outBytes, true, StandardCharsets.UTF_8),
            new PrintStream(errBytes, true, StandardCharsets.UTF_8));
    return new Result(
        status,
        outBytes.toString(StandardCharsets.UTF_8),
        errBytes.toString(StandardCharsets.UTF_8));
  }

  private static byte[] seed32(byte fill) {
    byte[] s = new byte[32];
    Arrays.fill(s, fill);
    return s;
  }

  private static String hex(byte[] b) {
    return HEX.formatHex(b);
  }

  @Test
  void iogKeygenWritesRawPayloadsAndCredential() throws Exception {
    byte[] seed = seed32((byte) 0x21);
    Path skey = dir.resolve("pay.skey");
    Path vkey = dir.resolve("pay.vkey");
    Result r =
        run(
            "pq-keygen",
            "--profile",
            "iog",
            "--alg",
            "ml-dsa-44",
            "--kind",
            "payment",
            "--seed-hex",
            hex(seed),
            "--skey-out",
            skey.toString(),
            "--vkey-out",
            vkey.toString());
    assertEquals(0, r.status(), r.err());
    byte[] rawPk = PqSignatures.publicKey(PqAlgId.ML_DSA_44, seed);
    assertEquals(1312, rawPk.length);
    assertEquals("PaymentSigningKeyMLDSA44", PqWalletKeys.readEnvelope(skey).type());
    assertEquals("PaymentVerificationKeyMLDSA44", PqWalletKeys.readEnvelope(vkey).type());
    assertArrayEquals(seed, PqWalletKeys.readEnvelope(skey).payload());
    assertArrayEquals(rawPk, PqWalletKeys.readEnvelope(vkey).payload());
    assertTrue(r.out().contains("key_hash  " + hex(Blake2b.hash224(rawPk))), r.out());
    assertTrue(r.out().contains("profile   iog"), r.out());
  }

  @Test
  void iogAddressHashesRawKeys() throws Exception {
    Path payVkey = dir.resolve("pay.vkey");
    Path stakeVkey = dir.resolve("stake.vkey");
    assertEquals(
        0,
        run(
                "pq-keygen",
                "--profile",
                "iog",
                "--alg",
                "ml-dsa-44",
                "--kind",
                "payment",
                "--seed-hex",
                hex(seed32((byte) 0x22)),
                "--skey-out",
                dir.resolve("pay.skey").toString(),
                "--vkey-out",
                payVkey.toString())
            .status());
    assertEquals(
        0,
        run(
                "pq-keygen",
                "--profile",
                "iog",
                "--alg",
                "ml-dsa-44",
                "--kind",
                "stake",
                "--seed-hex",
                hex(seed32((byte) 0x23)),
                "--skey-out",
                dir.resolve("stake.skey").toString(),
                "--vkey-out",
                stakeVkey.toString())
            .status());

    Result r =
        run(
            "pq-address",
            "--profile",
            "iog",
            "--type",
            "base",
            "--payment-vkey-file",
            payVkey.toString(),
            "--stake-vkey-file",
            stakeVkey.toString(),
            "--network-id",
            "0");
    assertEquals(0, r.status(), r.err());
    byte[] payHash =
        Blake2b.hash224(PqSignatures.publicKey(PqAlgId.ML_DSA_44, seed32((byte) 0x22)));
    byte[] stakeHash =
        Blake2b.hash224(PqSignatures.publicKey(PqAlgId.ML_DSA_44, seed32((byte) 0x23)));
    assertTrue(r.out().contains("payment_hash " + hex(payHash)), r.out());
    assertTrue(r.out().contains("stake_hash   " + hex(stakeHash)), r.out());
    assertTrue(
        r.out().contains("address " + PqWalletKeys.baseAddressFromHashes(payHash, stakeHash, 0)),
        r.out());
  }

  @Test
  void iogSignProducesRawWitness() throws Exception {
    byte[] seed = seed32((byte) 0x24);
    Path skey = dir.resolve("pay.skey");
    assertEquals(
        0,
        run(
                "pq-keygen",
                "--profile",
                "iog",
                "--alg",
                "ml-dsa-44",
                "--kind",
                "payment",
                "--seed-hex",
                hex(seed),
                "--skey-out",
                skey.toString(),
                "--vkey-out",
                dir.resolve("pay.vkey").toString())
            .status());
    byte[] txHash = seed32((byte) 0x25);
    Path outFile = dir.resolve("witness.hex");
    Result r =
        run(
            "pq-sign",
            "--profile",
            "iog",
            "--tx-hash",
            hex(txHash),
            "--skey",
            skey.toString(),
            "--out-file",
            outFile.toString());
    assertEquals(0, r.status(), r.err());

    byte[] witnessCbor = HEX.parseHex(Files.readString(outFile).trim());
    CborReader reader = new CborReader(MemorySegment.ofArray(witnessCbor));
    assertEquals(1, reader.readArrayHeader());
    assertEquals(2, reader.readArrayHeader());
    byte[] vkey = CborSegments.bytes(reader.readByteString());
    byte[] sig = CborSegments.bytes(reader.readByteString());
    assertEquals(1312, vkey.length);
    assertEquals(2420, sig.length);
    assertArrayEquals(PqSignatures.publicKey(PqAlgId.ML_DSA_44, seed), vkey);
    assertTrue(PqSignatures.verify(PqAlgId.ML_DSA_44, vkey, txHash, sig));
  }

  @Test
  void iogOpCertIssuesRawCertificate() throws Exception {
    byte[] coldSeed = seed32((byte) 0x26);
    Path coldSkey = dir.resolve("cold.skey");
    assertEquals(
        0,
        run(
                "pq-keygen",
                "--profile",
                "iog",
                "--alg",
                "ml-dsa-44",
                "--kind",
                "cold",
                "--seed-hex",
                hex(coldSeed),
                "--skey-out",
                coldSkey.toString(),
                "--vkey-out",
                dir.resolve("cold.vkey").toString())
            .status());
    // IOG KES keygen under the same profile.
    Path kesSkey = dir.resolve("kes.skey");
    Path kesVkey = dir.resolve("kes.vkey");
    Result kes =
        run(
            "pq-keygen",
            "--profile",
            "iog",
            "--alg",
            "hashed-compact-sum6-kes-ml-dsa-44",
            "--seed-hex",
            hex(seed32((byte) 0x27)),
            "--skey-out",
            kesSkey.toString(),
            "--vkey-out",
            kesVkey.toString());
    assertEquals(0, kes.status(), kes.err());
    assertEquals(
        PqWalletKeys.IOG_KES_SIGNING_TYPE, PqWalletKeys.readEnvelope(kesSkey).type());
    byte[] hotVk = PqWalletKeys.parseIogKesVkeyFile(kesVkey);
    assertEquals(32, hotVk.length);

    Path certOut = dir.resolve("opcert.cert");
    Result r =
        run(
            "pq-opcert",
            "--profile",
            "iog",
            "--cold-skey",
            coldSkey.toString(),
            "--kes-vkey-file",
            kesVkey.toString(),
            "--issue-counter",
            "1",
            "--kes-period",
            "2",
            "--out-file",
            certOut.toString());
    assertEquals(0, r.status(), r.err());
    byte[] rawColdPk = PqSignatures.publicKey(PqAlgId.ML_DSA_44, coldSeed);
    assertTrue(r.out().contains("pool          " + hex(Blake2b.hash224(rawColdPk))), r.out());

    PqWalletKeys.Envelope env = PqWalletKeys.readEnvelope(certOut);
    CborReader reader = new CborReader(MemorySegment.ofArray(env.cbor()));
    assertEquals(2, reader.readArrayHeader());
    assertEquals(4, reader.readArrayHeader());
    byte[] certHot = CborSegments.bytes(reader.readByteString());
    assertArrayEquals(hotVk, certHot);
    assertEquals(1, reader.readUInt());
    assertEquals(2, reader.readUInt());
    byte[] certSig = CborSegments.bytes(reader.readByteString());
    assertEquals(2420, certSig.length);
    byte[] certCold = CborSegments.bytes(reader.readByteString());
    assertArrayEquals(rawColdPk, certCold);
    assertTrue(PqWalletKeys.verifyOpCertIog(certCold, certHot, 1, 2, certSig));
  }

  @Test
  void profilePairingRefusals() throws Exception {
    Path skey = dir.resolve("x.skey");
    Path vkey = dir.resolve("x.vkey");
    // The IOG KES does not exist under the default (dingo) profile.
    Result dingoKes =
        run(
            "pq-keygen",
            "--alg",
            "hashed-compact-sum6-kes-ml-dsa-44",
            "--seed-hex",
            hex(seed32((byte) 1)),
            "--skey-out",
            skey.toString(),
            "--vkey-out",
            vkey.toString());
    assertEquals(2, dingoKes.status());
    assertTrue(dingoKes.err().contains("--profile iog"), dingoKes.err());

    // Non-ML-DSA-44 signature keys do not exist under --profile iog.
    Result iogFnDsa =
        run(
            "pq-keygen",
            "--profile",
            "iog",
            "--alg",
            "fn-dsa-512",
            "--kind",
            "payment",
            "--seed-hex",
            hex(seed32((byte) 2)),
            "--skey-out",
            skey.toString(),
            "--vkey-out",
            vkey.toString());
    assertEquals(2, iogFnDsa.status());
    assertTrue(iogFnDsa.err().contains("ml-dsa-44"), iogFnDsa.err());

    // An unknown profile value is refused by every verb's parser.
    Result badProfile =
        run("pq-keygen", "--profile", "blink", "--alg", "ml-dsa-44", "--skey-out", skey.toString());
    assertEquals(2, badProfile.status());
    assertTrue(badProfile.err().contains("iog|dingo"), badProfile.err());

    // Dingo keygen (no --profile) is unchanged in shape: CIP-0206 object payloads.
    Path dingoSkey = dir.resolve("d.skey");
    Path dingoVkey = dir.resolve("d.vkey");
    Result dingo =
        run(
            "pq-keygen",
            "--alg",
            "ml-dsa-44",
            "--kind",
            "payment",
            "--seed-hex",
            hex(seed32((byte) 3)),
            "--skey-out",
            dingoSkey.toString(),
            "--vkey-out",
            dingoVkey.toString());
    assertEquals(0, dingo.status(), dingo.err());
    byte[] dingoPayload = PqWalletKeys.readEnvelope(dingoVkey).payload();
    assertEquals(1316, dingoPayload.length); // CIP-0206 object: 4-byte header + 1312-byte key
  }
}
