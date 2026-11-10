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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** ZD116: count-first gate for an indefinite-framed 2-element certificate. */
final class Regression_zd116_indefinite_cert_dispatch {

  private static byte[] pid(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 17 + i);
    }
    return b;
  }

  private static final LeiosCommittee C =
      LeiosCommittee.select(
          List.of(
              new PoolStake(pid(1), 100), new PoolStake(pid(2), 200), new PoolStake(pid(3), 300)),
          1,
          1);

  private static byte[] parent() {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (10 * 29 + i);
    }
    return b;
  }

  private static List<byte[]> keys() {
    List<byte[]> keys = new ArrayList<>();
    for (LeiosCommittee.Member m : C.members()) {
      keys.add(BlsVote.publicKey(BlsVote.demoVoteSecretKeyFromPoolId(m.poolId())));
    }
    return keys;
  }

  private static byte[] definiteCert() {
    List<byte[]> sigs = new ArrayList<>();
    byte[] preimage = LeiosVoteTally.preimage(parent());
    for (int id : List.of(1, 2)) {
      BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(C.member(id).orElseThrow().poolId());
      sigs.add(BlsVote.signDemoVote(sk, preimage));
    }
    return new LeiosCert(LeiosCert.bitfield(C.size(), List.of(1, 2)), BlsVote.aggregateSignatures(sigs))
        .encode();
  }

  /** 0x9f, the two byte strings of the definite form, 0xff. */
  private static byte[] indefiniteCert() {
    byte[] d = definiteCert();
    byte[] out = new byte[d.length + 1];
    out[0] = (byte) 0x9f;
    System.arraycopy(d, 1, out, 1, d.length - 1);
    out[d.length] = (byte) 0xff;
    return out;
  }

  private static boolean verify(byte[] cert) {
    return LeiosCertVerifier.verify(cert, parent(), C, keys(), 3, 4);
  }

  @AfterEach
  void clear() {
    System.clearProperty(LeiosCertVerifier.ACCEPT_INDEFINITE_PROPERTY);
  }

  @Test
  void definiteFormStillVerifies() {
    assertTrue(verify(definiteCert()));
  }

  @Test
  void indefiniteIsRefusedAndCountedByDefault() {
    long before = LeiosCertVerifier.indefiniteRefusedCount();
    assertFalse(verify(indefiniteCert()));
    assertEquals(before + 1, LeiosCertVerifier.indefiniteRefusedCount());
  }

  @Test
  void indefiniteIsAcceptedBehindTheSwitch() {
    System.setProperty(LeiosCertVerifier.ACCEPT_INDEFINITE_PROPERTY, "true");
    assertTrue(verify(indefiniteCert()));
  }

  @Test
  void switchedOnStillRejectsAMalformedIndefiniteCert() {
    System.setProperty(LeiosCertVerifier.ACCEPT_INDEFINITE_PROPERTY, "true");
    byte[] bad = indefiniteCert();
    byte[] noBreak = Arrays.copyOf(bad, bad.length - 1);
    assertFalse(verify(noBreak));
  }
}
