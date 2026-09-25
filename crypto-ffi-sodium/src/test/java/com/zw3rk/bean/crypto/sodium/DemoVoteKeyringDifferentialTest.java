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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import java.math.BigInteger;
import java.util.ArrayList;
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
}
