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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import java.math.BigInteger;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * T130/T131 (with T149 covered by the unchanged {@link BlsVoteTest} + {@link BlsCertFaTest}
 * validation suites, which pin the post-removal behaviour of the fused {@code
 * Bls12381.checkedG1Affine}/{@code checkedG2Affine} paths).
 *
 * <ul>
 *   <li>T130: {@code genCertFa}/{@code verifyCertFa} fuse {@code hashSigs + transformedSumValidG1}
 *       so each non-persistent signature is uncompressed + subgroup-checked once per certificate —
 *       the fused result must equal the old two-call result.
 *   <li>T131: an aggregate that cancels to the identity must surface as {@code null} (never the
 *       compressed infinity), and the certificate paths must refuse it.
 * </ul>
 */
final class BlsCertFusedSumTest {

  private static BigInteger sk(String seed) {
    return BlsVote.secretKeyFromSeed(seed.getBytes());
  }

  private static byte[] eid(int seed) {
    byte[] b = new byte[8];
    for (int i = 0; i < 8; i++) {
      b[i] = (byte) (seed * 31 + i);
    }
    return b;
  }

  @Test
  void fusedHashAndSumMatchesTheTwoCallPath() {
    byte[] eid = eid(7);
    List<BigInteger> keys = List.of(sk("f0"), sk("f1"), sk("f2"), sk("f3"));
    List<byte[]> sigs = keys.stream().map(s -> BlsVote.signEligibility(s, eid)).toList();

    Bls12381.HashedSum fused =
        Bls12381.hashAndTransformedSumValidG1(
            sigs,
            newSha256(),
            h -> {
              BigInteger[] scalars = new BigInteger[sigs.size()];
              for (int i = 0; i < scalars.length; i++) {
                scalars[i] = BlsVote.hashIndexScalar(i, h);
              }
              return scalars;
            });

    assertArrayEquals(BlsVote.hashSigs(sigs), fused.hash(), "same hash_sigs digest");
    BigInteger[] scalars = new BigInteger[sigs.size()];
    for (int i = 0; i < scalars.length; i++) {
      scalars[i] = BlsVote.hashIndexScalar(i, fused.hash());
    }
    assertArrayEquals(
        Bls12381.transformedSumValidG1(sigs, scalars), fused.sum(), "same transformed sum");
    assertNotNull(fused.sum());
  }

  @Test
  void transformedSumsReturnNullWhenInputsCancelToIdentity() {
    byte[] eid = eid(9);
    byte[] sig = BlsVote.signEligibility(sk("idem"), eid);
    byte[] pk = BlsVote.publicKey(sk("idem"));

    // A zero scalar annihilates even a single point: the sum IS the identity.
    assertNull(
        Bls12381.transformedSumValidG1(List.of(sig), new BigInteger[] {BigInteger.ZERO}),
        "zero-scaled G1 sum must be null, not the compressed infinity");
    assertNull(
        Bls12381.transformedSumValidG2(List.of(pk), new BigInteger[] {BigInteger.ZERO}),
        "zero-scaled G2 sum must be null, not the compressed infinity");
    // [P, P] with [1, r-1] cancels: (1 + (r-1))·P = 0.
    BigInteger negOne = BlsVote.GROUP_ORDER.subtract(BigInteger.ONE);
    assertNull(
        Bls12381.transformedSumValidG1(
            List.of(sig, sig), new BigInteger[] {BigInteger.ONE, negOne}),
        "cancelling G1 sum must be null, not the compressed infinity");
    assertNull(
        Bls12381.transformedSumValidG2(List.of(pk, pk), new BigInteger[] {BigInteger.ONE, negOne}),
        "cancelling G2 sum must be null, not the compressed infinity");

    // Sanity: a unit scalar reproduces the point (non-null).
    assertArrayEquals(
        sig, Bls12381.transformedSumValidG1(List.of(sig), new BigInteger[] {BigInteger.ONE}));
    assertArrayEquals(
        pk, Bls12381.transformedSumValidG2(List.of(pk), new BigInteger[] {BigInteger.ONE}));
  }

