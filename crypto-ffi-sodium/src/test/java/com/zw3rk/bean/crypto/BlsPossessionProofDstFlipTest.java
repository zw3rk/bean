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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote.PopDst;
import com.zw3rk.bean.crypto.sodium.Bls12381;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * The proof-of-possession domain-separation-tag flip of cardano-base <a
 * href="https://github.com/IntersectMBO/cardano-base/pull/695">#695</a>, both arms.
 *
 * <p>Pre-#695 cardano-base created and verified PoPs under the min-sig <em>signing</em> ciphersuite
 * DST ({@code minSigPoPDST = "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_"}); #695 moves them to
 * the dedicated PoP ciphersuite of draft-irtf-cfrg-bls-signature-06 §4.2.3, which for the min-sig
 * variant is {@code "BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_"} (head {@code de557081…}, {@code
 * cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs:255-259}).
 *
 * <p><b>#695 is still OPEN, so the flip must not happen by accident.</b> The tag is therefore a
 * flag whose default is today's behaviour, and both arms are pinned here: the default arm against
 * the bytes bean already puts on the live magic-164 chain, the new arm against the DST string and
 * the hash-to-curve formula computed independently from {@link Bls12381} primitives. When the
 * release is cut, flipping {@code -Dcardano.bean.leios.pop.dst=pop} is the whole change, and this
 * test is what says the other side of the flip already works.
 *
 * <p>cardano-base ships no fixed PoP byte vectors (its Leios suite is QuickCheck-generated), so
 * neither arm can be pinned against upstream bytes. What is pinned instead is the <em>formula</em>
 * — {@code sk · H_dst(pk96)} — recomputed here from the primitives rather than from {@code
 * BlsVote}'s own PoP code, so a change to that code cannot make this test agree with itself.
 */
final class BlsPossessionProofDstFlipTest {

  private static BigInteger sk(int seed) {
    byte[] ikm = new byte[32];
    ikm[31] = (byte) seed;
    ikm[0] = (byte) (seed * 7 + 1);
    return BlsVote.secretKeyFromIetfKeygen(ikm);
  }

  /**
   * (+) The default is <b>today's</b> behaviour. This is the safety property the whole flag exists
   * for: bean must keep emitting and accepting the proofs the current network uses until the
   * release is cut, so an unconfigured JVM is bit-for-bit the pre-#695 scheme.
   */
  @Test
  void theDefaultTagIsThePreFixSigningSuite() {
    assertSame(PopDst.SIGNING_SUITE, BlsVote.activePopDst(), "default must not flip on its own");
    BigInteger secret = sk(11);
    assertArrayEquals(
        BlsVote.possessionProof(secret, PopDst.SIGNING_SUITE),
        BlsVote.possessionProof(secret),
        "the no-argument proof is the pre-#695 one");
    assertArrayEquals(
        BlsVote.signDemoVote(secret, BlsVote.publicKey(secret)),
        BlsVote.possessionProof(secret),
        "and it is still literally signDSIGN minSigPoPDST over the key's own 96 bytes");
  }

  /** (+) The two tag strings are exactly the pre- and post-#695 ciphersuite identifiers. */
  @Test
  void theTagStringsAreTheUpstreamCiphersuiteIdentifiers() {
    assertArrayEquals(
        "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_".getBytes(StandardCharsets.US_ASCII),
        PopDst.SIGNING_SUITE.tag(),
        "pre-#695 minSigPoPDST");
    assertArrayEquals(
        "BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_".getBytes(StandardCharsets.US_ASCII),
        PopDst.POP_SUITE.tag(),
        "post-#695 popDST for the min-sig (Curve2 ⇒ G1 signature) variant");
  }

  /**
   * (+/-) The heart of the flip: one secret key, two tags, two <em>different</em> 48-byte proofs,
   * and each verifies under its own tag and only its own. A PoP made before the network flips is
   * dead after it, and vice versa — there is no overlap window, which is why the flip has to be
   * exact and simultaneous.
   */
  @Test
  void eachTagProducesADistinctProofThatVerifiesOnlyUnderItsOwnTag() {
    BigInteger secret = sk(12);
    byte[] vkey = BlsVote.publicKey(secret);

    byte[] oldProof = BlsVote.possessionProof(secret, PopDst.SIGNING_SUITE);
    byte[] newProof = BlsVote.possessionProof(secret, PopDst.POP_SUITE);

    assertEquals(48, oldProof.length);
    assertEquals(48, newProof.length);
    assertNotEquals(
        java.util.HexFormat.of().formatHex(oldProof),
        java.util.HexFormat.of().formatHex(newProof),
        "a different domain-separation tag must give a different proof");

    assertTrue(BlsVote.verifyPossessionProof(vkey, oldProof, PopDst.SIGNING_SUITE));
    assertTrue(BlsVote.verifyPossessionProof(vkey, newProof, PopDst.POP_SUITE));
    assertFalse(
        BlsVote.verifyPossessionProof(vkey, oldProof, PopDst.POP_SUITE),
        "a pre-#695 proof must NOT verify post-#695 — this is the registration that gets rejected");
    assertFalse(
        BlsVote.verifyPossessionProof(vkey, newProof, PopDst.SIGNING_SUITE),
        "and a post-#695 proof must NOT verify pre-#695 — this is the seat that goes keyless");
  }

