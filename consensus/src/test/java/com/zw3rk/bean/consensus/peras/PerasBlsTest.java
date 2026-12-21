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
package com.zw3rk.bean.consensus.peras;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.crypto.sodium.Bls12381;
import com.zw3rk.bean.ledger.conway.Nonce;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link PerasBls}: exact upstream message preimages, vote/VRF/POP round-trips, cross-protocol
 * rejection against Leios (both directions), subgroup/infinity rejection before any pairing or
 * MSM, and linearized batch verification including the VRF/vote swap attack.
 */
final class PerasBlsTest {

  private static final PerasRoundNo ROUND = new PerasRoundNo(7);

  private static byte[] filled(int length, int value) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  @Test
  void prefixesAreTheExactUpstreamAsciiTags() {
    assertEquals("VOTE:PERAS/LEDGER:V0", new String(PerasBls.VOTE_PREFIX, StandardCharsets.US_ASCII));
    assertEquals("VRF:PERAS/LEDGER:V0", new String(PerasBls.VRF_PREFIX, StandardCharsets.US_ASCII));
    assertEquals("POP:PERAS/LEDGER:V0", new String(PerasBls.POP_PREFIX, StandardCharsets.US_ASCII));
    assertEquals("PERAS/LEDGER", PerasBls.KEY_SCOPE);
  }

  @Test
  void voteAndVrfHashesMatchUpstreamPreimages() {
    // Independent recomputation: Blake2b-256(roundBE || slotBE || hash32); Origin adds nothing.
    ByteBuffer preimage = ByteBuffer.allocate(8 + 8 + 32);
    preimage.putLong(7);
    preimage.putLong(100);
    preimage.put(filled(32, 0xBB));
    assertArrayEquals(
        Blake2b.hash256(preimage.array()),
        PerasBls.hashVoteSignature(ROUND, PerasP1TestSupport.boostedBlock()));
    ByteBuffer originPreimage = ByteBuffer.allocate(8);
    originPreimage.putLong(7);
    assertArrayEquals(
        Blake2b.hash256(originPreimage.array()),
        PerasBls.hashVoteSignature(ROUND, PerasBoostedBlock.origin()));

    Nonce nonce = PerasP1TestSupport.epochNonce();
    ByteBuffer vrfPreimage = ByteBuffer.allocate(8 + 32);
    vrfPreimage.putLong(7);
    vrfPreimage.put(nonce.value());
    assertArrayEquals(
        Blake2b.hash256(vrfPreimage.array()), PerasBls.hashVrfInput(ROUND, nonce));
    ByteBuffer neutralPreimage = ByteBuffer.allocate(8);
    neutralPreimage.putLong(7);
    assertArrayEquals(
        Blake2b.hash256(neutralPreimage.array()), PerasBls.hashVrfInput(ROUND, Nonce.NEUTRAL));
  }

  @Test
  void voteSignVerifyRoundTripAndBinding() {
    BigInteger sk = PerasP1TestSupport.secretKey(0);
    byte[] pk = PerasP1TestSupport.publicKey(0);
    byte[] otherPk = PerasP1TestSupport.publicKey(1);
    PerasBoostedBlock boosted = PerasP1TestSupport.boostedBlock();
    byte[] sig = PerasBls.signVote(sk, ROUND, boosted);
    assertEquals(48, sig.length);
    assertTrue(PerasBls.verifyVote(pk, ROUND, boosted, sig));
    assertFalse(PerasBls.verifyVote(pk, new PerasRoundNo(8), boosted, sig), "wrong round");
    assertFalse(
        PerasBls.verifyVote(pk, ROUND, PerasBoostedBlock.origin(), sig), "wrong boosted block");
    assertFalse(PerasBls.verifyVote(otherPk, ROUND, boosted, sig), "wrong key");
    assertTrue(PerasBls.verifyVote(pk, ROUND, PerasBoostedBlock.origin(),
        PerasBls.signVote(sk, ROUND, PerasBoostedBlock.origin())));
  }

