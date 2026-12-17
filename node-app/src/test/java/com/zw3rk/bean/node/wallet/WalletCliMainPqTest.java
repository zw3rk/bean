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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqSignatures;
import com.zw3rk.bean.crypto.pq.PqSum6Kes;
import com.zw3rk.bean.node.Bech32Support;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The {@code pq-*} verbs of {@code bean-wallet}: bursa-compatible PQ key envelopes, CIP-0206
 * credential addresses, witness signing and operational certificates. Seed-derivation vectors are
 * bursa's own ({@code pq_test.go}, computed independently there from the zero-entropy root);
 * credential and address expectations are recomputed in the test from the public key object, not
 * taken from the code under test.
 */
final class WalletCliMainPqTest {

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

  private static byte[] pattern(int n) {
    byte[] out = new byte[n];
    for (int i = 0; i < n; i++) {
      out[i] = (byte) (i + 1);
    }
    return out;
  }

  private Result keygen(String alg, String kind, byte[] seed, String stem) throws Exception {
    return run(
        "pq-keygen",
        "--alg",
        alg,
        "--kind",
        kind,
        "--seed-hex",
        HEX.formatHex(seed),
        "--skey-out",
        dir.resolve(stem + ".skey").toString(),
        "--vkey-out",
        dir.resolve(stem + ".vkey").toString());
  }

  private static String bech32Payload(String bech32) {
    int sep = bech32.lastIndexOf('1');
    String hrp = bech32.substring(0, sep);
    int[] values = new int[bech32.length() - sep - 1];
    for (int i = 0; i < values.length; i++) {
      values[i] = Bech32Support.CHARSET.indexOf(bech32.charAt(sep + 1 + i));
    }
    assertTrue(Bech32Support.verifyChecksum(Bech32Support.hrpExpand(hrp), values), bech32);
    return hrp
        + ":"
        + HEX.formatHex(Bech32Support.bits5to8(Arrays.copyOf(values, values.length - 6)));
  }

  // ---- derivation vectors (bursa pq_test.go, zero-entropy root) ----------------

  @Test
  void deriveSeedMatchesBursaVectors() {
    byte[] zeroEntropy = new byte[32];
    assertEquals(
        "f0b0cfcddfa4530218e252be6a95d0d4835a83446b6dfd6e4ad0d563c119f380",
        HEX.formatHex(PqWalletKeys.deriveSeedFromEntropy(zeroEntropy, "payment", 0, 0, 32)));
    assertEquals(
        "a34b82179e628ffcd9646cf10aca17243a3d25e26514e3973afe503eefac8823",
        HEX.formatHex(PqWalletKeys.deriveSeedFromEntropy(zeroEntropy, "payment", 1, 2, 32)));
    assertEquals(
        "253cd06d2dba07ae388de33e60d90faebd34f4b2cb7c1896cbfc747bd0e315db3c653e326efafe4a323d288d3393fe24",
        HEX.formatHex(PqWalletKeys.deriveSeedFromEntropy(zeroEntropy, "committee-cold", 0, 0, 48)));
    assertEquals(
        "521ce267780c6dd0d32d41aeedfbad79a0a039b5045e0a819e5a631e7111e0fe",
        HEX.formatHex(PqWalletKeys.deriveSeedFromEntropy(zeroEntropy, "pool-cold", 0, 0, 32)));
    assertEquals(
        "e5e3b37128204eebd5eccf5ba65a7c4c9c89853471c5f47e1a28abfb6ef0c553",
        HEX.formatHex(PqWalletKeys.deriveSeedFromEntropy(zeroEntropy, "vrf", 0, 0, 32)));
    assertEquals(
        "8642f0939b02b8c69eebed7f974d418c8313b8df738c4e444357d56b2f0b3516",
        HEX.formatHex(PqWalletKeys.deriveSeedFromEntropy(zeroEntropy, "kes", 0, 0, 32)));
  }