  /**
   * (+) Each arm is the upstream formula {@code createPossessionProofDSIGN ctx sk = signDSIGN ctx
   * (rawEncodeFixedSized vk) sk}, recomputed here straight from the hash-to-curve and scalar-mul
   * primitives with the tag substituted. Asserting through the verifier alone would pass for any
   * self-consistent scheme; this pins the actual curve operation on both sides of the flip.
   */
  @Test
  void bothArmsAreScalarMulOfTheHashOfTheKeysOwnCompressedBytes() {
    BigInteger secret = sk(13);
    byte[] vkey = BlsVote.publicKey(secret);
    assertEquals(96, vkey.length, "rawEncodeFixedSized vk is the compressed G2 point");

    for (PopDst dst : PopDst.values()) {
      byte[] expected = Bls12381.g1ScalarMul(Bls12381.g1HashToGroup(vkey, dst.tag()), secret);
      assertArrayEquals(
          expected, BlsVote.possessionProof(secret, dst), "sk · H_" + dst + "(pk96) for " + dst);
    }
  }

  /** (-) A foreign key's proof fails under either tag — the flip does not weaken the binding. */
  @Test
  void aForeignProofFailsUnderEitherTag() {
    byte[] vkey = BlsVote.publicKey(sk(14));
    for (PopDst dst : PopDst.values()) {
      assertFalse(
          BlsVote.verifyPossessionProof(vkey, BlsVote.possessionProof(sk(15), dst), dst),
          "another key's proof under " + dst);
    }
  }

  /** (-) Malformed input is still {@code false}, never a throw, on the new arm too. */
  @Test
  void malformedInputIsRejectedWithoutThrowingOnTheNewArm() {
    BigInteger secret = sk(16);
    byte[] vkey = BlsVote.publicKey(secret);
    byte[] pop = BlsVote.possessionProof(secret, PopDst.POP_SUITE);
    assertFalse(BlsVote.verifyPossessionProof(null, pop, PopDst.POP_SUITE), "null key");
    assertFalse(BlsVote.verifyPossessionProof(vkey, null, PopDst.POP_SUITE), "null proof");
    assertFalse(BlsVote.verifyPossessionProof(vkey, new byte[47], PopDst.POP_SUITE), "short proof");
    assertFalse(BlsVote.verifyPossessionProof(new byte[96], pop, PopDst.POP_SUITE), "zero key");
  }

  /**
   * (+/-) The property that selects the tag. {@code sig} (and absence) is the default; {@code pop}
   * is the post-#695 arm; anything else is a hard error rather than a silent fall back to the
   * default — a typo in the respin-day flip would otherwise be invisible until our registration
   * transactions were already rejected on chain.
   */
  @Test
  void thePropertyParsesTheTwoArmsAndRefusesAnythingElse() {
    assertSame(PopDst.SIGNING_SUITE, BlsVote.resolvePopDst(null));
    assertSame(PopDst.SIGNING_SUITE, BlsVote.resolvePopDst(""));
    assertSame(PopDst.SIGNING_SUITE, BlsVote.resolvePopDst("  "));
    assertSame(PopDst.SIGNING_SUITE, BlsVote.resolvePopDst("sig"));
    assertSame(PopDst.SIGNING_SUITE, BlsVote.resolvePopDst(" SIG "));
    assertSame(PopDst.POP_SUITE, BlsVote.resolvePopDst("pop"));
    assertSame(PopDst.POP_SUITE, BlsVote.resolvePopDst("POP"));
    IllegalArgumentException e =
        assertThrows(IllegalArgumentException.class, () -> BlsVote.resolvePopDst("bls_sig_pop"));
    assertTrue(e.getMessage().contains("cardano.bean.leios.pop.dst"), e.getMessage());
  }
}