  @Test
  void vrfIs48ByteMinSigBoundToRoundAndEpochNonce() {
    BigInteger sk = PerasP1TestSupport.secretKey(3);
    byte[] pk = PerasP1TestSupport.publicKey(3);
    Nonce nonce = PerasP1TestSupport.epochNonce();
    byte[] vrf = PerasBls.signVrf(sk, ROUND, nonce);
    assertEquals(48, vrf.length, "the Peras VRF is a BLS MinSig signature, not Ed25519-ECVRF");
    assertTrue(PerasBls.verifyVrf(pk, ROUND, nonce, vrf));
    assertFalse(PerasBls.verifyVrf(pk, new PerasRoundNo(8), nonce, vrf));
    assertFalse(PerasBls.verifyVrf(pk, ROUND, Nonce.NEUTRAL, vrf));
    BigInteger natural = PerasBls.signatureNatural(vrf);
    assertTrue(natural.signum() >= 0 && natural.compareTo(PerasBls.SIGNATURE_NATURAL_MAX) <= 0);
  }

  @Test
  void popBindsPoolIdAndKey() {
    BigInteger sk = PerasP1TestSupport.secretKey(0);
    byte[] pk = PerasP1TestSupport.publicKey(0);
    byte[] poolId = PerasP1TestSupport.poolId(0);
    byte[] proof = PerasBls.signPop(sk, poolId);
    assertTrue(PerasBls.verifyPop(pk, poolId, proof));
    assertFalse(PerasBls.verifyPop(pk, PerasP1TestSupport.poolId(1), proof), "wrong pool");
    assertFalse(
        PerasBls.verifyPop(PerasP1TestSupport.publicKey(1), poolId, proof), "wrong key");
    // The cardano-base registered-key PoP (same DST, signer over pk alone) is a different proof.
    byte[] leiosStylePop = BlsVote.possessionProof(sk, BlsVote.PopDst.SIGNING_SUITE);
    assertFalse(PerasBls.verifyPop(pk, poolId, leiosStylePop));
  }

  @Test
  void leiosSignaturesFailPerasAndPerasSignaturesFailLeios() {
    BigInteger sk = PerasP1TestSupport.secretKey(0);
    byte[] pk = PerasP1TestSupport.publicKey(0);
    PerasBoostedBlock boosted = PerasP1TestSupport.boostedBlock();
    byte[] eid = filled(32, 0x11);
    byte[] voteMessage = PerasBls.voteMessage(ROUND, boosted);

    // Leios CIP scheme: DST "Leios", aug = eid, over the very same message bytes.
    byte[] leiosSig = BlsVote.signLeios(sk, eid, voteMessage);
    assertFalse(PerasBls.verifyVote(pk, ROUND, boosted, leiosSig), "Leios vote must fail Peras");
    assertTrue(BlsVote.verifyLeios(pk, eid, voteMessage, leiosSig));

    // Demo-wire Leios scheme: POP DST but no Peras prefix.
    byte[] demoSig = BlsVote.signDemoVote(sk, PerasBls.hashVoteSignature(ROUND, boosted));
    assertFalse(PerasBls.verifyVote(pk, ROUND, boosted, demoSig), "unprefixed demo sig must fail");

    // And the Peras signature must fail Leios verification in both schemes.
    byte[] perasSig = PerasBls.signVote(sk, ROUND, boosted);
    assertFalse(BlsVote.verifyLeios(pk, eid, voteMessage, perasSig));
    assertFalse(BlsVote.verifyLeios(pk, new byte[0], voteMessage, perasSig));
    // The only pairing Peras shares with the demo scheme is the DST itself; separation is the
    // prefix (asserted in the demo direction above) — over the prefixed message the Peras
    // signature of course verifies with the demo pairing primitive.
    assertTrue(BlsVote.verifyDemoVote(pk, voteMessage, perasSig));
    byte[] vrfSig = PerasBls.signVrf(sk, ROUND, PerasP1TestSupport.epochNonce());
    assertFalse(BlsVote.verifyLeios(pk, eid, PerasBls.vrfMessage(ROUND, PerasP1TestSupport.epochNonce()), vrfSig));
  }

