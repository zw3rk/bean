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
package com.zw3rk.bean.crypto;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.sodium.Bls12381;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * The two net-new BLS12-381 native ops for the bean-native Mithril signer (S1): {@link
 * Bls12381#blstKeygen} (min_sig key generation) and {@link Bls12381#g1Generator} (the G1 base point
 * for the proof-of-possession {@code k2 = g1·sk}).
 *
 * <p><b>Known-answer test.</b> {@code blstKeygen} is pinned to a real mithril-stm golden: mithril's
 * {@code BlsSigningKey::generate} test seeds {@code ChaCha20Rng::from_seed([0u8;32])}, draws 32
 * IKM bytes, and calls blst {@code key_gen(ikm, &[])}; its {@code GOLDEN_JSON} records the resulting
 * 32-byte {@code sk.to_bytes()}. The ChaCha20 keystream for the all-zero seed is the RFC-8439
 * vector, so the IKM is fixed and reproducible; feeding it to {@link Bls12381#blstKeygen} must yield
 * that exact golden secret key — a byte-for-byte cross-check against the deployed signer.
 * (mithril-stm {@code signature_scheme/bls_multi_signature/signing_key.rs}.)
 */
final class Bls12381KeygenTest {

  private static final HexFormat HEX = HexFormat.of();

  /** BLS12-381 scalar-field / subgroup order r. */
  private static final BigInteger R =
      new BigInteger("73eda753299d7d483339d80809a1d80553bda402fffe5bfeffffffff00000001", 16);

  /**
   * The first 32 bytes of the ChaCha20 keystream for key = nonce = counter = 0 (RFC 8439 §2.3.2),
   * which is what {@code ChaCha20Rng::from_seed([0u8;32]).fill_bytes(&mut [0u8;32])} produces — the
   * IKM in mithril-stm's {@code BlsSigningKey::generate} golden test.
   */
  private static final byte[] IKM_CHACHA_ZERO_SEED =
      HEX.parseHex("76b8e0ada0f13d90405d6ae55386bd28bdd219b8a08ded1aa836efcc8b770dc7");

  /**
   * mithril-stm {@code signing_key.rs} {@code GOLDEN_JSON}: {@code
   * BlsSigningKey::generate(ChaCha20Rng::from_seed([0;32])).to_bytes()} — the 32-byte big-endian
   * secret key. Transcribed verbatim from the golden byte array.
   */
  private static final byte[] SK_GOLDEN =
      unsigned(
          64, 129, 87, 121, 27, 239, 221, 215, 2, 103, 45, 207, 207, 201, 157, 163, 81, 47, 156, 14,
          168, 24, 137, 15, 203, 106, 183, 73, 88, 14, 242, 207);

  /**
   * The canonical BLS12-381 G1 generator in 48-byte ZCash-compressed form (the fixed base point from
   * the curve spec / zkcrypto & IETF). An independent constant, not derived from bean's own code.
   */
  private static final byte[] G1_GENERATOR_COMPRESSED =
      HEX.parseHex(
          "97f1d3a73197d7942695638c4fa9ac0fc3688c4f9774b905a14e3a3f171bac586c55e83ff97a1aeffb3af00adb22c6bb");

  // ---- keygen ---------------------------------------------------------------

  @Test
  void keygenMatchesMithrilGolden() {
    byte[] sk = Bls12381.blstKeygen(IKM_CHACHA_ZERO_SEED);
    assertEquals(32, sk.length, "sk.to_bytes() is 32 bytes");
    assertArrayEquals(
        SK_GOLDEN, sk, "blst_keygen(IKM) must equal mithril-stm's BlsSigningKey golden secret key");
  }

  @Test
  void keygenIsDeterministic() {
    byte[] ikm = HEX.parseHex("00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff");
    assertArrayEquals(
        Bls12381.blstKeygen(ikm), Bls12381.blstKeygen(ikm), "keygen is a pure function of the IKM");
  }

  @Test
  void distinctIkmYieldsDistinctKey() {
    byte[] a = HEX.parseHex("0000000000000000000000000000000000000000000000000000000000000001");
    byte[] b = HEX.parseHex("0000000000000000000000000000000000000000000000000000000000000002");
    assertFalse(
        Arrays.equals(Bls12381.blstKeygen(a), Bls12381.blstKeygen(b)),
        "different IKM must derive a different key");
  }

  @Test
  void generatedKeyIsAValidScalarInRange() {
    // blst reduces mod r during keygen, so the key is always a valid scalar in [0, r).
    BigInteger sk = new BigInteger(1, Bls12381.blstKeygen(IKM_CHACHA_ZERO_SEED));
    assertTrue(sk.signum() > 0, "sk is non-zero");
    assertTrue(sk.compareTo(R) < 0, "sk < group order r");
  }

  @Test
  void generatedKeyDerivesInSubgroupPoints() {
    // vk = sk·g2_gen and k2 = sk·g1_gen must both be valid prime-order-subgroup points; the
    // *Uncompress subgroup check throws otherwise. Proves the keygen output is usable end-to-end.
    byte[] sk = Bls12381.blstKeygen(IKM_CHACHA_ZERO_SEED);
    BigInteger s = new BigInteger(1, sk);
    byte[] vk = Bls12381.g2ScalarMul(Bls12381.g2Generator(), s);
    byte[] k2 = Bls12381.g1ScalarMul(Bls12381.g1Generator(), s);
    Bls12381.g2Uncompress(vk); // subgroup-checks, throws if off-subgroup
    Bls12381.g1Uncompress(k2);
  }

  @Test
  void keygenRejectsShortIkm() {
    assertThrows(IllegalArgumentException.class, () -> Bls12381.blstKeygen(new byte[31]));
    assertThrows(IllegalArgumentException.class, () -> Bls12381.blstKeygen(null));
  }

  @Test
  void zeroizingKeygenSecretBuffersLeavesResultsAndCallerInputUntouched() {
    // LOWLVL-10 characterization, matching SodiumVrfTest's: blstKeygen now wipes the native IKM
    // copy, blst's internal scalar and the serialised secret key before the confined arena frees
    // them. Two things must hold, and the second is the one that can actually go red: the derived
    // key stays byte-identical across repeated calls, and the CALLER's IKM array — a heap array the
    // wipe must never touch, because callers reuse it — comes back unchanged.
    byte[] ikm = HEX.parseHex("00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff");
    byte[] ikmBefore = ikm.clone();
    byte[] first = Bls12381.blstKeygen(ikm);
    for (int i = 0; i < 64; i++) {
      assertArrayEquals(first, Bls12381.blstKeygen(ikm), "keygen deterministic at " + i);
      assertArrayEquals(ikmBefore, ikm, "caller IKM must not be wiped, iteration " + i);
    }
    assertFalse(Arrays.equals(new byte[32], first), "the derived key must not come back zeroed");
  }

  // ---- G1 generator ---------------------------------------------------------

  @Test
  void g1GeneratorIsTheCanonicalBasePoint() {
    byte[] g = Bls12381.g1Generator();
    assertEquals(48, g.length, "G1 generator is 48-byte compressed");
    assertArrayEquals(
        G1_GENERATOR_COMPRESSED, g, "must be the spec BLS12-381 G1 generator (ZCash-compressed)");
  }

  @Test
  void g1GeneratorIsInSubgroup() {
    Bls12381.g1Uncompress(Bls12381.g1Generator()); // subgroup check, throws if invalid
  }

  private static byte[] unsigned(int... bytes) {
    byte[] out = new byte[bytes.length];
    for (int i = 0; i < bytes.length; i++) {
      out[i] = (byte) bytes[i];
    }
    return out;
  }
}
