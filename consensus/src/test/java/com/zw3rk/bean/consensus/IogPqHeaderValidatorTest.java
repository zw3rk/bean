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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.crypto.pq.IogMlDsaSum6Kes;
import com.zw3rk.bean.crypto.pq.PaddedVrf;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqSignatures;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * IOG-profile header validation ({@code 783c92ef} {@code HeaderOCert} + {@code
 * HashedCompactSum6KES(ML-DSA-44)} + {@code PaddedVRF}): introduction and reuse acceptance,
 * ancestor-gated reuse (including the rollback-past-introduction refusal), bad cold/KES/VRF
 * refusals, and profile gating against the Dingo and disabled configs.
 */
final class IogPqHeaderValidatorTest {

  private static final long SLOT = 10_000;
  private static final long SLOTS_PER_KES_PERIOD = 1_000;
  private static final long KES_PERIOD = SLOT / SLOTS_PER_KES_PERIOD; // 10
  private static final byte[] SIGNABLE_BODY = new byte[128];
  private static final byte[] EPOCH_NONCE = new byte[32];

  static {
    Arrays.fill(SIGNABLE_BODY, (byte) 0x5a);
    EPOCH_NONCE[0] = 3;
  }

  private static byte[] seed32(byte fill) {
    byte[] seed = new byte[32];
    Arrays.fill(seed, fill);
    return seed;
  }

  /** One IOG key set: raw ML-DSA-44 cold, classical VRF, HashedCompactSum6KES(ML-DSA-44). */
  private static final class Fixture {
    final PqConfig config;
    final byte[] coldSeed = seed32((byte) 0x11);
    final byte[] coldPkRaw;
    final byte[] issuerHash;
    final byte[] hotVkey;
    final byte[] ocertSigRaw;
    final byte[] vrfPk;
    final byte[] vrfOutput;
    final byte[] vrfProofPadded;
    final byte[] kesSigRaw;

    Fixture(int vrfPaddingBytes) {
      this.config = PqConfig.iogEnabled(seed32((byte) 0x51), vrfPaddingBytes);
      this.coldPkRaw = PqSignatures.publicKey(PqAlgId.ML_DSA_44, coldSeed);
      this.issuerHash = Blake2b.hash224(coldPkRaw);
      IogMlDsaSum6Kes kes = IogMlDsaSum6Kes.keyGen(seed32((byte) 0x22));
      this.hotVkey = kes.publicKey();
      this.ocertSigRaw =
          PqSignatures.sign(
              PqAlgId.ML_DSA_44,
              coldSeed,
              PqHeaderValidator.opCertSignable(hotVkey, 0, KES_PERIOD));
      Vrf.KeyPair vrf = Vrf.keypairFromSeed(seed32((byte) 0x33));
      this.vrfPk = vrf.verificationKey();
      PaddedVrf.Result proved =
          PaddedVrf.prove(
              vrf.secretKey(), LeaderElection.vrfInput(SLOT, EPOCH_NONCE), vrfPaddingBytes);
      this.vrfOutput = proved.output();
      this.vrfProofPadded = proved.proof();
      this.kesSigRaw = kes.sign(0, SIGNABLE_BODY);
    }

    IogPqHeaderValidator.Input intro() {
      return input(issuerHash, ocertSigRaw, coldPkRaw, kesSigRaw, vrfProofPadded, (a, b, c, d) -> false);
    }

    IogPqHeaderValidator.Input reuse(IogPqHeaderValidator.IntroducedOpCertLookup lookup) {
      return input(issuerHash, null, null, kesSigRaw, vrfProofPadded, lookup);
    }

    IogPqHeaderValidator.Input input(
        byte[] issuer,
        byte[] ocertSig,
        byte[] cold,
        byte[] kesSig,
        byte[] vrfProof,
        IogPqHeaderValidator.IntroducedOpCertLookup lookup) {
      return new IogPqHeaderValidator.Input(
          SLOT,
          issuer,
          hotVkey,
          0,
          KES_PERIOD,
          ocertSig,
          cold,
          kesSig,
          SIGNABLE_BODY,
          vrfPk,
          vrfOutput,
          vrfProof,
          EPOCH_NONCE,
          SLOTS_PER_KES_PERIOD,
          62,
          Ratio.of(1, 2),
          Ratio.ONE,
          Blake2b.hash256(vrfPk),
          lookup);
    }
  }

  @Test
  void introductionAcceptedAtZeroAnd6000Padding() {
    for (int padding : new int[] {0, 6000}) {
      Fixture f = new Fixture(padding);
      IogPqHeaderValidator.Result result = IogPqHeaderValidator.check(f.intro(), f.config);
      assertTrue(result.accepted(), "padding " + padding + ": " + result.detail());
      assertTrue(result.reuseIntroduced());
      if (padding == 6000) {
        assertEquals(6080, f.vrfProofPadded.length);
      }
    }
  }