  @Test
  void nonSubgroupAndInfinityPointsAreRejectedBeforePairing() {
    byte[] pk = PerasP1TestSupport.publicKey(0);
    byte[] sig = PerasBls.signVote(PerasP1TestSupport.secretKey(0), ROUND, PerasBoostedBlock.origin());

    // Canonical ZCash compressed infinity: 0xC0 00... (compression flag 0x80 | infinity 0x40).
    byte[] g1Infinity = new byte[48];
    g1Infinity[0] = (byte) 0xC0;
    byte[] g2Infinity = new byte[96];
    g2Infinity[0] = (byte) 0xC0;
    assertTrue(PerasBls.isG1Infinity(g1Infinity));
    assertTrue(PerasBls.isG2Infinity(g2Infinity));
    // The raw subgroup predicates ACCEPT the identity (it is in the prime-order subgroup);
    // PerasBls must still refuse it as a signature/key (M-2).
    assertTrue(Bls12381.g1IsSubgroupPoint(g1Infinity), "identity is in-subgroup G1");
    assertTrue(Bls12381.g2IsSubgroupPoint(g2Infinity), "identity is in-subgroup G2");
    assertFalse(PerasBls.isValidSignaturePoint(g1Infinity));
    assertFalse(PerasBls.isValidPublicKey(g2Infinity));
    assertFalse(PerasBls.verifyVote(pk, ROUND, PerasBoostedBlock.origin(), g1Infinity));
    assertFalse(PerasBls.verifyVote(g2Infinity, ROUND, PerasBoostedBlock.origin(), sig));

    byte[] garbageG1 = filled(48, 0xFF);
    byte[] garbageG2 = filled(96, 0xFF);
    assertFalse(PerasBls.isValidSignaturePoint(garbageG1));
    assertFalse(PerasBls.isValidPublicKey(garbageG2));
    assertFalse(PerasBls.verifyVote(pk, ROUND, PerasBoostedBlock.origin(), garbageG1));
    assertFalse(PerasBls.verifyVrf(pk, ROUND, Nonce.NEUTRAL, garbageG1));

    // The raw subgroup predicates agree (identity is in-subgroup there; Peras refuses it above).
    assertTrue(Bls12381.g1IsSubgroupPoint(sig));
    assertTrue(Bls12381.g2IsSubgroupPoint(pk));
    assertFalse(Bls12381.g2IsSubgroupPoint(garbageG2));
    assertTrue(PerasBls.isValidPublicKey(pk));
    assertTrue(PerasBls.isValidSignaturePoint(sig));
  }

