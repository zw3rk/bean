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
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * L-VFLOOD: {@link SodiumBlsVote#demoVoteKeyring} must answer EXACTLY what {@link
 * SodiumBlsVote#verifyDemoVote} answers, for every (signature, key) pair — it is the same pairing
 * equation split at its final exponentiation, and the vote tally's acceptance rule depends on the
 * two never disagreeing. Differential over valid, foreign-message, re-stamped, random-byte,
 * wrong-length and identity signatures against a key list that includes malformed and duplicate
 * keys.
 *
 * <p>{@link #subgroupGuardIsLoadBearingOnBothPaths} adds the inputs where the {@code
 * validG1}/{@code validG2} subgroup guard is the ONLY thing standing between the pairing and a
 * forgery (L-VFLOOD crypto review, 2026-09-25): an identity key, off-subgroup and
 * cofactor-malleated signatures and keys. At the raw blst level {@code sig0 + T1} under {@code
 * pk0}, a torsion signature under the identity key, and identity under identity all "verify" on
 * BOTH the full and the split path. Dropping {@code validG1} from the split path makes this test
 * fail, and so does dropping both guards. Dropping {@code validG2} ALONE changes no verdict and
 * this test stays green: every raw acceptance found needs an invalid signature, which {@code
 * validG1} already refuses, and an invalid key against a valid signature does not verify even
 * raw. {@code validG2} is therefore defence in depth behind {@code validG1}, and no verdict-level
 * test can observe its removal while {@code validG1} stands (checked by removing each guard in
 * turn).
 */
final class DemoVoteKeyringDifferentialTest {

  private final SodiumBlsVote bls = new SodiumBlsVote();

  private static byte[] poolId(int seed) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (seed * 31 + i + 1);
    }
    return b;
  }

  @Test
  void keyringAgreesWithVerifyDemoVoteOnEveryPair() {
    byte[] message = new byte[34];
    message[0] = 0x58;
    message[1] = 0x20;
    List<BigInteger> secrets = new ArrayList<>();
    List<byte[]> keys = new ArrayList<>();
    for (int i = 0; i < 8; i++) {
      BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(poolId(i));
      secrets.add(sk);
      keys.add(bls.publicKey(sk));
    }
    keys.add(keys.get(2).clone()); // a duplicate key (two seats, one key)
    keys.add(new byte[96]); // all-zero bytes: not a valid compressed G2 point
    keys.add(new byte[5]); // wrong length

    byte[] other = message.clone();
    other[33] = 1;
    Random r = new Random(11);
    List<byte[]> sigs = new ArrayList<>();
    for (BigInteger sk : secrets) {
      sigs.add(bls.signDemoVote(sk, message)); // genuine
      sigs.add(bls.signDemoVote(sk, other)); // valid point, foreign message
    }
    for (int i = 0; i < 6; i++) {
      byte[] junk = new byte[48];
      r.nextBytes(junk);
      sigs.add(junk);
    }
    byte[] infinity = new byte[48];
    infinity[0] = (byte) 0xc0; // compressed point at infinity
    sigs.add(infinity);
    sigs.add(new byte[47]); // wrong length

    BlsVote.DemoVoteKeyring keyring = bls.demoVoteKeyring(keys, message);
    int positives = 0;
    for (byte[] sig : sigs) {
      Optional<BlsVote.DemoVoteKeyring.PreparedSignature> p = keyring.prepare(sig);
      for (int k = 0; k < keys.size(); k++) {
        boolean expected = bls.verifyDemoVote(keys.get(k), message, sig);
        boolean actual = p.isPresent() && p.get().verifiesUnder(k);
        assertEquals(expected, actual, "sig/key disagreement at key " + k);
        if (expected) {
          positives++;
        }
      }
    }
    // 8 genuine signatures verify under their own key, and #2's also under its duplicate.
    assertEquals(9, positives, "the differential exercised real positives, not only rejections");
    assertTrue(keyring.prepare(new byte[48]).isEmpty(), "an all-zero sig is not a G1 point");
  }

  // ---- the subgroup-guard cases (generators from the crypto review's probe) --------------------

  private static final BigInteger P =
      new BigInteger(
          "1a0111ea397fe69a4b1ba7b6434bacd764774b84f38512bf6730d2a0f6b0f6241eabfffeb153ffffb9feffffffffaaab",
          16);

  private static final byte[] DEMO_DST =
      "BLS_SIG_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_".getBytes(StandardCharsets.US_ASCII);

  private static String decodeFailure(Runnable decode) {
    try {
      decode.run();
      return "OK";
    } catch (RuntimeException e) {
      return String.valueOf(e.getMessage());
    }
  }

  /** A compressed G1 encoding that is on the curve but NOT in the prime-order subgroup. */
  private static byte[] offSubgroupG1(Random rnd) {
    for (int tries = 0; tries < 100_000; tries++) {
      byte[] b = new byte[48];
      rnd.nextBytes(b);
      b[0] = (byte) (0x80 | (b[0] & 0x3f & ~0x40)); // compressed, not infinity, random sign
      byte[] x = b.clone();
      x[0] &= 0x1f;
      if (new BigInteger(1, x).compareTo(P) >= 0) {
        continue;
      }
      if (decodeFailure(() -> Bls12381.g1Uncompress(b)).contains("not in subgroup G1")) {
        return b;
      }
    }
    throw new IllegalStateException("no off-subgroup G1 point found");
  }

  /** A compressed G2 encoding that is on the curve but NOT in the prime-order subgroup. */
  private static byte[] offSubgroupG2(Random rnd) {
    for (int tries = 0; tries < 100_000; tries++) {
      byte[] b = new byte[96];
      rnd.nextBytes(b);
      b[0] = (byte) (0x80 | (b[0] & 0x3f & ~0x40));
      b[48] &= 0x1f;
      byte[] c1 = Arrays.copyOfRange(b, 0, 48);
      c1[0] &= 0x1f;
      byte[] c0 = Arrays.copyOfRange(b, 48, 96);
      if (new BigInteger(1, c1).compareTo(P) >= 0 || new BigInteger(1, c0).compareTo(P) >= 0) {
        continue;
      }
      if (decodeFailure(() -> Bls12381.g2Uncompress(b)).contains("not in subgroup G2")) {
        return b;
      }
    }
    throw new IllegalStateException("no off-subgroup G2 point found");
  }

  /** The raw blst pairing check with NO point validation: {@code e(H(m), pk) == e(sig, g2)}. */
  private static boolean rawPairingAccepts(byte[] h, byte[] pk, byte[] sig) {
    return Bls12381.finalVerify(
        Bls12381.millerLoop(h, pk), Bls12381.millerLoop(sig, Bls12381.g2Generator()));
  }

  @Test
  void subgroupGuardIsLoadBearingOnBothPaths() {
    Random rnd = new Random(2026_09_25);
    byte[] message = new byte[34];
    message[0] = 0x58;
    message[1] = 0x20;
    byte[] h = Bls12381.g1HashToGroup(message, DEMO_DST);
    BigInteger sk0 = BlsVote.demoVoteSecretKeyFromPoolId(poolId(0));
    byte[] pk0 = bls.publicKey(sk0);
    byte[] sig0 = bls.signDemoVote(sk0, message);
    BigInteger r = BlsVote.GROUP_ORDER;

    byte[] identityG1 = new byte[48];
    identityG1[0] = (byte) 0xc0;
    byte[] identityG2 = new byte[96];
    identityG2[0] = (byte) 0xc0;
    byte[] offG1 = offSubgroupG1(rnd);
    byte[] offG2 = offSubgroupG2(rnd);
    // Cofactor torsion: [r]P for an off-subgroup P (the scalar reduces mod r, so [r-1]P + P).
    byte[] t1 = Bls12381.g1Add(Bls12381.g1ScalarMul(offG1, r.subtract(BigInteger.ONE)), offG1);
    byte[] t2 = Bls12381.g2Add(Bls12381.g2ScalarMul(offG2, r.subtract(BigInteger.ONE)), offG2);
    byte[] malleatedSig = Bls12381.g1Add(sig0, t1); // sig0 + T1
    byte[] malleatedKey = Bls12381.g2Add(pk0, t2); // pk0 + T2

    // The inputs really are the dangerous ones: finite, rejected by validation, and — for the
    // three below — ACCEPTED by the raw, unvalidated pairing, so only the guard keeps them out.
    assertTrue((t1[0] & 0x40) == 0 && (t2[0] & 0x40) == 0, "torsion points are finite");
    assertThrows(RuntimeException.class, () -> Bls12381.g1Uncompress(malleatedSig));
    assertThrows(RuntimeException.class, () -> Bls12381.g2Uncompress(malleatedKey));
    assertTrue(rawPairingAccepts(h, pk0, malleatedSig), "raw: sig0 + T1 pairs like sig0");
    assertTrue(rawPairingAccepts(h, identityG2, t1), "raw: a torsion sig 'verifies' under O");
    assertTrue(rawPairingAccepts(h, identityG2, identityG1), "raw: O 'verifies' under O");
    // Every raw acceptance needs an invalid SIGNATURE. An invalid key paired against a VALID
    // signature does not verify even raw (blst's ate pairing over pk0 + T2 does not pair like
    // pk0), so with validG1 in place a dropped validG2 changes no verdict — see the class doc.
    assertFalse(rawPairingAccepts(h, malleatedKey, sig0), "raw: pk0 + T2 does not pair like pk0");

    List<byte[]> keys =
        List.of(
            pk0, // 0: genuine
            identityG2, // 1: identity (infinity) key
            offG2, // 2: on-curve, off-subgroup key
            malleatedKey, // 3: pk0 + T2
            t2); // 4: pure torsion key
    List<byte[]> sigs = List.of(sig0, identityG1, offG1, t1, malleatedSig);

    BlsVote.DemoVoteKeyring keyring = bls.demoVoteKeyring(keys, message);
    int positives = 0;
    for (int s = 0; s < sigs.size(); s++) {
      byte[] sig = sigs.get(s);
      Optional<BlsVote.DemoVoteKeyring.PreparedSignature> p = keyring.prepare(sig);
      for (int k = keys.size() - 1; k >= 0; k--) { // reverse: exercise the lazy per-key cache
        boolean full = bls.verifyDemoVote(keys.get(k), message, sig);
        boolean split = p.isPresent() && p.get().verifiesUnder(k);
        assertEquals(full, split, "split != full for sig #" + s + " under key #" + k);
        if (full) {
          positives++;
        }
      }
    }
    assertEquals(1, positives, "only the genuine sig under the genuine key verifies");
    for (byte[] bad : List.of(identityG1, offG1, t1, malleatedSig)) {
      assertTrue(keyring.prepare(bad).isEmpty(), "an invalid signature point is never prepared");
    }
    Optional<BlsVote.DemoVoteKeyring.PreparedSignature> genuine = keyring.prepare(sig0);
    for (int k = 1; k < keys.size(); k++) {
      assertFalse(genuine.orElseThrow().verifiesUnder(k), "invalid key #" + k + " verified sig0");
    }
  }
}
