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
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.crypto.pq.LavVrf;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqSignatures;
import com.zw3rk.bean.crypto.pq.PqSum6Kes;
import com.zw3rk.bean.ledger.conway.PqGenesis;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Header validation behind {@code PqConfig.active()} (gouroboros {@code
 * consensus/validate.go}, {@code ledger/verify_opcert.go} / {@code
 * pq_opcert_reuse_test.go}): PQ headers verify under LaV + Sum6KES (plain and
 * hashed compact) + PQ OpCert; classical headers are refused while PQ is on and
 * PQ headers are refused while PQ is off; the reuse form introduces or reuses
 * certificates exactly as the network setting demands.
 */
final class PqHeaderValidatorTest {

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

  /** One PQ key set, built once and shared: cold (ML-DSA-44), VRF (LaV), KES (per variant). */
  private static final class Fixture {
    final PqConfig config;
    final byte[] coldPkObj;
    final byte[] coldSeed;
    final byte[] hotVkey;
    final byte[] ocertSigObj;
    final byte[] vrfPkObj;
    final byte[] vrfOutput;
    final byte[] vrfProofObj;
    final byte[] kesSigObj;
    final PqSum6Kes.Variant variant;

    Fixture(PqSum6Kes.Variant variant, PqAlgId kesAlg, boolean reuse) {
      this.variant = variant;
      this.config = new PqConfig(true, seed32((byte) 0x51), kesAlg, reuse);
      this.coldSeed = seed32((byte) 0x11);
      this.coldPkObj = PqSignatures.publicKeyObject(PqAlgId.ML_DSA_44, coldSeed);
      PqSum6Kes kes = PqSum6Kes.keyGen(variant, seed32((byte) 0x22));
      this.hotVkey = kes.publicKey();
      this.ocertSigObj =
          PqSignatures.signObject(
              PqAlgId.ML_DSA_44,
              coldSeed,
              PqHeaderValidator.opCertSignable(hotVkey, 0, KES_PERIOD));
      LavVrf.Params params = config.lavParams();
      byte[] vrfSeed = seed32((byte) 0x33);
      this.vrfPkObj = params.publicKeyObject(vrfSeed);
      LavVrf.ProveResult proved =
          params.proveWithSeed(
              vrfSeed, LeaderElection.vrfInput(SLOT, EPOCH_NONCE), seed32((byte) 0x44));
      this.vrfOutput = proved.output();
      this.vrfProofObj = proved.proofObject();
      this.kesSigObj = kes.signObject(0, SIGNABLE_BODY);
    }

    PqHeaderValidator.Input classic() {
      return new PqHeaderValidator.Input(
          SLOT,
          coldPkObj,
          hotVkey,
          0,
          KES_PERIOD,
          ocertSigObj,
          kesSigObj,
          SIGNABLE_BODY,
          vrfPkObj,
          vrfOutput,
          vrfProofObj,
          EPOCH_NONCE,
          SLOTS_PER_KES_PERIOD,
          62,
          Ratio.of(1, 2),
          Ratio.ONE,
          null,
          false,
          null,
          null);
    }

    PqHeaderValidator.Input reuse(boolean introduced, PqHeaderValidator.IntroducedOpCertLookup lookup) {
      byte[] poolHash = Blake2b.hash224(coldPkObj);
      return new PqHeaderValidator.Input(
          SLOT,
          poolHash,
          hotVkey,
          0,
          KES_PERIOD,
          introduced ? ocertSigObj : null,
          kesSigObj,
          SIGNABLE_BODY,
          vrfPkObj,
          vrfOutput,
          vrfProofObj,
          EPOCH_NONCE,
          SLOTS_PER_KES_PERIOD,
          62,
          Ratio.of(1, 2),
          Ratio.ONE,
          null,
          true,
          introduced ? coldPkObj : null,
          lookup);
    }
  }