  @Test
  void entropyKeygenDerivesTheBursaSeed() throws Exception {
    Result r =
        run(
            "pq-keygen",
            "--alg",
            "ml-dsa-44",
            "--kind",
            "payment",
            "--entropy-hex",
            HEX.formatHex(new byte[32]),
            "--account",
            "1",
            "--index",
            "2",
            "--skey-out",
            dir.resolve("pay.skey").toString(),
            "--vkey-out",
            dir.resolve("pay.vkey").toString());
    assertEquals(0, r.status(), r.err());
    PqWalletKeys.SigSkey key = PqWalletKeys.parseSigSkeyFile(dir.resolve("pay.skey"));
    assertEquals(
        "a34b82179e628ffcd9646cf10aca17243a3d25e26514e3973afe503eefac8823",
        HEX.formatHex(key.seed()));
  }

  // ---- BIP39 mnemonic decoding -------------------------------------------------

  private static final String ZERO_12 =
      "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon"
          + " about";
  private static final String ZERO_24 =
      "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon"
          + " abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon"
          + " abandon abandon art";

  @Test
  void mnemonicDecodesKnownVectors() {
    // BIP39 reference vectors: zero entropy and 0x7f entropy, checksum included.
    assertArrayEquals(new byte[16], PqWalletKeys.entropyFromMnemonic(ZERO_12));
    assertArrayEquals(new byte[32], PqWalletKeys.entropyFromMnemonic(ZERO_24));
    byte[] sevenF = new byte[16];
    Arrays.fill(sevenF, (byte) 0x7F);
    assertArrayEquals(
        sevenF,
        PqWalletKeys.entropyFromMnemonic(
            "legal winner thank year wave sausage worth useful legal winner thank yellow"));
    assertEquals(ZERO_12, PqWalletKeys.mnemonicFromEntropy(new byte[16]));
    assertEquals(ZERO_24, PqWalletKeys.mnemonicFromEntropy(new byte[32]));
    assertArrayEquals(
        pattern(32),
        PqWalletKeys.entropyFromMnemonic(PqWalletKeys.mnemonicFromEntropy(pattern(32))));
  }