  @Test
  void genCertFaRefusesAnIdentityAggregate() {
    byte[] eid = eid(11);
    BigInteger s = sk("only");
    // No non-persistent signatures: the eligibility aggregate is empty (null) — refusing loudly
    // instead of emitting a certificate around the point at infinity.
    assertThrows(
        IllegalStateException.class,
        () -> BlsVote.genCertFa(List.of(), List.of(BlsVote.signEligibility(s, eid))),
        "genCertFa must refuse an identity eligibility aggregate");

    // The normal path is unaffected: a real committee still certifies and verifies.
    List<BigInteger> nonPers = List.of(sk("g0"), sk("g1"));
    List<byte[]> pks = nonPers.stream().map(BlsVote::publicKey).toList();
    List<byte[]> eids = nonPers.stream().map(k -> BlsVote.signEligibility(k, eid)).toList();
    List<byte[]> msgs = nonPers.stream().map(k -> BlsVote.signVoteMessage(k, eid, eid)).toList();
    byte[][] cert = BlsVote.genCertFa(eids, msgs);
    assertTrue(
        BlsVote.verifyCertFa(pks, pks, eids, eid, eid, cert[1]),
        "a genuine certificate still verifies through the fused path");
    assertNotNull(cert[0]);
    assertNotNull(cert[1]);
  }

  @Test
  void verifyCertFaStillFailsClosedOnMalformedPoints() {
    byte[] eid = eid(13);
    BigInteger s = sk("v0");
    byte[] pk = BlsVote.publicKey(s);
    byte[] good = BlsVote.signEligibility(s, eid);
    byte[] bad = good.clone();
    bad[0] ^= 0x01; // almost certainly off-curve / out of subgroup
    assertFalse(
        BlsVote.verifyCertFa(List.of(pk), List.of(pk), List.of(bad), eid, eid, good),
        "a malformed eligibility sig must not verify");
  }

  @Test
  void publicMsmRoutesThroughValidatingSum() {
    // M-1: BlsVote.g{1,2}MultiScalarMul (SodiumBlsVote) must validate through
    // transformedSumValidG{1,2}: off-subgroup/torsion/identity inputs throw instead of being
    // folded unchecked, and a cancelling sum returns null (never compressed infinity).
    byte[] eid = eid(21);
    byte[] sig = BlsVote.signEligibility(sk("m1"), eid);
    byte[] pk = BlsVote.publicKey(sk("m1"));
    BigInteger negOne = BlsVote.GROUP_ORDER.subtract(BigInteger.ONE);

    // Valid inputs agree with the raw MSM and with transformedSumValid.
    assertArrayEquals(
        Bls12381.g1MultiScalarMul(
            new BigInteger[] {BigInteger.valueOf(7)}, new byte[][] {sig}),
        BlsVote.g1MultiScalarMul(new BigInteger[] {BigInteger.valueOf(7)}, new byte[][] {sig}));
    assertArrayEquals(
        pk,
        BlsVote.g2MultiScalarMul(new BigInteger[] {BigInteger.ONE}, new byte[][] {pk}));

    // Cancellation to the identity surfaces as null on the public seam.
    assertNull(
        BlsVote.g1MultiScalarMul(
            new BigInteger[] {BigInteger.ONE, negOne}, new byte[][] {sig, sig}));
    assertNull(
        BlsVote.g2MultiScalarMul(
            new BigInteger[] {BigInteger.ONE, negOne}, new byte[][] {pk, pk}));

    // Identity inputs are refused (checkedG1AffineInto rejects the identity), never folded.
    byte[] identityG1 = new byte[48];
    identityG1[0] = (byte) 0xC0;
    byte[] identityG2 = new byte[96];
    identityG2[0] = (byte) 0xC0;
    assertThrows(
        RuntimeException.class,
        () ->
            BlsVote.g1MultiScalarMul(
                new BigInteger[] {BigInteger.ONE}, new byte[][] {identityG1}));
    assertThrows(
        RuntimeException.class,
        () ->
            BlsVote.g2MultiScalarMul(
                new BigInteger[] {BigInteger.ONE}, new byte[][] {identityG2}));
  }

  private static java.security.MessageDigest newSha256() {
    try {
      return java.security.MessageDigest.getInstance("SHA-256");
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