  private static final Fixture PLAIN =
      new Fixture(PqSum6Kes.Variant.PLAIN, PqAlgId.SUM6_KES_FN_DSA_512, false);
  private static final Fixture HASHED =
      new Fixture(
          PqSum6Kes.Variant.HASHED_COMPACT,
          PqAlgId.HASHED_COMPACT_SUM6_KES_FN_DSA_512,
          false);
  private static final Fixture REUSE =
      new Fixture(PqSum6Kes.Variant.PLAIN, PqAlgId.SUM6_KES_FN_DSA_512, true);

  /** Copy {@code in} replacing the non-null components (null keeps the original). */
  private static PqHeaderValidator.Input with(
      PqHeaderValidator.Input in,
      byte[] issuer,
      byte[] sigma,
      byte[] kesSig,
      byte[] vrfKey,
      byte[] vrfOutput,
      byte[] vrfProof,
      byte[] registered) {
    return new PqHeaderValidator.Input(
        in.slot(),
        issuer != null ? issuer : in.issuerVkey(),
        in.hotVkey(),
        in.ocertCounter(),
        in.ocertKesPeriod(),
        sigma != null ? sigma : in.ocertSignature(),
        kesSig != null ? kesSig : in.kesSignature(),
        in.signableBody(),
        vrfKey != null ? vrfKey : in.vrfKey(),
        vrfOutput != null ? vrfOutput : in.vrfOutput(),
        vrfProof != null ? vrfProof : in.vrfProof(),
        in.epochNonce(),
        in.slotsPerKesPeriod(),
        in.maxKesEvolutions(),
        in.sigma(),
        in.activeSlotCoeff(),
        registered != null ? registered : in.registeredVrfKeyHash(),
        in.opCertCompact(),
        in.coldVkey(),
        in.lookupIntroducedOpCert());
  }

  @Test
  void plainSum6KesHeaderVerifies() {
    PqHeaderValidator.Result r =
        PqHeaderValidator.check(PLAIN.classic(), PLAIN.config);
    assertTrue(r.accepted(), r.detail());
  }

  @Test
  void hashedCompactSum6KesHeaderVerifies() {
    PqHeaderValidator.Result r =
        PqHeaderValidator.check(HASHED.classic(), HASHED.config);
    assertTrue(r.accepted(), r.detail());
  }