  @Test
  void genuineOffSubgroupAndTorsionPointsAreRejectedEverywhere() {
    // M-2: finite on-curve off-subgroup points and cofactor-malleated sig+T / pk+T — the exact
    // inputs a raw blst pairing would accept if the subgroup guard ever dropped.
    java.util.Random rnd = new java.util.Random(2026_09_25);
    byte[] pk = PerasP1TestSupport.publicKey(0);
    byte[] sig = PerasBls.signVote(PerasP1TestSupport.secretKey(0), ROUND, PerasBoostedBlock.origin());
    byte[] offG1 = PerasP1TestSupport.offSubgroupG1(rnd);
    byte[] offG2 = PerasP1TestSupport.offSubgroupG2(rnd);
    byte[] t1 = PerasP1TestSupport.torsionG1(offG1);
    byte[] t2 = PerasP1TestSupport.torsionG2(offG2);
    byte[] malleatedSig = Bls12381.g1Add(sig, t1); // sig + T1
    byte[] malleatedKey = Bls12381.g2Add(pk, t2); // pk + T2

    // Genuinely finite and on-curve (not infinity-flagged), yet refused by every Peras check.
    assertTrue((offG1[0] & 0x40) == 0 && (t1[0] & 0x40) == 0 && (malleatedSig[0] & 0x40) == 0);
    assertTrue((offG2[0] & 0x40) == 0 && (t2[0] & 0x40) == 0 && (malleatedKey[0] & 0x40) == 0);
    for (byte[] badSig : List.of(offG1, t1, malleatedSig)) {
      assertFalse(Bls12381.g1IsSubgroupPoint(badSig));
      assertFalse(PerasBls.isValidSignaturePoint(badSig));
      assertFalse(PerasBls.verifyVote(pk, ROUND, PerasBoostedBlock.origin(), badSig));
      assertFalse(PerasBls.verifyVrf(pk, ROUND, Nonce.NEUTRAL, badSig));
    }
    for (byte[] badKey : List.of(offG2, t2, malleatedKey)) {
      assertFalse(Bls12381.g2IsSubgroupPoint(badKey));
      assertFalse(PerasBls.isValidPublicKey(badKey));
      assertFalse(PerasBls.verifyVote(badKey, ROUND, PerasBoostedBlock.origin(), sig));
    }
    // And through the batch path (validating MSM must refuse them in-pass).
    byte[] transcript = Blake2b.hash256("m2-transcript".getBytes(StandardCharsets.US_ASCII));
    assertFalse(
        PerasBls.batchVerifyVotes(
            List.of(pk), ROUND, PerasBoostedBlock.origin(), List.of(malleatedSig), transcript));
    assertFalse(
        PerasBls.batchVerifyVotes(
            List.of(malleatedKey), ROUND, PerasBoostedBlock.origin(), List.of(sig), transcript));
    assertFalse(
        PerasBls.batchVerifyVrf(
            List.of(pk, PerasP1TestSupport.publicKey(1)),
            ROUND,
            Nonce.NEUTRAL,
            List.of(sig, offG1),
            transcript));
  }

  @Test
  void mutatingAnySingleSignatureChangesEveryChallengeScalar() {
    // C-1: challengeScalars commits to the whole batch (batchRoot) first, so one mutated sig_i
    // re-randomizes EVERY c_j — no independently solvable per-element scalar.
    PerasBoostedBlock boosted = PerasP1TestSupport.boostedBlock();
    List<byte[]> pks =
        List.of(PerasP1TestSupport.publicKey(0), PerasP1TestSupport.publicKey(1), PerasP1TestSupport.publicKey(2));
    List<byte[]> sigs =
        List.of(
            PerasBls.signVote(PerasP1TestSupport.secretKey(0), ROUND, boosted),
            PerasBls.signVote(PerasP1TestSupport.secretKey(1), ROUND, boosted),
            PerasBls.signVote(PerasP1TestSupport.secretKey(2), ROUND, boosted));
    byte[] transcript = Blake2b.hash256("c1-transcript".getBytes(StandardCharsets.US_ASCII));
    BigInteger[] base = PerasBls.challengeScalars(transcript, sigs, pks);
    assertArrayEquals(base, PerasBls.challengeScalars(transcript, sigs, pks), "deterministic");
    for (int i = 0; i < sigs.size(); i++) {
      byte[] mutated = sigs.get(i).clone();
      mutated[mutated.length - 1] ^= 0x01;
      List<byte[]> mutatedSigs = new java.util.ArrayList<>(sigs);
      mutatedSigs.set(i, mutated);
      BigInteger[] after = PerasBls.challengeScalars(transcript, mutatedSigs, pks);
      for (int j = 0; j < after.length; j++) {
        assertFalse(
            after[j].equals(base[j]),
            "mutating sig_" + i + " must change scalar c_" + j + " as well");
      }
    }
  }