  @Test
  void mnemonicRejectionsNameTheDefect() {
    IllegalArgumentException checksum =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                PqWalletKeys.entropyFromMnemonic(
                    "abandon abandon abandon abandon abandon abandon abandon abandon abandon"
                        + " abandon abandon ability"));
    assertTrue(checksum.getMessage().contains("checksum"), checksum.getMessage());
    IllegalArgumentException unknown =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                PqWalletKeys.entropyFromMnemonic(
                    "notaword abandon abandon abandon abandon abandon abandon abandon abandon"
                        + " abandon abandon about"));
    assertTrue(unknown.getMessage().contains("not in the BIP39"), unknown.getMessage());
    IllegalArgumentException count =
        assertThrows(
            IllegalArgumentException.class,
            () -> PqWalletKeys.entropyFromMnemonic("abandon abandon abandon"));
    assertTrue(count.getMessage().contains("must be 12"), count.getMessage());
  }

  @Test
  void mnemonicKeygenDerivesTheSameSeedAsItsEntropy() throws Exception {
    // The 24-word zero phrase is the 32-byte zero entropy: the bursa payment vector applies.
    Result byMnemonic =
        run(
            "pq-keygen",
            "--alg",
            "ml-dsa-44",
            "--kind",
            "payment",
            "--mnemonic-phrase",
            ZERO_24,
            "--skey-out",
            dir.resolve("mn.skey").toString(),
            "--vkey-out",
            dir.resolve("mn.vkey").toString());
    assertEquals(0, byMnemonic.status(), byMnemonic.err());
    assertEquals(
        "f0b0cfcddfa4530218e252be6a95d0d4835a83446b6dfd6e4ad0d563c119f380",
        HEX.formatHex(PqWalletKeys.parseSigSkeyFile(dir.resolve("mn.skey")).seed()));

    // File form and entropy form of the same 12-word phrase agree byte for byte.
    Files.writeString(dir.resolve("words.txt"), ZERO_12 + "\n");
    Result byFile =
        run(
            "pq-keygen",
            "--alg",
            "fn-dsa-512",
            "--kind",
            "cold",
            "--mnemonic-file",
            dir.resolve("words.txt").toString(),
            "--skey-out",
            dir.resolve("mnf.skey").toString(),
            "--vkey-out",
            dir.resolve("mnf.vkey").toString());
    assertEquals(0, byFile.status(), byFile.err());
    Result byEntropy =
        run(
            "pq-keygen",
            "--alg",
            "fn-dsa-512",
            "--kind",
            "cold",
            "--entropy-hex",
            HEX.formatHex(new byte[16]),
            "--skey-out",
            dir.resolve("ent.skey").toString(),
            "--vkey-out",
            dir.resolve("ent.vkey").toString());
    assertEquals(0, byEntropy.status(), byEntropy.err());
    assertArrayEquals(
        PqWalletKeys.parseSigSkeyFile(dir.resolve("ent.skey")).seed(),
        PqWalletKeys.parseSigSkeyFile(dir.resolve("mnf.skey")).seed());
    assertArrayEquals(
        PqWalletKeys.parseSigVkeyFile(dir.resolve("ent.vkey"), new PqAlgId[1], new String[1]),
        PqWalletKeys.parseSigVkeyFile(dir.resolve("mnf.vkey"), new PqAlgId[1], new String[1]));

    // A mnemonic password changes the root (and therefore the seed), as in bursa.
    Result byPassword =
        run(
            "pq-keygen",
            "--alg",
            "ml-dsa-44",
            "--kind",
            "payment",
            "--mnemonic-phrase",
            ZERO_24,
            "--mnemonic-password",
            "test",
            "--skey-out",
            dir.resolve("mnp.skey").toString(),
            "--vkey-out",
            dir.resolve("mnp.vkey").toString());
    assertEquals(0, byPassword.status(), byPassword.err());
    assertNotEquals(
        HEX.formatHex(PqWalletKeys.parseSigSkeyFile(dir.resolve("mn.skey")).seed()),
        HEX.formatHex(PqWalletKeys.parseSigSkeyFile(dir.resolve("mnp.skey")).seed()));

    // A bad-checksum phrase and a mixed source are refusals, not keys.
    Result badChecksum =
        run(
            "pq-keygen",
            "--alg",
            "ml-dsa-44",
            "--kind",
            "payment",
            "--mnemonic-phrase",
            "abandon abandon abandon abandon abandon abandon abandon abandon abandon abandon"
                + " abandon ability",
            "--skey-out",
            dir.resolve("bad.skey").toString(),
            "--vkey-out",
            dir.resolve("bad.vkey").toString());
    assertEquals(2, badChecksum.status());
    Result mixed =
        run(
            "pq-keygen",
            "--alg",
            "ml-dsa-44",
            "--kind",
            "payment",
            "--mnemonic-phrase",
            ZERO_12,
            "--seed-hex",
            HEX.formatHex(pattern(32)),
            "--skey-out",
            dir.resolve("mix.skey").toString(),
            "--vkey-out",
            dir.resolve("mix.vkey").toString());
    assertEquals(2, mixed.status());
  }

  // ---- keygen + envelope round-trip for every signature algorithm -------------

  @Test
  void sigKeygenRoundTripsEveryAlgorithm() throws Exception {
    record Case(String alg, PqAlgId id, String tag) {}
    List<Case> cases =
        List.of(
            new Case("ml-dsa-44", PqAlgId.ML_DSA_44, "mldsa44"),
            new Case("ml-dsa-65", PqAlgId.ML_DSA_65, "mldsa65"),
            new Case("ml-dsa-87", PqAlgId.ML_DSA_87, "mldsa87"),
            new Case("slh-dsa-sha2-128s", PqAlgId.SLH_DSA_SHA2_128S, "slhdsa_sha2_128s"),
            new Case("fn-dsa-512", PqAlgId.FN_DSA_512, "fndsa512"));
    for (Case c : cases) {
      byte[] seed = pattern(PqSignatures.seedSize(c.id()));
      Result r = keygen(c.alg(), "payment", seed, c.alg());
      assertEquals(0, r.status(), c.alg() + ": " + r.err());
      Path skeyFile = dir.resolve(c.alg() + ".skey");
      Path vkeyFile = dir.resolve(c.alg() + ".vkey");
      assertEquals(
          PqWalletKeys.readEnvelope(skeyFile).type(),
          "PaymentSigningKeyPQ_" + c.tag() + "_EXPERIMENTAL");
      assertEquals(
          PqWalletKeys.readEnvelope(vkeyFile).type(),
          "PaymentVerificationKeyPQ_" + c.tag() + "_EXPERIMENTAL");
      PqWalletKeys.SigSkey key = PqWalletKeys.parseSigSkeyFile(skeyFile);
      assertEquals(c.id(), key.alg());
      assertEquals(PqWalletKeys.KIND_PAYMENT, key.kind());
      assertArrayEquals(seed, key.seed());
      PqAlgId[] algOut = new PqAlgId[1];
      String[] kindOut = new String[1];
      byte[] vkeyObject = PqWalletKeys.parseSigVkeyFile(vkeyFile, algOut, kindOut);
      assertEquals(c.id(), algOut[0]);
      assertArrayEquals(PqSignatures.publicKeyObject(c.id(), seed), vkeyObject);
      // Credential parity: Blake2b-224 of the whole object, computed here independently.
      assertArrayEquals(Blake2b.hash224(vkeyObject), key.keyHash());
      assertArrayEquals(Blake2b.hash224(vkeyObject), PqWalletKeys.credentialHash(vkeyObject));
    }
  }

  @Test
  void randomKeygenRoundTrips() throws Exception {
    Result r =
        run(
            "pq-keygen",
            "--alg",
            "ml-dsa-65",
            "--kind",
            "stake",
            "--skey-out",
            dir.resolve("rand.skey").toString(),
            "--vkey-out",
            dir.resolve("rand.vkey").toString());
    assertEquals(0, r.status(), r.err());
    PqWalletKeys.SigSkey key = PqWalletKeys.parseSigSkeyFile(dir.resolve("rand.skey"));
    assertEquals(PqAlgId.ML_DSA_65, key.alg());
    assertArrayEquals(
        PqSignatures.publicKeyObject(PqAlgId.ML_DSA_65, key.seed()), key.verificationKeyObject());
  }

  @Test
  void lavKeygenRoundTrips() throws Exception {
    byte[] seed = pattern(32);
    byte[] paramsSeed = new byte[32];
    Result r =
        run(
            "pq-keygen",
            "--alg",
            "lav",
            "--seed-hex",
            HEX.formatHex(seed),
            "--vrf-seed-hex",
            HEX.formatHex(paramsSeed),
            "--skey-out",
            dir.resolve("vrf.skey").toString(),
            "--vkey-out",
            dir.resolve("vrf.vkey").toString());
    assertEquals(0, r.status(), r.err());
    assertEquals(
        PqWalletKeys.LAV_SIGNING_TYPE, PqWalletKeys.readEnvelope(dir.resolve("vrf.skey")).type());
    assertArrayEquals(seed, PqWalletKeys.parseLavSkeyFile(dir.resolve("vrf.skey")));
    byte[] object = PqWalletKeys.parseLavVkeyFile(dir.resolve("vrf.vkey"));
    assertArrayEquals(PqWalletKeys.lavVerificationKeyObject(paramsSeed, seed), object);
    assertArrayEquals(Blake2b.hash256(object), PqWalletKeys.vrfKeyHash(object));
  }

  @Test
  void kesKeygenRoundTripsBothVariants() throws Exception {
    byte[] msg = "kes-test".getBytes(StandardCharsets.UTF_8);
    for (String alg : List.of("sum6-kes-fn-dsa-512", "hashed-compact-sum6-kes-fn-dsa-512")) {
      String stem = alg.startsWith("hashed") ? "kesh" : "kes";
      Result r =
          run(
              "pq-keygen",
              "--alg",
              alg,
              "--seed-hex",
              HEX.formatHex(pattern(32)),
              "--skey-out",
              dir.resolve(stem + ".skey").toString(),
              "--vkey-out",
              dir.resolve(stem + ".vkey").toString());
      assertEquals(0, r.status(), alg + ": " + r.err());
      PqWalletKeys.KesSkey key = PqWalletKeys.parseKesSkeyFile(dir.resolve(stem + ".skey"));
      assertEquals(0, key.period());
      assertEquals(
          alg.startsWith("hashed") ? PqSum6Kes.Variant.HASHED_COMPACT : PqSum6Kes.Variant.PLAIN,
          key.variant());
      assertArrayEquals(
          PqWalletKeys.parseKesVkeyFile(dir.resolve(stem + ".vkey")), key.verificationKey());
      byte[] sigObject = key.key().signObject(0, msg);
      assertTrue(PqSum6Kes.verifyObject(key.verificationKey(), 0, msg, sigObject));
      assertFalse(PqSum6Kes.verifyObject(key.verificationKey(), 0, pattern(9), sigObject));
    }
  }

  // ---- address derivation parity ----------------------------------------------

  private Path paymentVkey(String stem) throws Exception {
    byte[] seed = pattern(32);
    assertEquals(0, keygen("ml-dsa-44", "payment", seed, stem).status());
    return dir.resolve(stem + ".vkey");
  }

  private Path stakeVkey(String stem) throws Exception {
    byte[] seed = pattern(32);
    Arrays.fill(seed, (byte) 0x5A);
    Result r =
        run(
            "pq-keygen",
            "--alg",
            "ml-dsa-44",
            "--kind",
            "stake",
            "--seed-hex",
            HEX.formatHex(seed),
            "--skey-out",
            dir.resolve(stem + ".skey").toString(),
            "--vkey-out",
            dir.resolve(stem + ".vkey").toString());
    assertEquals(0, r.status(), r.err());
    return dir.resolve(stem + ".vkey");
  }

  private static byte[] vkeyObject(Path file) throws Exception {
    return PqWalletKeys.parseSigVkeyFile(file, new PqAlgId[1], new String[1]);
  }

  @Test
  void addressesCarryTheObjectHashes() throws Exception {
    Path payFile = paymentVkey("pay");
    Path stakeFile = stakeVkey("stake");
    byte[] payHash = Blake2b.hash224(vkeyObject(payFile));
    byte[] stakeHash = Blake2b.hash224(vkeyObject(stakeFile));

    Result base0 =
        run(
            "pq-address",
            "--payment-vkey-file",
            payFile.toString(),
            "--stake-vkey-file",
            stakeFile.toString(),
            "--network-id",
            "0");
    assertEquals(0, base0.status(), base0.err());
    String addr0 =
        base0.out().lines().filter(l -> l.startsWith("address ")).findFirst().orElseThrow();
    byte[] expectedBase0 = new byte[57];
    expectedBase0[0] = 0x00;
    System.arraycopy(payHash, 0, expectedBase0, 1, 28);
    System.arraycopy(stakeHash, 0, expectedBase0, 29, 28);
    assertEquals("addr_test:" + HEX.formatHex(expectedBase0), bech32Payload(addr0.substring(8)));
    assertEquals(
        PqWalletKeys.baseAddress(vkeyObject(payFile), vkeyObject(stakeFile), 0),
        addr0.substring(8));

    Result base1 =
        run(
            "pq-address",
            "--payment-vkey-file",
            payFile.toString(),
            "--stake-vkey-file",
            stakeFile.toString(),
            "--network-id",
            "1");
    assertEquals(0, base1.status(), base1.err());
    String addr1 =
        base1.out().lines().filter(l -> l.startsWith("address ")).findFirst().orElseThrow();
    assertTrue(addr1.substring(8).startsWith("addr1"), addr1);
    byte[] expectedBase1 = expectedBase0.clone();
    expectedBase1[0] = 0x01;
    assertEquals("addr:" + HEX.formatHex(expectedBase1), bech32Payload(addr1.substring(8)));

    Result enterprise =
        run(
            "pq-address",
            "--type",
            "enterprise",
            "--payment-vkey-file",
            payFile.toString(),
            "--network-id",
            "0");
    assertEquals(0, enterprise.status(), enterprise.err());
    String ent =
        enterprise.out().lines().filter(l -> l.startsWith("address ")).findFirst().orElseThrow();
    byte[] expectedEnt = new byte[29];
    expectedEnt[0] = 0x60;
    System.arraycopy(payHash, 0, expectedEnt, 1, 28);
    assertEquals("addr_test:" + HEX.formatHex(expectedEnt), bech32Payload(ent.substring(8)));

    Result reward =
        run(
            "pq-address",
            "--type",
            "reward",
            "--stake-vkey-file",
            stakeFile.toString(),
            "--network-id",
            "0");
    assertEquals(0, reward.status(), reward.err());
    String rew =
        reward.out().lines().filter(l -> l.startsWith("address ")).findFirst().orElseThrow();
    byte[] expectedRew = new byte[29];
    expectedRew[0] = (byte) 0xE0;
    System.arraycopy(stakeHash, 0, expectedRew, 1, 28);
    assertEquals("stake_test:" + HEX.formatHex(expectedRew), bech32Payload(rew.substring(8)));

    // Pool id: the same credential hash over the cold key object, pool1 bech32.
    assertEquals(
        "pool:" + HEX.formatHex(payHash), bech32Payload(PqWalletKeys.poolIdBech32(payHash)));
  }

  // ---- transaction signing -------------------------------------------------------

  @Test
  void pqSignWitnessesVerifyAgainstTheTxHash() throws Exception {
    byte[] txHash = pattern(32);
    assertEquals(0, keygen("ml-dsa-44", "payment", pattern(32), "signer").status());
    Path skey = dir.resolve("signer.skey");
    Result r =
        run(
            "pq-sign",
            "--tx-hash",
            HEX.formatHex(txHash),
            "--skey",
            skey.toString(),
            "--out-file",
            dir.resolve("witnesses.hex").toString());
    assertEquals(0, r.status(), r.err());
    byte[] cbor = HEX.parseHex(Files.readString(dir.resolve("witnesses.hex")).trim());
    CborReader reader = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(1, reader.readArrayHeader());
    assertEquals(2, reader.readArrayHeader());
    byte[] vkey = CborSegments.bytes(reader.readByteString());
    byte[] signature = CborSegments.bytes(reader.readByteString());
    assertFalse(reader.hasRemaining());
    assertTrue(PqSignatures.verifyObject(vkey, txHash, signature));
    byte[] otherHash = pattern(32);
    Arrays.fill(otherHash, (byte) 0x77);
    assertFalse(PqSignatures.verifyObject(vkey, otherHash, signature));

    // Unit form: same witness shape, self-verified.
    PqWalletKeys.SigSkey key = PqWalletKeys.parseSigSkeyFile(skey);
    byte[][] witness = PqWalletKeys.witness(key, txHash);
    assertArrayEquals(vkey, witness[0]);
    assertTrue(PqSignatures.verifyObject(witness[0], txHash, witness[1]));
  }

  // ---- operational certificates ---------------------------------------------------

  @Test
  void pqOpCertIssuesAndVerifies() throws Exception {
    assertEquals(0, keygen("fn-dsa-512", "cold", pattern(32), "cold").status());
    Result kes =
        run(
            "pq-keygen",
            "--alg",
            "hashed-compact-sum6-kes-fn-dsa-512",
            "--seed-hex",
            HEX.formatHex(pattern(32)),
            "--skey-out",
            dir.resolve("hot.skey").toString(),
            "--vkey-out",
            dir.resolve("hot.vkey").toString());
    assertEquals(0, kes.status(), kes.err());
    byte[] hotVk = PqWalletKeys.parseKesVkeyFile(dir.resolve("hot.vkey"));

    Result r =
        run(
            "pq-opcert",
            "--cold-skey",
            dir.resolve("cold.skey").toString(),
            "--kes-vkey-file",
            dir.resolve("hot.vkey").toString(),
            "--issue-counter",
            "3",
            "--kes-period",
            "5",
            "--out-file",
            dir.resolve("opcert.json").toString());
    assertEquals(0, r.status(), r.err());
    PqWalletKeys.Envelope env = PqWalletKeys.readEnvelope(dir.resolve("opcert.json"));
    assertEquals("NodeOperationalCertificate", env.type());

    CborReader reader = new CborReader(MemorySegment.ofArray(env.cbor()));
    assertEquals(2, reader.readArrayHeader());
    assertEquals(4, reader.readArrayHeader());
    assertArrayEquals(hotVk, CborSegments.bytes(reader.readByteString()));
    assertEquals(3, reader.readUInt());
    assertEquals(5, reader.readUInt());
    byte[] signature = CborSegments.bytes(reader.readByteString());
    byte[] coldVkey = CborSegments.bytes(reader.readByteString());
    assertFalse(reader.hasRemaining());

    assertTrue(PqWalletKeys.verifyOpCert(coldVkey, hotVk, 3, 5, signature));
    assertFalse(PqWalletKeys.verifyOpCert(coldVkey, hotVk, 4, 5, signature));
    assertFalse(PqWalletKeys.verifyOpCert(coldVkey, hotVk, 3, 6, signature));
    // The signable bytes are the raw concatenation, not CBOR.
    byte[] signable = PqWalletKeys.opCertSignable(hotVk, 3, 5);
    assertEquals(48, signable.length);
    assertArrayEquals(hotVk, Arrays.copyOf(signable, 32));
    assertTrue(PqSignatures.verifyObject(coldVkey, signable, signature));
    // Pool id is the cold credential hash.
    assertArrayEquals(Blake2b.hash224(coldVkey), PqWalletKeys.credentialHash(coldVkey));
  }

  // ---- refusals ----------------------------------------------------------------------

  @Test
  void refusalsAreExit2() throws Exception {
    // lav without the network parameter seed.
    Result lav =
        run(
            "pq-keygen",
            "--alg",
            "lav",
            "--seed-hex",
            HEX.formatHex(pattern(32)),
            "--skey-out",
            dir.resolve("x.skey").toString(),
            "--vkey-out",
            dir.resolve("x.vkey").toString());
    assertEquals(2, lav.status(), lav.out());

    // Wrong seed length for the scheme.
    Result shortSeed = keygen("ml-dsa-44", "payment", pattern(31), "short");
    assertEquals(2, shortSeed.status());

    // Vote kind is fn-dsa-512 only.
    Result vote =
        run(
            "pq-keygen",
            "--alg",
            "ml-dsa-44",
            "--kind",
            "vote",
            "--seed-hex",
            HEX.formatHex(pattern(32)),
            "--skey-out",
            dir.resolve("vote.skey").toString(),
            "--vkey-out",
            dir.resolve("vote.vkey").toString());
    assertEquals(2, vote.status());

    // Vote keygen with the right algorithm succeeds.
    assertEquals(0, keygen("fn-dsa-512", "vote", pattern(32), "voteok").status());
    assertEquals(
        "LeiosVoteSigningKeyPQ_fndsa512_EXPERIMENTAL",
        PqWalletKeys.readEnvelope(dir.resolve("voteok.skey")).type());

    // A LaV signing key cannot sign transactions.
    Result lavKeygen =
        run(
            "pq-keygen",
            "--alg",
            "lav",
            "--seed-hex",
            HEX.formatHex(pattern(32)),
            "--vrf-seed-hex",
            HEX.formatHex(new byte[32]),
            "--skey-out",
            dir.resolve("vrf2.skey").toString(),
            "--vkey-out",
            dir.resolve("vrf2.vkey").toString());
    assertEquals(0, lavKeygen.status(), lavKeygen.err());
    Result sign =
        run(
            "pq-sign",
            "--tx-hash",
            HEX.formatHex(pattern(32)),
            "--skey",
            dir.resolve("vrf2.skey").toString(),
            "--out-file",
            dir.resolve("w.hex").toString());
    assertEquals(2, sign.status());

    // Keygen refuses to replace an existing key file.
    assertEquals(0, keygen("ml-dsa-44", "payment", pattern(32), "dup").status());
    assertEquals(2, keygen("ml-dsa-44", "payment", pattern(32), "dup").status());

    // Unknown subcommand remains a usage error.
    assertEquals(2, run("bogus-subcommand").status());
  }
}