  @Test
  void registeredVrfKeyHashMatchesTheLaVKeyObject() {
    PqHeaderValidator.Input in =
        with(PLAIN.classic(), null, null, null, null, null, null, Blake2b.hash256(PLAIN.vrfPkObj));
    assertTrue(PqHeaderValidator.check(in, PLAIN.config).accepted());
    PqHeaderValidator.Input wrong =
        with(PLAIN.classic(), null, null, null, null, null, null, Blake2b.hash256(seed32((byte) 0x77)));
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.VRF_KEY_WRONG_VRF_KEY),
        PqHeaderValidator.check(wrong, PLAIN.config).refusal());
  }

  @Test
  void tamperedKesSignatureFails() {
    byte[] badKes = PLAIN.kesSigObj.clone();
    badKes[badKes.length - 1] ^= 1;
    PqHeaderValidator.Input in = with(PLAIN.classic(), null, null, badKes, null, null, null, null);
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.INVALID_KES_SIGNATURE_OCERT),
        PqHeaderValidator.check(in, PLAIN.config).refusal());
  }

  @Test
  void tamperedOpCertSignatureFails() {
    byte[] badSig = PLAIN.ocertSigObj.clone();
    badSig[badSig.length - 1] ^= 1;
    PqHeaderValidator.Input in = with(PLAIN.classic(), null, badSig, null, null, null, null, null);
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.INVALID_SIGNATURE_OCERT),
        PqHeaderValidator.check(in, PLAIN.config).refusal());
  }

  @Test
  void wrongKesAlgorithmIsLegacyRejected() {
    // A plain-variant KES signature on a hashed-compact network.
    PqHeaderValidator.Input in = with(HASHED.classic(), null, null, PLAIN.kesSigObj, null, null, null, null);
    PqHeaderValidator.Result r = PqHeaderValidator.check(in, HASHED.config);
    assertEquals(Optional.of(PqHeaderValidator.Refusal.PQ_LEGACY_REJECTED), r.refusal());
    assertTrue(r.detail().contains("HashedCompactSum6KES"), r.detail());
  }

  @Test
  void tamperedVrfProofFails() {
    byte[] badProof = PLAIN.vrfProofObj.clone();
    badProof[badProof.length - 1] ^= 1;
    PqHeaderValidator.Input in = with(PLAIN.classic(), null, null, null, null, null, badProof, null);
    PqHeaderValidator.Result r = PqHeaderValidator.check(in, PLAIN.config);
    assertEquals(Optional.of(PqHeaderValidator.Refusal.VRF_KEY_BAD_PROOF), r.refusal());
  }

  @Test
  void classicalHeaderIsLegacyRejectedWhilePqOn() {
    PqHeaderValidator.Input in =
        new PqHeaderValidator.Input(
            SLOT,
            seed32((byte) 0x21),
            PLAIN.hotVkey,
            0,
            KES_PERIOD,
            new byte[64],
            new byte[448],
            SIGNABLE_BODY,
            seed32((byte) 0x22),
            new byte[64],
            new byte[80],
            EPOCH_NONCE,
            SLOTS_PER_KES_PERIOD,
            62,
            Ratio.of(1, 2),
            Ratio.ONE,
            null,
            false,
            null,
            null);
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.PQ_LEGACY_REJECTED),
        PqHeaderValidator.check(in, PLAIN.config).refusal());
  }

  @Test
  void pqHeaderIsNotEnabledWhilePqOff() {
    PqHeaderValidator.Result r =
        PqHeaderValidator.check(PLAIN.classic(), PqConfig.disabled());
    assertEquals(Optional.of(PqHeaderValidator.Refusal.PQ_NOT_ENABLED), r.refusal());
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.PQ_NOT_ENABLED),
        PqHeaderValidator.check(PLAIN.classic(), null).refusal());
  }

  @Test
  void classicalHeaderVerifiesWhilePqOff() {
    byte[] coldSeed = seed32((byte) 0x31);
    byte[] coldPk = Ed25519.derivePublicKey(coldSeed);
    Sum6Kes.SignKey kes = Sum6Kes.genKey(seed32((byte) 0x32));
    byte[] hot = Sum6Kes.verificationKey(kes);
    OperationalCert cert = OperationalCert.issue(coldSeed, hot, 0, KES_PERIOD);
    byte[] kesSig = Sum6Kes.sign(kes, 0, SIGNABLE_BODY);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(seed32((byte) 0x33));
    byte[] input = LeaderElection.vrfInput(SLOT, EPOCH_NONCE);
    byte[] proof = Vrf.prove(vrf.secretKey(), input);
    byte[] output = Vrf.verify(vrf.verificationKey(), input, proof).orElseThrow();
    PqHeaderValidator.Input in =
        new PqHeaderValidator.Input(
            SLOT,
            coldPk,
            hot,
            0,
            KES_PERIOD,
            cert.coldSignature(),
            kesSig,
            SIGNABLE_BODY,
            vrf.verificationKey(),
            output,
            proof,
            EPOCH_NONCE,
            SLOTS_PER_KES_PERIOD,
            62,
            Ratio.of(1, 2),
            Ratio.ONE,
            null,
            false,
            null,
            null);
    assertTrue(PqHeaderValidator.check(in, PqConfig.disabled()).accepted());
    // The same classical header on a PQ network is legacy-rejected at the OpCert.
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.PQ_LEGACY_REJECTED),
        PqHeaderValidator.check(in, PLAIN.config).refusal());
  }

  @Test
  void reuseIntroductionVerifiesAndMarksIntroduced() {
    PqHeaderValidator.Result r =
        PqHeaderValidator.check(REUSE.reuse(true, null), REUSE.config);
    assertTrue(r.accepted(), r.detail());
    assertTrue(r.reuseIntroduced());
  }

  @Test
  void reuseEmptyAuthNeedsAncestorLookup() {
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.PQ_OPCERT_REUSE_NO_ANCESTOR),
        PqHeaderValidator.check(REUSE.reuse(false, null), REUSE.config).refusal());
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.PQ_OPCERT_REUSE_NO_ANCESTOR),
        PqHeaderValidator.check(REUSE.reuse(false, (pool, hot, c, p) -> false), REUSE.config)
            .refusal());
    boolean[] asked = {false};
    PqHeaderValidator.Result r =
        PqHeaderValidator.check(
            REUSE.reuse(
                false,
                (pool, hot, counter, period) -> {
                  asked[0] =
                      Arrays.equals(pool, Blake2b.hash224(REUSE.coldPkObj))
                          && Arrays.equals(hot, REUSE.hotVkey)
                          && counter == 0
                          && period == KES_PERIOD;
                  return true;
                }),
            REUSE.config);
    assertTrue(r.accepted(), r.detail());
    assertFalse(r.reuseIntroduced());
    assertTrue(asked[0], "the lookup is asked about exactly this certificate");
  }

  @Test
  void reuseIntroductionWithWrongPoolHashFails() {
    PqHeaderValidator.Input in = REUSE.reuse(true, null);
    PqHeaderValidator.Input wrongPool =
        new PqHeaderValidator.Input(
            in.slot(),
            Blake2b.hash224(seed32((byte) 0x66)),
            in.hotVkey(),
            in.ocertCounter(),
            in.ocertKesPeriod(),
            in.ocertSignature(),
            in.kesSignature(),
            in.signableBody(),
            in.vrfKey(),
            in.vrfOutput(),
            in.vrfProof(),
            in.epochNonce(),
            in.slotsPerKesPeriod(),
            in.maxKesEvolutions(),
            in.sigma(),
            in.activeSlotCoeff(),
            null,
            true,
            in.coldVkey(),
            null);
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.INVALID_SIGNATURE_OCERT),
        PqHeaderValidator.check(wrongPool, REUSE.config).refusal());
  }

  @Test
  void formMismatchIsRefusedBothWays() {
    // Classic header on a reuse network.
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.PQ_OPCERT_REUSE_FORM),
        PqHeaderValidator.check(REUSE.classic(), REUSE.config).refusal());
    // Reuse header on a classic-PQ network.
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.PQ_OPCERT_REUSE_FORM),
        PqHeaderValidator.check(REUSE.reuse(true, null), PLAIN.config).refusal());
  }

  @Test
  void genesisGateConfigDrivesValidation() {
    String seedHex = "51".repeat(32);
    PqConfig fromGenesis =
        PqGenesis.parseConfig(
            "{\"pqCrypto\":{\"enabled\":true,\"vrfParamsSeed\":\"" + seedHex + "\"}}");
    assertTrue(fromGenesis.active());
    assertTrue(PqHeaderValidator.check(PLAIN.classic(), fromGenesis).accepted());
    // Same header, genesis without the gate: refused as not-enabled.
    PqConfig classical = PqGenesis.parseConfig("{\"activeSlotsCoeff\":0.05}");
    assertFalse(classical.active());
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.PQ_NOT_ENABLED),
        PqHeaderValidator.check(PLAIN.classic(), classical).refusal());
  }

  @Test
  void kesWindowIsEnforcedBeforeSignatures() {
    PqHeaderValidator.Input stale =
        new PqHeaderValidator.Input(
            SLOT + 100_000,
            PLAIN.coldPkObj,
            PLAIN.hotVkey,
            0,
            KES_PERIOD,
            PLAIN.ocertSigObj,
            PLAIN.kesSigObj,
            SIGNABLE_BODY,
            PLAIN.vrfPkObj,
            PLAIN.vrfOutput,
            PLAIN.vrfProofObj,
            EPOCH_NONCE,
            SLOTS_PER_KES_PERIOD,
            62,
            Ratio.of(1, 2),
            Ratio.ONE,
            null,
            false,
            null,
            null);
    assertEquals(
        Optional.of(PqHeaderValidator.Refusal.KES_AFTER_END_OCERT),
        PqHeaderValidator.check(stale, PLAIN.config).refusal());
  }
}
