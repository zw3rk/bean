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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.sodium.Bls12381;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The Leios <b>Fait-Accompli certificate aggregation</b> and <b>proof of possession</b>, pinned to
 * the reference ouroboros-leios {@code crypto-benchmarks.rs/src/bls_vote.rs} ({@code gen_cert_fa} /
 * {@code verify_cert_fa} / {@code make_pop} / {@code check_pop}). Exercises the per-signer {@code
 * hash_index} scalar transform over a mixed (persistent + non-persistent) committee and the
 * uncompressed-serialize primitives the scheme depends on.
 */
final class BlsCertFaTest {

  private static byte[] bytes(int seed, int len) {
    byte[] b = new byte[len];
    for (int i = 0; i < len; i++) {
      b[i] = (byte) (seed * 31 + i);
    }
    return b;
  }

  private static BigInteger sk(String seed) {
    return BlsVote.secretKeyFromSeed(seed.getBytes());
  }

  @Test
  void uncompressedSerializeHasTheReferenceSizes() {
    BigInteger s = sk("ser");
    byte[] pk = BlsVote.publicKey(s); // 96-byte compressed G2
    byte[] sig = BlsVote.signEligibility(s, bytes(1, 8)); // 48-byte compressed G1
    assertEquals(192, Bls12381.g2Serialize(pk).length, "G2 uncompressed serialize is 192 bytes");
    assertEquals(96, Bls12381.g1Serialize(sig).length, "G1 uncompressed serialize is 96 bytes");
    // Deterministic.
    assertEquals(
        java.util.HexFormat.of().formatHex(Bls12381.g2Serialize(pk)),
        java.util.HexFormat.of().formatHex(Bls12381.g2Serialize(pk)));
  }

  @Test
  void proofOfPossessionRoundTrips() {
    BigInteger s = sk("pop-voter");
    byte[] pk = BlsVote.publicKey(s);
    byte[] pop = BlsVote.makeLeiosPop(s, pk);
    assertEquals(2 * BlsVote.SIGNATURE_SIZE, pop.length, "PoP is mu1(48) ‖ mu2(48)");
    assertTrue(BlsVote.verifyLeiosPop(pk, pop));
    // A different key's PoP must not verify, nor a tampered or wrong-length one.
    byte[] otherPk = BlsVote.publicKey(sk("other"));
    assertFalse(BlsVote.verifyLeiosPop(otherPk, pop));
    byte[] tampered = pop.clone();
    tampered[0] ^= 0x01;
    assertFalse(BlsVote.verifyLeiosPop(pk, tampered));
    assertFalse(BlsVote.verifyLeiosPop(pk, new byte[95]));
  }

  // A mixed committee: 2 persistent + 3 non-persistent voters over one (eid, eb).
  private record Committee(
      byte[] eid,
      byte[] eb,
      List<byte[]> allPks,
      List<byte[]> nonPersPks,
      List<byte[]> nonPersSigmaEids,
      byte[] sigmaTildeM) {}

  private static Committee committee() {
    byte[] eid = bytes(1, 8);
    byte[] eb = bytes(2, 32);
    List<BigInteger> persistent = List.of(sk("p0"), sk("p1"));
    List<BigInteger> nonPersistent = List.of(sk("n0"), sk("n1"), sk("n2"));

    List<byte[]> allPks = new ArrayList<>();
    List<byte[]> allSigmaM = new ArrayList<>();
    for (BigInteger s : persistent) {
      allPks.add(BlsVote.publicKey(s));
      allSigmaM.add(BlsVote.signVoteMessage(s, eid, eb));
    }
    List<byte[]> nonPersPks = new ArrayList<>();
    List<byte[]> nonPersSigmaEids = new ArrayList<>();
    for (BigInteger s : nonPersistent) {
      byte[] pk = BlsVote.publicKey(s);
      allPks.add(pk);
      nonPersPks.add(pk);
      nonPersSigmaEids.add(BlsVote.signEligibility(s, eid));
      allSigmaM.add(BlsVote.signVoteMessage(s, eid, eb));
    }
    byte[] sigmaTildeM = BlsVote.genCertFa(nonPersSigmaEids, allSigmaM)[1];
    return new Committee(eid, eb, allPks, nonPersPks, nonPersSigmaEids, sigmaTildeM);
  }

  @Test
  void faCertificateRoundTrips() {
    Committee c = committee();
    assertTrue(
        BlsVote.verifyCertFa(
            c.allPks(), c.nonPersPks(), c.nonPersSigmaEids(), c.eid(), c.eb(), c.sigmaTildeM()));
  }

  @Test
  void faCertificateBindsToEidAndEb() {
    Committee c = committee();
    assertFalse(
        BlsVote.verifyCertFa(
            c.allPks(),
            c.nonPersPks(),
            c.nonPersSigmaEids(),
            bytes(99, 8),
            c.eb(),
            c.sigmaTildeM()),
        "wrong election id must not verify");
    assertFalse(
        BlsVote.verifyCertFa(
            c.allPks(),
            c.nonPersPks(),
            c.nonPersSigmaEids(),
            c.eid(),
            bytes(98, 32),
            c.sigmaTildeM()),
        "wrong endorser-block hash must not verify");
  }

  @Test
  void faCertificateRejectsAMissingSignerInTheMessageAggregate() {
    Committee c = committee();
    // Drop one signer's key: sigma_tilde_m still sums 5 sigs but Σpk only covers 4 → message leg
    // fails.
    List<byte[]> fewer = new ArrayList<>(c.allPks());
    fewer.remove(fewer.size() - 1);
    assertFalse(
        BlsVote.verifyCertFa(
            fewer, c.nonPersPks(), c.nonPersSigmaEids(), c.eid(), c.eb(), c.sigmaTildeM()));
  }

  @Test
  void faCertificateRejectsAWrongNonPersistentKey() {
    Committee c = committee();
    // Replace one non-persistent key with an unrelated key: the recomputed pk1 no longer matches
    // the
    // recomputed sigma_tilde_eid → eligibility leg fails.
    List<byte[]> swapped = new ArrayList<>(c.nonPersPks());
    swapped.set(0, BlsVote.publicKey(sk("intruder")));
    assertFalse(
        BlsVote.verifyCertFa(
            c.allPks(), swapped, c.nonPersSigmaEids(), c.eid(), c.eb(), c.sigmaTildeM()));
  }

  @Test
  void faCertificateRejectsMalformedShapes() {
    Committee c = committee();
    assertFalse(
        BlsVote.verifyCertFa(
            List.of(), c.nonPersPks(), c.nonPersSigmaEids(), c.eid(), c.eb(), c.sigmaTildeM()),
        "empty key set");
    assertFalse(
        BlsVote.verifyCertFa(
            c.allPks(),
            c.nonPersPks().subList(0, 2),
            c.nonPersSigmaEids(),
            c.eid(),
            c.eb(),
            c.sigmaTildeM()),
        "non-persistent key/sig count mismatch");
  }
}