  @Test
  void reuseAcceptedOnlyWithAncestor() {
    Fixture f = new Fixture(0);
    IogPqHeaderValidator.Result ok =
        IogPqHeaderValidator.check(
            f.reuse(
                (issuer, hot, counter, period) ->
                    Arrays.equals(issuer, f.issuerHash) && Arrays.equals(hot, f.hotVkey)),
            f.config);
    assertTrue(ok.accepted(), ok.detail());
    assertFalse(ok.reuseIntroduced());

    // Rollback past the introduction: the ancestor lookup no longer confirms the certificate.
    IogPqHeaderValidator.Result rolledBack =
        IogPqHeaderValidator.check(f.reuse((a, b, c, d) -> false), f.config);
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.PQ_OPCERT_REUSE_NO_ANCESTOR), rolledBack.refusal());

    IogPqHeaderValidator.Result noLookup =
        IogPqHeaderValidator.check(f.reuse(null), f.config);
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.PQ_OPCERT_REUSE_NO_ANCESTOR), noLookup.refusal());
  }

  @Test
  void badColdSignatureAndIssuerMismatchRefused() {
    Fixture f = new Fixture(0);
    byte[] badSig = f.ocertSigRaw.clone();
    badSig[0] ^= 1;
    IogPqHeaderValidator.Result bad =
        IogPqHeaderValidator.check(
            f.input(f.issuerHash, badSig, f.coldPkRaw, f.kesSigRaw, f.vrfProofPadded, (a, b, c, d) -> false),
            f.config);
    assertEquals(Optional.of(PqHeaderValidator.Refusal.INVALID_SIGNATURE_OCERT), bad.refusal());

    IogPqHeaderValidator.Result mismatch =
        IogPqHeaderValidator.check(
            f.input(
                Blake2b.hash224(seed32((byte) 0x77)),
                f.ocertSigRaw,
                f.coldPkRaw,
                f.kesSigRaw,
                f.vrfProofPadded,
                (a, b, c, d) -> false),
            f.config);
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.INVALID_SIGNATURE_OCERT), mismatch.refusal());
  }

  @Test
  void badKesAndClassicalKesSizesRefused() {
    Fixture f = new Fixture(0);
    byte[] badKes = f.kesSigRaw.clone();
    badKes[badKes.length - 1] ^= 1;
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.INVALID_KES_SIGNATURE_OCERT),
        IogPqHeaderValidator.check(
                f.input(f.issuerHash, f.ocertSigRaw, f.coldPkRaw, badKes, f.vrfProofPadded, (a, b, c, d) -> false),
                f.config)
            .refusal());
    // A classical 64-byte Ed25519-era KES signature shape is refused, never reinterpreted.
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.INVALID_KES_SIGNATURE_OCERT),
        IogPqHeaderValidator.check(
                f.input(f.issuerHash, f.ocertSigRaw, f.coldPkRaw, new byte[64], f.vrfProofPadded, (a, b, c, d) -> false),
                f.config)
            .refusal());
  }

  @Test
  void corruptVrfPaddingRefused() {
    Fixture f = new Fixture(6000);
    byte[] corrupt = f.vrfProofPadded.clone();
    corrupt[corrupt.length - 1] = 0x01;
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.VRF_KEY_BAD_PROOF),
        IogPqHeaderValidator.check(
                f.input(f.issuerHash, f.ocertSigRaw, f.coldPkRaw, f.kesSigRaw, corrupt, (a, b, c, d) -> false),
                f.config)
            .refusal());
    // A proof padded for a different padding than the config's is refused too.
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.VRF_KEY_BAD_PROOF),
        IogPqHeaderValidator.check(
                f.input(f.issuerHash, f.ocertSigRaw, f.coldPkRaw, f.kesSigRaw, Arrays.copyOf(corrupt, 6080), (a, b, c, d) -> false),
                PqConfig.iogEnabled(seed32((byte) 0x51), 0))
            .refusal());
  }

  @Test
  void profileGateRefusesDingoAndDisabledConfigs() {
    Fixture f = new Fixture(0);
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.PQ_LEGACY_REJECTED),
        IogPqHeaderValidator.check(
                f.intro(), new PqConfig(true, seed32((byte) 0x51), null, true))
            .refusal());
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.PQ_NOT_ENABLED),
        IogPqHeaderValidator.check(f.intro(), PqConfig.disabled()).refusal());
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.PQ_NOT_ENABLED),
        IogPqHeaderValidator.check(f.intro(), null).refusal());
  }

  @Test
  void nonLeaderRefused() {
    Fixture f = new Fixture(0);
    IogPqHeaderValidator.Input in =
        new IogPqHeaderValidator.Input(
            SLOT,
            f.issuerHash,
            f.hotVkey,
            0,
            KES_PERIOD,
            f.ocertSigRaw,
            f.coldPkRaw,
            f.kesSigRaw,
            SIGNABLE_BODY,
            f.vrfPk,
            f.vrfOutput,
            f.vrfProofPadded,
            EPOCH_NONCE,
            SLOTS_PER_KES_PERIOD,
            62,
            Ratio.ZERO,
            Ratio.of(1, 20),
            Blake2b.hash256(f.vrfPk),
            (a, b, c, d) -> false);
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.VRF_LEADER_VALUE_TOO_BIG),
        IogPqHeaderValidator.check(in, f.config).refusal());
  }
}