  @Test
  void msmSeamMatchesRawBls12381() {
    byte[][] g1Points = {
      PerasBls.signVote(PerasP1TestSupport.secretKey(0), ROUND, PerasBoostedBlock.origin()),
      PerasBls.signVote(PerasP1TestSupport.secretKey(1), ROUND, PerasBoostedBlock.origin())
    };
    byte[][] g2Points = {PerasP1TestSupport.publicKey(0), PerasP1TestSupport.publicKey(1)};
    BigInteger[] scalars = {BigInteger.valueOf(12345), BigInteger.valueOf(67890)};
    assertArrayEquals(
        Bls12381.g1MultiScalarMul(scalars, g1Points), BlsVote.g1MultiScalarMul(scalars, g1Points));
    assertArrayEquals(
        Bls12381.g2MultiScalarMul(scalars, g2Points), BlsVote.g2MultiScalarMul(scalars, g2Points));
    assertTrue(BlsVote.isPublicKeyPoint(g2Points[0]));
  }

  @Test
  void batchVerifyVotesAcceptsHonestAndRejectsSwapAndRogueCancellation() {
    PerasBoostedBlock boosted = PerasP1TestSupport.boostedBlock();
    List<byte[]> pks =
        List.of(PerasP1TestSupport.publicKey(0), PerasP1TestSupport.publicKey(1), PerasP1TestSupport.publicKey(2));
    List<byte[]> sigs =
        List.of(
            PerasBls.signVote(PerasP1TestSupport.secretKey(0), ROUND, boosted),
            PerasBls.signVote(PerasP1TestSupport.secretKey(1), ROUND, boosted),
            PerasBls.signVote(PerasP1TestSupport.secretKey(2), ROUND, boosted));
    byte[] transcript = Blake2b.hash256("batch-transcript".getBytes(StandardCharsets.US_ASCII));
    assertTrue(PerasBls.batchVerifyVotes(pks, ROUND, boosted, sigs, transcript));

    List<byte[]> swapped = List.of(sigs.get(1), sigs.get(0), sigs.get(2));
    assertFalse(
        PerasBls.batchVerifyVotes(pks, ROUND, boosted, swapped, transcript),
        "swapping two voters' signatures must fail the linearized batch");

    // Cancellation attack: sig2' = sig2 - sig1 under pk2 makes the unit-scalar sums collapse
    // toward pk2's own pairing; hashed per-position scalars must still reject it.
    byte[] cancelled =
        Bls12381.g1Add(sigs.get(2), Bls12381.g1Neg(sigs.get(0)));
    List<byte[]> rogue = List.of(sigs.get(0), cancelled, sigs.get(2));
    assertFalse(PerasBls.batchVerifyVotes(pks, ROUND, boosted, rogue, transcript));

    // Challenge scalars are never 0 or 1.
    for (BigInteger scalar : PerasBls.challengeScalars(transcript, sigs, pks)) {
      assertFalse(scalar.equals(BigInteger.ZERO));
      assertFalse(scalar.equals(BigInteger.ONE));
    }
  }

  @Test
  void batchVerifyVrfRejectsSwappedOutputs() {
    Nonce nonce = PerasP1TestSupport.epochNonce();
    List<byte[]> pks = List.of(PerasP1TestSupport.publicKey(3), PerasP1TestSupport.publicKey(4));
    List<byte[]> vrfs =
        List.of(
            PerasBls.signVrf(PerasP1TestSupport.secretKey(3), ROUND, nonce),
            PerasBls.signVrf(PerasP1TestSupport.secretKey(4), ROUND, nonce));
    byte[] transcript = Blake2b.hash256("vrf-transcript".getBytes(StandardCharsets.US_ASCII));
    assertTrue(PerasBls.batchVerifyVrf(pks, ROUND, nonce, vrfs, transcript));
    assertFalse(
        PerasBls.batchVerifyVrf(pks, ROUND, nonce, List.of(vrfs.get(1), vrfs.get(0)), transcript),
        "swapping VRF outputs between voters must fail");
    assertFalse(PerasBls.batchVerifyVrf(pks, ROUND, nonce, List.of(vrfs.get(0)), transcript));
    assertFalse(
        PerasBls.batchVerifyVrf(
            List.of(pks.get(0)), ROUND, nonce, vrfs, transcript));
  }
}
