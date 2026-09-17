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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import java.math.BigInteger;
import org.junit.jupiter.api.Test;

/**
 * The <b>demo-wire</b> prototype vote scheme ({@link BlsVote#demoVoteSecretKeyFromPoolId}, {@link
 * BlsVote#signDemoVote}, {@link BlsVote#verifyDemoVote}) — pinned to {@code
 * intersectmbo/ouroboros-consensus@leios-prototype}: a pool's BLS min-sig key is the cold-key hash
 * (pool id) zero-padded to 32 bytes, read big-endian, reduced mod the group order; the vote is
 * signed under the IETF POP DST with no augmentation. See {@code
 * lode/research/leios/testnet-wire.md} §CONFIRMED. This is distinct from the CIP-0164 {@code
 * signLeios} scheme (DST {@code "Leios"}, eid augmentation).
 */
final class BlsDemoVoteTest {

  /** BLS12-381 group order r — the reduction modulus the prototype's scalar import uses. */
  private static final BigInteger R =
      new BigInteger("73eda753299d7d483339d80809a1d80553bda402fffe5bfeffffffff00000001", 16);

  private static byte[] poolId(int seed) {
    byte[] b = new byte[28]; // a pool id is a 28-byte Blake2b-224 cold-key hash
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (seed * 31 + i + 1);
    }
    return b;
  }

  private static byte[] msg(int seed, int len) {
    byte[] b = new byte[len];
    for (int i = 0; i < len; i++) {
      b[i] = (byte) (seed * 7 + i);
    }
    return b;
  }

  @Test
  void keyDerivationMatchesPad32BigEndianModR() {
    byte[] pool = poolId(1);
    // Reference: 28-byte pool id in the HIGH bytes, 4 trailing zero bytes, big-endian, mod r.
    byte[] seed32 = new byte[32];
    System.arraycopy(pool, 0, seed32, 0, 28);
    BigInteger expected = new BigInteger(1, seed32).mod(R);

    BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(pool);
    assertEquals(expected, sk);
    // Deterministic.
    assertEquals(sk, BlsVote.demoVoteSecretKeyFromPoolId(pool));
  }

  @Test
  void keyDerivationRejectsTheZeroScalarAndOversizedIds() {
    assertThrows(
        IllegalArgumentException.class,
        () -> BlsVote.demoVoteSecretKeyFromPoolId(new byte[28]),
        "an all-zero pool id derives the zero scalar, which is rejected");
    assertThrows(
        IllegalArgumentException.class,
        () -> BlsVote.demoVoteSecretKeyFromPoolId(new byte[33]),
        "a pool id larger than 32 bytes is rejected");
  }

  @Test
  void signAndVerifyRoundTrips() {
    BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(poolId(2));
    byte[] pk = BlsVote.publicKey(sk);
    byte[] m = msg(3, 43);
    byte[] sig = BlsVote.signDemoVote(sk, m);
    assertEquals(BlsVote.SIGNATURE_SIZE, sig.length, "48-byte G1 min-sig");
    assertTrue(BlsVote.verifyDemoVote(pk, m, sig));
  }

  @Test
  void verifyRejectsWrongMessageWrongKeyAndMalformed() {
    BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(poolId(4));
    byte[] pk = BlsVote.publicKey(sk);
    byte[] sig = BlsVote.signDemoVote(sk, msg(5, 40));

    assertFalse(BlsVote.verifyDemoVote(pk, msg(6, 40), sig), "wrong message must not verify");
    byte[] otherPk = BlsVote.publicKey(BlsVote.demoVoteSecretKeyFromPoolId(poolId(7)));
    assertFalse(BlsVote.verifyDemoVote(otherPk, msg(5, 40), sig), "wrong key must not verify");
    // Subgroup/identity hardening + malformed inputs return false, never throw.
    byte[] identityG1 = new byte[BlsVote.SIGNATURE_SIZE];
    identityG1[0] = (byte) 0xc0;
    assertFalse(BlsVote.verifyDemoVote(pk, msg(5, 40), identityG1));
    assertFalse(BlsVote.verifyDemoVote(pk, msg(5, 40), new byte[47]));
  }

  @Test
  void demoSchemeDiffersFromTheCipLeiosScheme() {
    // Same key + same (slot,eb) message bytes, but the CIP signLeios (DST "Leios", eid aug) must
    // NOT
    // produce a signature that the demo verifier accepts — they are different ciphersuites.
    BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(poolId(8));
    byte[] pk = BlsVote.publicKey(sk);
    byte[] eid = msg(9, 8);
    byte[] eb = msg(10, 32);
    byte[] cipSig = BlsVote.signVoteMessage(sk, eid, eb); // DST "Leios", eid augmentation
    byte[] concat = new byte[eid.length + eb.length];
    System.arraycopy(eid, 0, concat, 0, eid.length);
    System.arraycopy(eb, 0, concat, eid.length, eb.length);
    assertFalse(
        BlsVote.verifyDemoVote(pk, concat, cipSig),
        "CIP signLeios output must not verify under the demo (IETF POP) verifier");
  }
}
