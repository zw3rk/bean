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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigInteger;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * T9/F5b–F5c: the VRF and Leios-BLS seams follow the same latched install-once contract {@link
 * Ed25519} and {@link Blake2b} do (covered by {@code BackendLatchTest}), with one deliberate
 * difference — neither has a pure-JVM implementation to default to, so the unarmed state is a loud
 * failure rather than a fallback.
 *
 * <p>This suite runs in {@code :crypto}, whose test classpath contains <b>no</b> {@code
 * crypto-ffi-sodium}. That is the point: every assertion below holds with no native library
 * anywhere near the JVM, which is what the seams exist to make possible.
 */
final class VrfAndBlsBackendLatchTest {

  @BeforeEach
  @AfterEach
  void reset() {
    Vrf.resetBackendForTesting();
    BlsVote.resetBackendForTesting();
  }

  // --- Vrf --------------------------------------------------------------------------------------

  @Test
  void vrfIsUnavailableUntilABackendIsInstalled() {
    assertTrue(
        Vrf.backendName().endsWith("Unavailable"),
        "with no provider on the classpath the VRF must resolve to the unavailable backend, got "
            + Vrf.backendName());
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> Vrf.prove(new byte[64], new byte[32]));
    assertTrue(
        e.getMessage().contains("no VRF backend is installed"),
        "the message must say what is missing and how to supply it: " + e.getMessage());
    assertTrue(
        e.getMessage().contains("crypto-ffi-sodium"),
        "the message must name the module that provides one: " + e.getMessage());
  }

  @Test
  void vrfUnavailableDoesNotLatch() {
    assertThrows(IllegalStateException.class, () -> Vrf.proofToHash(new byte[80]));
    // A failed resolution must not block the install that would fix it.
    assertDoesNotThrow(() -> Vrf.setBackend(new CountingVrf()));
    assertEquals(CountingVrf.class.getName(), Vrf.backendName());
  }

  @Test
  void vrfInstallBeforeUseWinsThenLatches() {
    CountingVrf fake = new CountingVrf();
    Vrf.setBackend(fake);
    assertEquals(1, Vrf.prove(new byte[64], new byte[32])[0]);
    assertEquals(1, fake.proves);
    assertThrows(
        IllegalStateException.class,
        () -> Vrf.setBackend(new ThrowingVrf()),
        "a different VRF implementation after first use must be refused");
  }

  @Test
  void vrfReinstallingTheSameImplementationAfterUseIsIdempotent() {
    Vrf.setBackend(new CountingVrf());
    Vrf.prove(new byte[64], new byte[32]);
    assertDoesNotThrow(() -> Vrf.setBackend(new CountingVrf()));
  }

  @Test
  void vrfResetReleasesTheLatch() {
    Vrf.setBackend(new CountingVrf());
    Vrf.prove(new byte[64], new byte[32]);
    Vrf.resetBackendForTesting();
    assertDoesNotThrow(() -> Vrf.setBackend(new ThrowingVrf()));
  }

  @Test
  void vrfSizesAreTheDraft03WireSizes() {
    // Pinned here as well as in SodiumVrf's ABI check, because consensus sizes its buffers and
    // length-checks its keys from these constants without the native module on its classpath.
    assertEquals(32, Vrf.PUBLIC_KEY_SIZE);
    assertEquals(64, Vrf.SECRET_KEY_SIZE);
    assertEquals(32, Vrf.SEED_SIZE);
    assertEquals(80, Vrf.PROOF_SIZE);
    assertEquals(64, Vrf.OUTPUT_SIZE);
  }

  // --- BlsVote ----------------------------------------------------------------------------------

  @Test
  void blsIsUnavailableUntilABackendIsInstalled() {
    assertTrue(BlsVote.backendName().endsWith("Unavailable"), BlsVote.backendName());
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> BlsVote.publicKey(BigInteger.ONE));
    assertTrue(e.getMessage().contains("no BLS12-381 backend is installed"), e.getMessage());
  }

  @Test
  void blsInstallBeforeUseWinsThenLatches() {
    BlsVote.setBackend(new RecordingBls());
    assertTrue(BlsVote.verifyDemoVote(new byte[96], new byte[1], new byte[48]));
    assertThrows(
        IllegalStateException.class,
        () -> BlsVote.setBackend(new UnusableBls()),
        "a different BLS implementation after first use must be refused");
  }

  /**
   * The half of the Leios vote scheme that needs no curve arithmetic must work with no backend at
   * all — that is what lets the ledger and consensus decode, size-check and tag-select Leios keys
   * on a classpath with no native module, which was impossible while the whole type lived in {@code
   * crypto-ffi-sodium}.
   */
  @Test
  void theCurveFreeHalfOfTheSchemeNeedsNoBackend() {
    assertTrue(BlsVote.backendName().endsWith("Unavailable"), "precondition: no backend installed");

    assertEquals(48, BlsVote.SIGNATURE_SIZE);
    assertEquals(96, BlsVote.PUBLIC_KEY_SIZE);
    assertEquals(48, BlsVote.POSSESSION_PROOF_SIZE);

    // Scalar derivations (Blake2b / BigInteger only).
    assertEquals(
        BlsVote.secretKeyFromSeed(new byte[] {1}), BlsVote.secretKeyFromSeed(new byte[] {1}));
    byte[] poolId = new byte[28];
    poolId[0] = 0x2a;
    assertTrue(BlsVote.demoVoteSecretKeyFromPoolId(poolId).signum() > 0);
    assertThrows(
        IllegalArgumentException.class,
        () -> BlsVote.demoVoteSecretKeyFromPoolId(new byte[28]),
        "an all-zero pool id reduces to the zero scalar, which cardano-base rejects");
    assertTrue(
        BlsVote.hashIndexScalar(3, new byte[32]).compareTo(BlsVote.GROUP_ORDER) < 0,
        "the Fait-Accompli index scalar is reduced mod the group order");

    // Domain-separation tag selection, including the cardano-base#695 flip switch.
    assertEquals(BlsVote.PopDst.SIGNING_SUITE, BlsVote.resolvePopDst(null));
    assertEquals(BlsVote.PopDst.SIGNING_SUITE, BlsVote.resolvePopDst("sig"));
    assertEquals(BlsVote.PopDst.POP_SUITE, BlsVote.resolvePopDst("pop"));
    assertThrows(IllegalArgumentException.class, () -> BlsVote.resolvePopDst("nonsense"));
    assertEquals(
        "BLS_POP_BLS12381G1_XMD:SHA-256_SSWU_RO_POP_",
        new String(BlsVote.PopDst.POP_SUITE.tag(), java.nio.charset.StandardCharsets.US_ASCII));

    // Malformed-input rejections are decided before the backend is consulted, so a bad
    // registration is rejected identically with or without a native library.
    assertTrue(!BlsVote.verifyPossessionProof(new byte[95], new byte[48], BlsVote.PopDst.SIGNING_SUITE));
    assertTrue(!BlsVote.verifyLeiosPop(new byte[96], new byte[3]));
    assertTrue(
        !BlsVote.fastAggregateVerifyLeios(List.of(), new byte[1], new byte[1], new byte[48]));

    assertTrue(
        BlsVote.backendName().endsWith("Unavailable"),
        "none of the above may have armed a backend");
  }

  // --- fakes ------------------------------------------------------------------------------------

  private static final class CountingVrf implements Vrf.Backend {
    private int proves;

    @Override
    public Vrf.KeyPair keypairFromSeed(byte[] seed) {
      return new Vrf.KeyPair(new byte[Vrf.PUBLIC_KEY_SIZE], new byte[Vrf.SECRET_KEY_SIZE]);
    }

    @Override
    public byte[] prove(byte[] secretKey, byte[] message) {
      proves++;
      byte[] proof = new byte[Vrf.PROOF_SIZE];
      proof[0] = 1;
      return proof;
    }

    @Override
    public Optional<byte[]> verify(byte[] verificationKey, byte[] message, byte[] proof) {
      return Optional.of(new byte[Vrf.OUTPUT_SIZE]);
    }

    @Override
    public Optional<byte[]> proofToHash(byte[] proof) {
      return Optional.of(new byte[Vrf.OUTPUT_SIZE]);
    }
  }

  private static final class ThrowingVrf implements Vrf.Backend {
    @Override
    public Vrf.KeyPair keypairFromSeed(byte[] seed) {
      throw new UnsupportedOperationException();
    }

    @Override
    public byte[] prove(byte[] secretKey, byte[] message) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Optional<byte[]> verify(byte[] verificationKey, byte[] message, byte[] proof) {
      throw new UnsupportedOperationException();
    }

    @Override
    public Optional<byte[]> proofToHash(byte[] proof) {
      throw new UnsupportedOperationException();
    }
  }

  /** Accepts everything; only used to show the facade forwards and then latches. */
  private static class RecordingBls implements BlsVote.Backend {
    @Override
    public BigInteger secretKeyFromIetfKeygen(byte[] ikm) {
      return BigInteger.ONE;
    }

    @Override
    public byte[] publicKey(BigInteger secretKey) {
      return new byte[BlsVote.PUBLIC_KEY_SIZE];
    }

    @Override
    public byte[] signLeios(BigInteger secretKey, byte[] aug, byte[] message) {
      return new byte[BlsVote.SIGNATURE_SIZE];
    }

    @Override
    public boolean verifyLeios(byte[] publicKey, byte[] aug, byte[] message, byte[] signature) {
      return true;
    }

    @Override
    public byte[] signDemoVote(BigInteger secretKey, byte[] message) {
      return new byte[BlsVote.SIGNATURE_SIZE];
    }

    @Override
    public boolean verifyDemoVote(byte[] publicKey, byte[] message, byte[] signature) {
      return true;
    }

    @Override
    public byte[] possessionProof(BigInteger secretKey, BlsVote.PopDst dst) {
      return new byte[BlsVote.POSSESSION_PROOF_SIZE];
    }

    @Override
    public boolean verifyPossessionProof(byte[] publicKey, byte[] proof, BlsVote.PopDst dst) {
      return true;
    }

    @Override
    public boolean fastAggregateVerifyLeios(
        List<byte[]> publicKeys, byte[] eid, byte[] message, byte[] aggregateSignature) {
      return true;
    }

    @Override
    public byte[] hashSigs(List<byte[]> sigmaEids) {
      return new byte[32];
    }

    @Override
    public byte[][] genCertFa(List<byte[]> sigmaEids, List<byte[]> sigmaMs) {
      return new byte[][] {new byte[BlsVote.SIGNATURE_SIZE], new byte[BlsVote.SIGNATURE_SIZE]};
    }

    @Override
    public boolean verifyCertFa(
        List<byte[]> allPublicKeys,
        List<byte[]> nonPersistentKeys,
        List<byte[]> nonPersistentSigmaEids,
        byte[] eid,
        byte[] ebHash,
        byte[] sigmaTildeM) {
      return true;
    }

    @Override
    public byte[] makeLeiosPop(BigInteger secretKey, byte[] publicKey) {
      return new byte[2 * BlsVote.SIGNATURE_SIZE];
    }

    @Override
    public boolean verifyLeiosPop(byte[] publicKey, byte[] pop) {
      return true;
    }

    @Override
    public byte[] aggregateSignatures(List<byte[]> signatures) {
      return new byte[BlsVote.SIGNATURE_SIZE];
    }

    @Override
    public byte[] aggregatePublicKeys(List<byte[]> publicKeys) {
      return new byte[BlsVote.PUBLIC_KEY_SIZE];
    }
  }

  /** A second, distinct implementation class — the latch keys on the class, not the instance. */
  private static final class UnusableBls extends RecordingBls {}
}
