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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.sodium.Bls12381;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * The Mithril <b>signer</b> (produce) side of {@link MithrilBls}, proven by the closed loop against
 * bean's OWN already-shipped verify math: {@code keygen → sign → verify accepts}. Because sign
 * reuses the same min_sig group + empty DST as {@link MithrilBls#verify}, the round-trip is exact
 * by construction — no aggregator and no external oracle needed to retire the S1 crypto risk.
 *
 * <p>Two operations are additionally pinned to <b>real mithril-stm golden vectors</b> (extracted
 * from the pinned mithril source, commit {@code e5f3c86b}): the secret key and the 96-byte proof of
 * possession derived from {@code ChaCha20Rng::from_seed([0;32])}. Passing those proves the
 * bean-native sign path is byte-identical to the deployed signer, and confirms the {@code b"PoP"}
 * domain tag.
 */
final class MithrilSignerTest {

  private static final HexFormat HEX = HexFormat.of();

  /** ChaCha20 zero-seed first-32 keystream (RFC 8439) = mithril's golden-test IKM. */
  private static final byte[] IKM_GOLDEN =
      HEX.parseHex("76b8e0ada0f13d90405d6ae55386bd28bdd219b8a08ded1aa836efcc8b770dc7");

  /** mithril-stm {@code signing_key.rs} golden {@code sk.to_bytes()} (32 bytes, big-endian). */
  private static final byte[] SK_GOLDEN =
      bytes(
          64, 129, 87, 121, 27, 239, 221, 215, 2, 103, 45, 207, 207, 201, 157, 163, 81, 47, 156, 14,
          168, 24, 137, 15, 203, 106, 183, 73, 88, 14, 242, 207);

  /**
   * mithril-stm {@code proof_of_possession.rs} golden {@code BlsProofOfPossession::to_bytes()} (96
   * bytes = k1(48) ‖ k2(48)) for the same {@code ChaCha20Rng::from_seed([0;32])} secret key.
   */
  private static final byte[] POP_GOLDEN =
      bytes(
          168, 50, 233, 193, 15, 136, 65, 72, 123, 148, 129, 176, 38, 198, 209, 47, 28, 204, 176,
          144, 57, 251, 42, 28, 66, 76, 89, 97, 158, 63, 54, 198, 194, 176, 135, 221, 14, 185, 197,
          225, 202, 98, 243, 74, 233, 225, 143, 151, 147, 177, 170, 117, 66, 165, 66, 62, 33, 216,
          232, 75, 68, 114, 195, 22, 100, 65, 44, 198, 4, 166, 102, 233, 253, 240, 59, 175, 60, 117,
          142, 114, 140, 122, 17, 87, 110, 187, 1, 17, 10, 195, 154, 13, 249, 86, 54, 226);

  private static byte[] sk(long seed) {
    // Derive a fresh 32-byte IKM deterministically from a long seed, then run the real keygen.
    byte[] ikm = new byte[32];
    new Random(seed).nextBytes(ikm);
    return Bls12381.blstKeygen(ikm);
  }

  // ---- keygen → sign → verify (the closed loop) -----------------------------

  @Test
  void keygenSignVerifyRoundTrip() {
    byte[] sk = sk(1);
    byte[] vk = MithrilBls.verificationKey(sk);
    byte[] msg = "mithril produce-side round trip".getBytes(StandardCharsets.UTF_8);
    byte[] sig = MithrilBls.sign(sk, msg);
    assertEquals(48, sig.length, "min_sig signature is 48-byte compressed G1");
    assertEquals(96, vk.length, "min_sig verification key is 96-byte compressed G2");
    assertTrue(MithrilBls.verify(sig, vk, msg), "bean's own verify must accept the produced sig");
  }

  @Test
  void manyRandomRoundTripsVerify() {
    for (int i = 0; i < 32; i++) {
      byte[] sk = sk(1000 + i);
      byte[] vk = MithrilBls.verificationKey(sk);
      byte[] msg = ("round-trip-" + i).getBytes(StandardCharsets.UTF_8);
      assertTrue(
          MithrilBls.verify(MithrilBls.sign(sk, msg), vk, msg),
          "every keygen→sign→verify round-trip must hold");
    }
  }

  @Test
  void signIsDeterministic() {
    byte[] sk = sk(7);
    byte[] msg = "deterministic".getBytes(StandardCharsets.UTF_8);
    assertArrayEquals(MithrilBls.sign(sk, msg), MithrilBls.sign(sk, msg), "BLS sign is a function");
  }

  // ---- negatives ------------------------------------------------------------

  @Test
  void tamperedMessageRejected() {
    byte[] sk = sk(2);
    byte[] vk = MithrilBls.verificationKey(sk);
    byte[] sig = MithrilBls.sign(sk, "message A".getBytes(StandardCharsets.UTF_8));
    assertFalse(MithrilBls.verify(sig, vk, "message B".getBytes(StandardCharsets.UTF_8)));
  }

  @Test
  void wrongKeyRejected() {
    byte[] msg = "shared".getBytes(StandardCharsets.UTF_8);
    byte[] sig = MithrilBls.sign(sk(3), msg);
    assertFalse(MithrilBls.verify(sig, MithrilBls.verificationKey(sk(4)), msg));
  }

  @Test
  void tamperedSignatureRejected() {
    byte[] sk = sk(5);
    byte[] vk = MithrilBls.verificationKey(sk);
    byte[] msg = "tamper".getBytes(StandardCharsets.UTF_8);
    byte[] sig = MithrilBls.sign(sk, msg);
    sig[20] ^= 0x01;
    assertFalse(MithrilBls.verify(sig, vk, msg));
  }

  // ---- multi-party aggregate (exercises verifyAggregate too) ----------------

  @Test
  void aggregateOfProducedSignaturesVerifies() {
    byte[] msg = "aggregate over produced sigs".getBytes(StandardCharsets.UTF_8);
    List<byte[]> vks = new ArrayList<>();
    List<byte[]> sigs = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      byte[] sk = sk(5000 + i);
      vks.add(MithrilBls.verificationKey(sk));
      sigs.add(MithrilBls.sign(sk, msg));
    }
    assertTrue(MithrilBls.verifyAggregate(msg, vks, sigs), "aggregate of genuine produced sigs");
  }

  // ---- golden KATs vs the mithril source ------------------------------------

  @Test
  void secretKeyMatchesMithrilGolden() {
    assertArrayEquals(SK_GOLDEN, Bls12381.blstKeygen(IKM_GOLDEN), "keygen golden");
  }

  @Test
  void proofOfPossessionMatchesMithrilGolden() {
    // Independent of the IKM assumption: seed the PoP directly from the golden secret key.
    assertArrayEquals(
        POP_GOLDEN,
        MithrilBls.proofOfPossession(SK_GOLDEN),
        "proofOfPossession(sk) must equal mithril-stm's 96-byte golden PoP (k1 ‖ k2)");
  }

  @Test
  void keygenThenPoPMatchesGoldenEndToEnd() {
    // Ties keygen and PoP together: IKM → keygen → PoP == golden.
    byte[] sk = Bls12381.blstKeygen(IKM_GOLDEN);
    assertArrayEquals(SK_GOLDEN, sk);
    assertArrayEquals(POP_GOLDEN, MithrilBls.proofOfPossession(sk));
  }

  @Test
  void popK1HalfIsAValidSignatureOfThePopTag() {
    // The first 48 bytes of the PoP are a min_sig signature of b"PoP" — verifiable with bean's own
    // verify under vk = sk·g2_gen. Closes the loop on the PoP's k1 component + the POP constant.
    byte[] vk = MithrilBls.verificationKey(SK_GOLDEN);
    byte[] k1 = new byte[48];
    System.arraycopy(POP_GOLDEN, 0, k1, 0, 48);
    assertTrue(
        MithrilBls.verify(k1, vk, "PoP".getBytes(StandardCharsets.US_ASCII)),
        "PoP k1 = sk·H_G1(\"PoP\") must verify as a signature of \"PoP\"");
  }

  // ---- STM single-signature builder (sign over msg ‖ avk_root) --------------

  @Test
  void singleSignatureOverCommitmentVerifiesAtTheSamePreimageTheVerifierUses() {
    byte[] sk = sk(9);
    byte[] vk = MithrilBls.verificationKey(sk);
    byte[] msg = "protocol message hash".getBytes(StandardCharsets.US_ASCII);
    byte[] avkRoot = HEX.parseHex("1c06470dcafe1234deadbeef00112233445566778899aabbccddeeff00112233");

    // m large + stake == totalStake + phi_f high ⇒ the lottery is (almost surely) won.
    Optional<MithrilBls.SingleSignature> maybe =
        MithrilBls.createSingleSignature(sk, msg, avkRoot, 256, 0.8, 100, 100);
    assertTrue(maybe.isPresent(), "with full stake and phi_f=0.8 over m=256 the lottery is won");
    MithrilBls.SingleSignature ss = maybe.get();

    // The sigma verifies at the verifier's exact msgp = msg ‖ avk_root preimage.
    byte[] msgp = concat(msg, avkRoot);
    assertTrue(MithrilBls.verify(ss.sigma(), vk, msgp), "sigma verifies over msg ‖ avk_root");

    // Every returned winning index passes the verifier's own lottery gate over that sigma.
    for (long i : ss.wonIndexes()) {
      assertTrue(i >= 0 && i < 256, "index within [0, m)");
      assertTrue(
          Lottery.isWon(0.8, MithrilBls.evaluateDenseMapping(ss.sigma(), msgp, i), 100, 100),
          "the verifier's lottery must accept each produced index");
    }
  }

  @Test
  void singleSignatureTamperedRootRejected() {
    byte[] sk = sk(11);
    byte[] vk = MithrilBls.verificationKey(sk);
    byte[] msg = "m".getBytes(StandardCharsets.US_ASCII);
    byte[] root = HEX.parseHex("aabbccddeeff00112233445566778899aabbccddeeff001122334455667788ff");
    Optional<MithrilBls.SingleSignature> ss =
        MithrilBls.createSingleSignature(sk, msg, root, 64, 0.9, 100, 100);
    assertTrue(ss.isPresent());
    byte[] wrongRoot = root.clone();
    wrongRoot[0] ^= 0x01;
    // Verifying the sigma against the WRONG root preimage must fail.
    assertFalse(MithrilBls.verify(ss.get().sigma(), vk, concat(msg, wrongRoot)));
  }

  @Test
  void singleSignatureLotteryLostYieldsEmpty() {
    // phi_f tiny + negligible stake share ⇒ no index wins ⇒ empty (mithril's LotteryLost).
    Optional<MithrilBls.SingleSignature> ss =
        MithrilBls.createSingleSignature(
            sk(13),
            "m".getBytes(StandardCharsets.US_ASCII),
            new byte[32],
            8,
            1e-9,
            1,
            1_000_000_000L);
    assertTrue(ss.isEmpty(), "an unwinnable lottery yields no single signature");
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = new byte[a.length + b.length];
    System.arraycopy(a, 0, out, 0, a.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  private static byte[] bytes(int... unsigned) {
    byte[] out = new byte[unsigned.length];
    for (int i = 0; i < unsigned.length; i++) {
      out[i] = (byte) unsigned[i];
    }
    return out;
  }
}
