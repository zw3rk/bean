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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.crypto.pq.IogMlDsaSum6Kes;
import com.zw3rk.bean.crypto.pq.PaddedVrf;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqObject;
import com.zw3rk.bean.crypto.pq.PqSignatures;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.Arrays;
import java.util.Optional;

/**
 * Block-header validation for the IOG pq-kes profile, mirroring {@code
 * dkaidalov/cardano-ledger} ({@code 783c92ef} Praos {@code HeaderOCert}, {@code d2ddf248}
 * {@code HashedCompactSum6KES(ML-DSA-44)} + {@code PaddedVRF}, {@code bf34e894} compile-time
 * ML-DSA-44 DSIGN) check-for-check over explicit header fields. The Dingo-profile {@link
 * PqHeaderValidator} and the classical {@link HeaderValidator} are untouched; {@code
 * PqHeaderPipeline} dispatches here only while {@code pqConfig.profile()} is IOG.
 *
 * <ul>
 *   <li>profile gate: a null/disabled config refuses {@code PQ_NOT_ENABLED}; a Dingo config
 *       refuses {@code PQ_LEGACY_REJECTED} (this validator judges IOG headers only);
 *   <li>issuer: the header carries the 28-byte Blake2b-224 hash of the raw ML-DSA-44 cold key.
 *       An introduction header additionally carries the cold key and its raw ML-DSA-44
 *       signature over the OpCert signable bytes ({@code hotVk ‖ counter BE64 ‖ period BE64});
 *       the carried key must hash to the issuer hash. A reuse header (no cold auth) is accepted
 *       only when the caller's ancestor lookup confirms an ancestor introduced exactly this
 *       certificate;
 *   <li>KES: {@link IogMlDsaSum6Kes#verify} over the header body at the evolved period —
 *       a raw 3,924-byte signature, never a CIP-0206 object;
 *   <li>VRF: the classical Praos proof under {@link PaddedVrf} with the config's padding
 *       (the proof verifies and its padding is all zero), leadership judged on the 64-byte
 *       output by the same rule as every other profile. Classical shapes in the PQ fields
 *       (Ed25519-size cold/KES values, CIP-0206 objects) are refused, never reinterpreted.
 * </ul>
 */
public final class IogPqHeaderValidator {

  private IogPqHeaderValidator() {}

  /** The raw ML-DSA-44 cold-key size. */
  public static final int COLD_VKEY_SIZE = 1312;
  /** The raw ML-DSA-44 signature size (cold OpCert signature). */
  public static final int COLD_SIG_SIZE = 2420;
  /** The issuer key-hash size (Blake2b-224). */
  public static final int ISSUER_HASH_SIZE = 28;

  /** Answers whether an ancestor on this chain introduced exactly this certificate. */
  @FunctionalInterface
  public interface IntroducedOpCertLookup {
    boolean introduced(byte[] issuerHash, byte[] hotVkey, long counter, long kesPeriod);
  }

  /**
   * The header fields under judgment, raw as carried. {@code signableBody} is the exact byte
   * string the KES signature covers (the canonical IOG header-body encoding). {@code coldVkey}
   * and {@code ocertSignature} are present only on an introduction header.
   */
  public record Input(
      long slot,
      byte[] issuerHash,
      byte[] hotVkey,
      long ocertCounter,
      long ocertKesPeriod,
      byte[] ocertSignature,
      byte[] coldVkey,
      byte[] kesSignature,
      byte[] signableBody,
      byte[] vrfKey,
      byte[] vrfOutput,
      byte[] vrfProof,
      byte[] epochNonce,
      long slotsPerKesPeriod,
      int maxKesEvolutions,
      Ratio sigma,
      Ratio activeSlotCoeff,
      byte[] registeredVrfKeyHash,
      IntroducedOpCertLookup lookupIntroducedOpCert) {}

  /** The check outcome: accepted (empty refusal), plus whether the header introduced its cert. */
  public record Result(Optional<PqHeaderValidator.Refusal> refusal, String detail, boolean reuseIntroduced) {
    public boolean accepted() {
      return refusal.isEmpty();
    }

    static Result accept(boolean reuseIntroduced) {
      return new Result(Optional.empty(), "", reuseIntroduced);
    }

    static Result reject(PqHeaderValidator.Refusal refusal, String detail) {
      return new Result(Optional.of(refusal), detail, false);
    }
  }

