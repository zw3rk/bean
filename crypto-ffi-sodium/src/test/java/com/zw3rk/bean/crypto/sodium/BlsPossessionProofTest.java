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
package com.zw3rk.bean.crypto.sodium;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import java.math.BigInteger;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Tests for the <b>registered-key</b> proof of possession — cardano-base's {@code
 * createPossessionProofDSIGN} / {@code verifyPossessionProofDSIGN} under {@code minSigPoPDST}, the
 * form that travels on-chain in {@code pool_params.leios_key.leios_possessionproof} and that {@code
 * mkLeiosCommittee} checks before it will key a committee seat.
 *
 * <p>Pinned to cardano-base {@code 9c6078d9c39c542abcb5912d0d7c222b7ba8a03d} (the pin named by
 * {@code ouroboros-consensus@6dc84b8fe}'s {@code cabal.project}), {@code
 * cardano-crypto-class/src/Cardano/Crypto/DSIGN/BLS12381/Internal.hs:541-552}:
 *
 * <pre>{@code
 * createPossessionProofDSIGN ctx sk =
 *   let vk = deriveVerKeyDSIGN sk
 *       SigBLS12381 sig = signDSIGN ctx (rawEncodeFixedSized vk) sk
 *    in PossessionProofBLS12381 sig
 *
 * verifyPossessionProofDSIGN ctx vk (PossessionProofBLS12381 mu1Psb) =
 *   verifyDSIGN ctx vk (rawEncodeFixedSized vk) (SigBLS12381 mu1Psb)
 * }</pre>
 *
 * <p>cardano-base has no fixed PoP byte vectors — its whole Leios suite is QuickCheck-generated
 * ({@code cardano-crypto-leios/testlib/Test/Cardano/Crypto/Leios/Gen.hs}) — so there are no
 * upstream bytes to pin a PoP against. What <em>is</em> pinned here instead is the formula,
 * decomposed into bean primitives that are themselves already verified against the live wire, plus
 * one real upstream G1 signature (see {@link #beanAcceptsARealUpstreamG1Signature}).
 */
final class BlsPossessionProofTest {

  private static BigInteger sk(int seed) {
    byte[] ikm = new byte[32];
    ikm[31] = (byte) seed;
    ikm[0] = (byte) (seed * 7 + 1);
    return BlsVote.secretKeyFromIetfKeygen(ikm);
  }

  /** (+) A key's own proof of possession verifies under its own verification key. */
  @Test
  void ownProofVerifies() {
    BigInteger secret = sk(1);
    byte[] vkey = BlsVote.publicKey(secret);
    byte[] pop = BlsVote.possessionProof(secret, BlsVote.PopDst.SIGNING_SUITE);
    assertEquals(BlsVote.POSSESSION_PROOF_SIZE, pop.length, "PoP is one compressed G1 point");
    assertEquals(48, pop.length, "cardano-base PossessionProofSizeDSIGN = CompressedPointSize G1");
    assertTrue(BlsVote.verifyPossessionProof(vkey, pop, BlsVote.PopDst.SIGNING_SUITE));
  }

  /**
   * (+) The proof is exactly {@code signDSIGN minSigPoPDST (rawEncodeFixedSized vk) sk} — a
   * signature over the key's own <b>96-byte compressed</b> encoding, under the POP DST, with no
   * augmentation. This is the whole upstream definition, so it is asserted structurally rather than
   * only via the verifier (which would pass for any self-consistent scheme bean invented).
   */
  @Test
  void proofIsASignatureOverTheKeysOwnCompressedBytes() {
    BigInteger secret = sk(2);
    byte[] vkey = BlsVote.publicKey(secret);
    assertEquals(96, vkey.length, "rawEncodeFixedSized vk is the compressed G2 point");
    assertArrayEquals(
        BlsVote.signDemoVote(secret, vkey),
        BlsVote.possessionProof(secret, BlsVote.PopDst.SIGNING_SUITE),
        "PoP must be signDSIGN minSigPoPDST over the key's own 96 compressed bytes");
  }

  /**
   * (+) A real 48-byte compressed G1 signature produced by upstream is accepted by bean's G1
   * decoder/subgroup check. Bytes are the signature field of {@code
   * ouroboros-consensus@6dc84b8fe:ouroboros-consensus-cardano/golden/cardano/leios/LeiosVote}, i.e.
   * genuine {@code blsCompress}ed output — the only real upstream BLS bytes available at this pin,
   * and the same wire form a PoP takes.
   */
  @Test
  void beanAcceptsARealUpstreamG1Signature() {
    byte[] upstreamSig =
        HexFormat.of()
            .parseHex(
                "88a1b508a4e8e7d96c912bf4a46b3fadf85dba52f12225826d4d9fe028e407f9"
                    + "1cc95f1eb37efe88de383211b4fc7581");
    assertEquals(48, upstreamSig.length);
    // A well-formed-but-wrong signature must verify FALSE, not throw: reaching a clean `false`
    // proves the point decompressed and passed the subgroup check.
    assertFalse(
        BlsVote.verifyPossessionProof(BlsVote.publicKey(sk(3)), upstreamSig, BlsVote.PopDst.SIGNING_SUITE),
        "an unrelated real G1 signature must cleanly fail, not error");
  }

  /** (-) One key's proof must not verify under another key. */
  @Test
  void anotherKeysProofDoesNotVerify() {
    byte[] vkey = BlsVote.publicKey(sk(4));
    byte[] foreignPop = BlsVote.possessionProof(sk(5), BlsVote.PopDst.SIGNING_SUITE);
    assertFalse(BlsVote.verifyPossessionProof(vkey, foreignPop, BlsVote.PopDst.SIGNING_SUITE));
  }

  /**
   * (-) The CIP-0164 {@code make_pop} form ({@code mu1 ‖ mu2}, 96 bytes, "Leios" DST, {@code "PoP"}
   * augmentation) must NOT verify as a registered-key proof. bean carries both schemes; conflating
   * them would register a key whose seat the network drops to keyless — bean would look seated and
   * never have a verifiable vote. This is the trap that test exists to keep shut.
   */
  @Test
  void theCip0164NinetySixByteProofIsNotARegisteredKeyProof() {
    BigInteger secret = sk(6);
    byte[] vkey = BlsVote.publicKey(secret);
    byte[] cipPop = BlsVote.makeLeiosPop(secret, vkey);
    assertEquals(96, cipPop.length, "the CIP form is mu1 ‖ mu2");
    assertTrue(BlsVote.verifyLeiosPop(vkey, cipPop), "it is a valid PoP in its own scheme");
    assertFalse(
        BlsVote.verifyPossessionProof(vkey, cipPop, BlsVote.PopDst.SIGNING_SUITE),
        "but must not be accepted as a cardano-base registered-key PoP");
    // Nor is its leading 48 bytes (mu1) the registered-key proof: mu1 signs the 192-byte
    // UNCOMPRESSED key under the "Leios" DST with a "PoP" augmentation.
    byte[] mu1 = java.util.Arrays.copyOfRange(cipPop, 0, 48);
    assertFalse(BlsVote.verifyPossessionProof(vkey, mu1, BlsVote.PopDst.SIGNING_SUITE), "mu1 alone is a different signature");
  }

  /** (-) Malformed input is rejected as {@code false}, never by throwing. */
  @Test
  void malformedInputIsRejectedWithoutThrowing() {
    BigInteger secret = sk(7);
    byte[] vkey = BlsVote.publicKey(secret);
    byte[] pop = BlsVote.possessionProof(secret, BlsVote.PopDst.SIGNING_SUITE);
    assertFalse(BlsVote.verifyPossessionProof(null, pop, BlsVote.PopDst.SIGNING_SUITE), "null key");
    assertFalse(BlsVote.verifyPossessionProof(vkey, null, BlsVote.PopDst.SIGNING_SUITE), "null proof");
    assertFalse(BlsVote.verifyPossessionProof(vkey, new byte[47], BlsVote.PopDst.SIGNING_SUITE), "short proof");
    assertFalse(BlsVote.verifyPossessionProof(vkey, new byte[49], BlsVote.PopDst.SIGNING_SUITE), "long proof");
    assertFalse(BlsVote.verifyPossessionProof(new byte[95], pop, BlsVote.PopDst.SIGNING_SUITE), "short key");
    assertFalse(BlsVote.verifyPossessionProof(new byte[96], pop, BlsVote.PopDst.SIGNING_SUITE), "all-zero key is not on G2");
    byte[] tampered = pop.clone();
    tampered[47] ^= 0x01;
    assertFalse(BlsVote.verifyPossessionProof(vkey, tampered, BlsVote.PopDst.SIGNING_SUITE), "flipped proof bit");
  }
}