  /**
   * Check one IOG header under {@code pqConfig}. The first failing check names the refusal, in
   * the same order as {@link PqHeaderValidator}: profile gate, KES window, OpCert, KES
   * signature, VRF registration, VRF proof, leadership.
   */
  public static Result check(Input in, PqConfig pqConfig) {
    if (!PqConfig.active(pqConfig)) {
      return Result.reject(
          PqHeaderValidator.Refusal.PQ_NOT_ENABLED, PqConfig.ERR_NOT_ENABLED.getMessage());
    }
    if (!pqConfig.isIog()) {
      return Result.reject(
          PqHeaderValidator.Refusal.PQ_LEGACY_REJECTED,
          "IogPqHeaderValidator judges IOG-profile headers only; this config's profile is "
              + pqConfig.profile().cliName());
    }
    if (in.slotsPerKesPeriod() <= 0 || in.maxKesEvolutions() <= 0) {
      return Result.reject(
          PqHeaderValidator.Refusal.BAD_KES_PARAMETERS,
          "non-positive slotsPerKesPeriod or maxKesEvolutions");
    }
    if (in.issuerHash() == null || in.issuerHash().length != ISSUER_HASH_SIZE) {
      return Result.reject(
          PqHeaderValidator.Refusal.MALFORMED,
          "issuer hash must be 28 bytes, got "
              + (in.issuerHash() == null ? "null" : in.issuerHash().length));
    }
    OperationalCert ocertShape;
    try {
      ocertShape =
          new OperationalCert(
              in.hotVkey(),
              in.ocertCounter(),
              in.ocertKesPeriod(),
              in.ocertSignature() == null ? new byte[0] : in.ocertSignature());
    } catch (IllegalArgumentException malformed) {
      return Result.reject(PqHeaderValidator.Refusal.MALFORMED, malformed.getMessage());
    }
    long blockKesPeriod = Math.floorDiv(in.slot(), in.slotsPerKesPeriod());
    int maxEvolutions =
        Math.min(in.maxKesEvolutions(), (int) IogMlDsaSum6Kes.maxPeriod());
    if (!ocertShape.withinWindow(blockKesPeriod, maxEvolutions)) {
      return blockKesPeriod < in.ocertKesPeriod()
          ? Result.reject(
              PqHeaderValidator.Refusal.KES_BEFORE_START_OCERT,
              "ocert start " + in.ocertKesPeriod() + ", block period " + blockKesPeriod)
          : Result.reject(
              PqHeaderValidator.Refusal.KES_AFTER_END_OCERT,
              "ocert start "
                  + in.ocertKesPeriod()
                  + ", block period "
                  + blockKesPeriod
                  + ", maxEvolutions "
                  + maxEvolutions);
    }

    // Operational certificate: introduction (cold auth present) or ancestor reuse.
    boolean reuseIntroduced = false;
    if (in.coldVkey() != null) {
      if (in.coldVkey().length != COLD_VKEY_SIZE) {
        return Result.reject(
            PqHeaderValidator.Refusal.INVALID_SIGNATURE_OCERT,
            "cold key must be a raw 1312-byte ML-DSA-44 key, got " + in.coldVkey().length);
      }
      if (in.ocertSignature() == null || in.ocertSignature().length != COLD_SIG_SIZE) {
        return Result.reject(
            PqHeaderValidator.Refusal.INVALID_SIGNATURE_OCERT,
            "cold OpCert signature must be a raw 2420-byte ML-DSA-44 signature");
      }
      if (!Arrays.equals(Blake2b.hash224(in.coldVkey()), in.issuerHash())) {
        return Result.reject(
            PqHeaderValidator.Refusal.INVALID_SIGNATURE_OCERT,
            "issuer hash does not match Blake2b-224 of the cold key");
      }
      if (PqObject.isObject(in.coldVkey()) || PqObject.isObject(in.ocertSignature())) {
        return Result.reject(
            PqHeaderValidator.Refusal.PQ_LEGACY_REJECTED,
            "OpCert cold key/signature is a CIP-0206 object; the IOG profile carries raw "
                + "ML-DSA-44: " + PqConfig.ERR_LEGACY_REJECTED.getMessage());
      }
      boolean ok =
          PqSignatures.verify(
              PqAlgId.ML_DSA_44,
              in.coldVkey(),
              PqHeaderValidator.opCertSignable(
                  in.hotVkey(), in.ocertCounter(), in.ocertKesPeriod()),
              in.ocertSignature());
      if (!ok) {
        return Result.reject(
            PqHeaderValidator.Refusal.INVALID_SIGNATURE_OCERT,
            "OpCert signature verification failed");
      }
      reuseIntroduced = true;
    } else {
      if (in.ocertSignature() != null) {
        return Result.reject(
            PqHeaderValidator.Refusal.MALFORMED,
            "reuse header carries a cold signature without a cold key");
      }
      IntroducedOpCertLookup lookup = in.lookupIntroducedOpCert();
      if (lookup == null
          || !lookup.introduced(
              in.issuerHash(), in.hotVkey(), in.ocertCounter(), in.ocertKesPeriod())) {
        return Result.reject(
            PqHeaderValidator.Refusal.PQ_OPCERT_REUSE_NO_ANCESTOR,
            "no ancestor introduced this operational certificate");
      }
    }

    // KES signature over the header body, at the evolved period.
    long keyPeriodLong = blockKesPeriod - in.ocertKesPeriod();
    if (keyPeriodLong < 0 || keyPeriodLong >= IogMlDsaSum6Kes.maxPeriod()) {
      return Result.reject(
          PqHeaderValidator.Refusal.INVALID_KES_SIGNATURE_OCERT,
          "KES period out of range: " + keyPeriodLong);
    }
    if (in.kesSignature() == null
        || in.kesSignature().length != IogMlDsaSum6Kes.SIGNATURE_SIZE) {
      return Result.reject(
          PqHeaderValidator.Refusal.INVALID_KES_SIGNATURE_OCERT,
          "KES signature must be 3924 raw bytes (HashedCompactSum6KES ML-DSA-44)");
    }
    if (!IogMlDsaSum6Kes.verify(
        in.hotVkey(), keyPeriodLong, in.signableBody(), in.kesSignature())) {
      return Result.reject(
          PqHeaderValidator.Refusal.INVALID_KES_SIGNATURE_OCERT,
          "KES signature verification failed at slot " + in.slot());
    }

    // VRF key registration (the pool's registered key hash), before the proof.
    if (in.vrfKey() == null || in.vrfKey().length != Vrf.PUBLIC_KEY_SIZE) {
      return Result.reject(
          PqHeaderValidator.Refusal.VRF_KEY_BAD_PROOF,
          "VRF key must be a raw 32-byte classical Praos key");
    }
    if (in.registeredVrfKeyHash() != null
        && !Arrays.equals(Blake2b.hash256(in.vrfKey()), in.registeredVrfKeyHash())) {
      return Result.reject(
          PqHeaderValidator.Refusal.VRF_KEY_WRONG_VRF_KEY, "header VRF key is not the registered one");
    }
    if (in.vrfOutput() == null || in.vrfOutput().length != Vrf.OUTPUT_SIZE) {
      return Result.reject(
          PqHeaderValidator.Refusal.VRF_KEY_BAD_PROOF,
          "invalid VRF output size: expected " + Vrf.OUTPUT_SIZE);
    }

    // Padded classical Praos VRF proof + leadership.
    byte[] vrfInput = LeaderElection.vrfInput(in.slot(), in.epochNonce());
    Optional<byte[]> output =
        PaddedVrf.verify(
            in.vrfKey(), vrfInput, in.vrfProof(), pqConfig.vrfPaddingBytes());
    if (output.isEmpty() || !Arrays.equals(output.get(), in.vrfOutput())) {
      return Result.reject(
          PqHeaderValidator.Refusal.VRF_KEY_BAD_PROOF,
          output.isPresent()
              ? "VRF output does not match the header"
              : "VRF proof invalid (padding, length or classical proof) at slot " + in.slot());
    }
    boolean led =
        LeaderElection.isLeader(
            LeaderElection.leaderValue(in.vrfOutput()), in.sigma(), in.activeSlotCoeff());
    if (!led) {
      return Result.reject(
          PqHeaderValidator.Refusal.VRF_LEADER_VALUE_TOO_BIG,
          "VRF output does not satisfy leader eligibility");
    }
    return Result.accept(reuseIntroduced);
  }
}
