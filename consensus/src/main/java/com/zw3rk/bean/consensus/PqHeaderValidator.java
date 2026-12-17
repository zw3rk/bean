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
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.crypto.pq.LavVrf;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqObject;
import com.zw3rk.bean.crypto.pq.PqSignatures;
import com.zw3rk.bean.crypto.pq.PqSum6Kes;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.Arrays;
import java.util.Optional;

/**
 * Block-header validation behind the post-quantum gate, mirroring gouroboros {@code
 * consensus/validate.go} and {@code ledger/verify_opcert.go} branch-for-branch over
 * explicit header fields (the classical {@link HeaderValidator} over {@code
 * PraosHeaderCodec.Header} is untouched and remains the classical network's path):
 *
 * <ul>
 *   <li>PQ disabled (null or not enabled): classical Ed25519 cold key / Sum6KES /
 *       ECVRF only. A CIP-0206 object in any cryptographic field is refused {@link
 *       PqConfig#ERR_NOT_ENABLED}.
 *   <li>PQ enabled: the cold key and OpCert signature are CIP-0206 signature objects
 *       verified by {@link PqSignatures#verifyObject} over the OpCert signable bytes;
 *       the KES signature is a {@link PqSum6Kes} object of the network's {@code
 *       kesAlgorithm()} (plain or hashed compact) verified over the header body; the
 *       VRF key is a LaV-128-FS object verified by {@link LavVrf} under {@code
 *       pqConfig.lavParams()} over the CPraos input, with leadership judged on the
 *       128-byte output by the same {@code Blake2b-256("L"‖output)} rule. Classical
 *       Ed25519/KES/ECVRF values are refused {@link PqConfig#ERR_LEGACY_REJECTED}.
 *   <li>OpCert reuse form ({@code pqConfig.opCertReuseActive()}): the issuer position
 *       carries the pool key hash. An introduction header carries {@code [coldVkey,
 *       sig]} and is checked like a classic certificate against that hash; an
 *       empty-auth header is accepted only when the caller's ancestor lookup confirms
 *       an ancestor on this chain introduced exactly this certificate. A header whose
 *       form does not match the network's reuse setting is refused.
 * </ul>
 */
public final class PqHeaderValidator {

  private PqHeaderValidator() {}

  /** Why a header was refused; {@code PQ_*} arms name the gate violations. */
  public enum Refusal {
    MALFORMED,
    BAD_KES_PARAMETERS,
    KES_BEFORE_START_OCERT,
    KES_AFTER_END_OCERT,
    INVALID_SIGNATURE_OCERT,
    INVALID_KES_SIGNATURE_OCERT,
    VRF_KEY_WRONG_VRF_KEY,
    VRF_KEY_BAD_PROOF,
    VRF_LEADER_VALUE_TOO_BIG,
    PQ_NOT_ENABLED,
    PQ_LEGACY_REJECTED,
    PQ_OPCERT_REUSE_FORM,
    PQ_OPCERT_REUSE_NO_ANCESTOR
  }

  /** The check outcome: accepted (empty refusal), plus whether a reuse header introduced its certificate. */
  public record Result(Optional<Refusal> refusal, String detail, boolean reuseIntroduced) {
    public boolean accepted() {
      return refusal.isEmpty();
    }

    static Result accept(boolean reuseIntroduced) {
      return new Result(Optional.empty(), "", reuseIntroduced);
    }

    static Result reject(Refusal refusal, String detail) {
      return new Result(Optional.of(refusal), detail, false);
    }
  }

  /** Answers whether an ancestor on this chain introduced exactly this certificate. */
  @FunctionalInterface
  public interface IntroducedOpCertLookup {
    boolean introduced(byte[] poolKeyHash, byte[] hotVkey, long counter, long kesPeriod);
  }

  /**
   * The header fields under judgment. {@code signableBody} is the exact byte string
   * the KES signature covers (the canonical body encoding, as {@link HeaderValidator}
   * hands it to the classical verifier). In the reuse form {@code issuerVkey} carries
   * the 28-byte pool key hash and {@code coldVkey}/{@code ocertSignature} are present
   * only on an introduction header.
   */
  public record Input(
      long slot,
      byte[] issuerVkey,
      byte[] hotVkey,
      long ocertCounter,
      long ocertKesPeriod,
      byte[] ocertSignature,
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
      boolean opCertCompact,
      byte[] coldVkey,
      IntroducedOpCertLookup lookupIntroducedOpCert) {}

  /** The OpCert signable bytes: hot key ‖ counter BE64 ‖ KES period BE64 (OCertSignable). */
  public static byte[] opCertSignable(byte[] hotVkey, long counter, long kesPeriod) {
    return new OperationalCert(hotVkey, counter, kesPeriod, new byte[0]).signableBytes();
  }

  /**
   * Check one header under {@code pqConfig} (null reads as disabled). The first
   * failing check names the refusal, in the reference's order: KES window, OpCert,
   * KES signature, VRF registration, VRF proof, leadership.
   */
  public static Result check(Input in, PqConfig pqConfig) {
    boolean pqActive = PqConfig.active(pqConfig);
    if (in.slotsPerKesPeriod() <= 0 || in.maxKesEvolutions() <= 0) {
      return Result.reject(Refusal.BAD_KES_PARAMETERS, "non-positive slotsPerKesPeriod or maxKesEvolutions");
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
      return Result.reject(Refusal.MALFORMED, malformed.getMessage());
    }
    long blockKesPeriod = Math.floorDiv(in.slot(), in.slotsPerKesPeriod());
    int maxEvolutions = Math.min(in.maxKesEvolutions(), Sum6Kes.PERIODS);
    if (!ocertShape.withinWindow(blockKesPeriod, maxEvolutions)) {
      return blockKesPeriod < in.ocertKesPeriod()
          ? Result.reject(
              Refusal.KES_BEFORE_START_OCERT,
              "ocert start " + in.ocertKesPeriod() + ", block period " + blockKesPeriod)
          : Result.reject(
              Refusal.KES_AFTER_END_OCERT,
              "ocert start "
                  + in.ocertKesPeriod()
                  + ", block period "
                  + blockKesPeriod
                  + ", maxEvolutions "
                  + maxEvolutions);
    }

    // Operational certificate (cold-key authorization), gated on the reuse form first.
    if (in.opCertCompact() != PqConfig.opCertReuseActive(pqConfig)) {
      return Result.reject(
          Refusal.PQ_OPCERT_REUSE_FORM,
          "operational certificate form does not match the network's reuse setting: header compact="
              + in.opCertCompact()
              + ", network reuse="
              + PqConfig.opCertReuseActive(pqConfig));
    }
    boolean reuseIntroduced = false;
    if (in.opCertCompact()) {
      if (in.coldVkey() == null) {
        IntroducedOpCertLookup lookup = in.lookupIntroducedOpCert();
        if (lookup == null
            || !lookup.introduced(
                in.issuerVkey(), in.hotVkey(), in.ocertCounter(), in.ocertKesPeriod())) {
          return Result.reject(
              Refusal.PQ_OPCERT_REUSE_NO_ANCESTOR,
              "no ancestor introduced this operational certificate");
        }
      } else {
        if (!Arrays.equals(Blake2b.hash224(in.coldVkey()), in.issuerVkey())) {
          return Result.reject(
              Refusal.INVALID_SIGNATURE_OCERT, "pool key hash does not match the cold key hash");
        }
        Result sig = verifyPqOpCertSignature(in, in.coldVkey());
        if (sig != null) {
          return sig;
        }
        reuseIntroduced = true;
      }
    } else if (pqActive) {
      Result sig = verifyPqOpCertSignature(in, in.issuerVkey());
      if (sig != null) {
        return sig;
      }
    } else {
      if (PqObject.isObject(in.issuerVkey()) || PqObject.isObject(in.ocertSignature())) {
        return Result.reject(Refusal.PQ_NOT_ENABLED, PqConfig.ERR_NOT_ENABLED.getMessage());
      }
      if (!ocertShape.verify(in.issuerVkey())) {
        return Result.reject(
            Refusal.INVALID_SIGNATURE_OCERT, "cold key did not authorize the hot key");
      }
    }

    // KES signature over the header body, at the evolved period.
    int keyPeriod = Math.toIntExact(blockKesPeriod - in.ocertKesPeriod());
    if (pqActive) {
      PqObject kesObj;
      try {
        kesObj = PqObject.decodeAs(in.kesSignature(), PqObject.Kind.SIGNATURE);
      } catch (RuntimeException malformed) {
        return Result.reject(Refusal.PQ_LEGACY_REJECTED, PqConfig.ERR_LEGACY_REJECTED.getMessage());
      }
      if (kesObj.alg() != pqConfig.kesAlgorithm()) {
        return Result.reject(
            Refusal.PQ_LEGACY_REJECTED,
            "KES signature is not a " + pqConfig.kesAlgorithm().displayName() + " object: "
                + PqConfig.ERR_LEGACY_REJECTED.getMessage());
      }
      boolean kesOk;
      try {
        kesOk =
            PqSum6Kes.verifyObject(in.hotVkey(), keyPeriod, in.signableBody(), in.kesSignature());
      } catch (RuntimeException malformed) {
        return Result.reject(Refusal.INVALID_KES_SIGNATURE_OCERT, malformed.getMessage());
      }
      if (!kesOk) {
        return Result.reject(
            Refusal.INVALID_KES_SIGNATURE_OCERT, "KES signature verification failed at slot " + in.slot());
      }
    } else {
      if (PqObject.isObject(in.kesSignature())) {
        return Result.reject(Refusal.PQ_NOT_ENABLED, PqConfig.ERR_NOT_ENABLED.getMessage());
      }
      if (!Sum6Kes.verify(in.hotVkey(), keyPeriod, in.signableBody(), in.kesSignature())) {
        return Result.reject(
            Refusal.INVALID_KES_SIGNATURE_OCERT, "KES signature verification failed at slot " + in.slot());
      }
    }

    // VRF key registration (the pool's registered key hash), before the proof.
    if (in.registeredVrfKeyHash() != null
        && !Arrays.equals(Blake2b.hash256(in.vrfKey()), in.registeredVrfKeyHash())) {
      return Result.reject(
          Refusal.VRF_KEY_WRONG_VRF_KEY, "header VRF key is not the registered one");
    }

    // VRF certificate + leadership.
    byte[] vrfInput = LeaderElection.vrfInput(in.slot(), in.epochNonce());
    if (pqActive) {
      PqObject keyObj;
      try {
        keyObj = PqObject.decodeAs(in.vrfKey(), PqObject.Kind.PUBLIC_KEY);
      } catch (RuntimeException malformed) {
        return Result.reject(Refusal.PQ_LEGACY_REJECTED, PqConfig.ERR_LEGACY_REJECTED.getMessage());
      }
      if (keyObj.alg() != PqAlgId.LAV_128_FS) {
        return Result.reject(
            Refusal.PQ_LEGACY_REJECTED,
            "VRF key is not a LaV object: " + PqConfig.ERR_LEGACY_REJECTED.getMessage());
      }
      if (in.vrfOutput().length != LavVrf.OUTPUT_SIZE) {
        return Result.reject(
            Refusal.VRF_KEY_BAD_PROOF,
            "invalid VRF output size: expected " + LavVrf.OUTPUT_SIZE + ", got "
                + in.vrfOutput().length);
      }
      boolean vrfOk;
      try {
        vrfOk =
            pqConfig.lavParams().verifyObject(in.vrfKey(), vrfInput, in.vrfOutput(), in.vrfProof());
      } catch (RuntimeException malformed) {
        return Result.reject(Refusal.VRF_KEY_BAD_PROOF, malformed.getMessage());
      }
      if (!vrfOk) {
        return Result.reject(
            Refusal.VRF_KEY_BAD_PROOF, "VRF proof verification returned false at slot " + in.slot());
      }
    } else {
      if (PqObject.isObject(in.vrfKey())
          || PqObject.isObject(in.vrfProof())
          || in.vrfOutput().length == LavVrf.OUTPUT_SIZE) {
        return Result.reject(Refusal.PQ_NOT_ENABLED, PqConfig.ERR_NOT_ENABLED.getMessage());
      }
      Optional<byte[]> output = Vrf.verify(in.vrfKey(), vrfInput, in.vrfProof());
      if (output.isEmpty() || !Arrays.equals(output.get(), in.vrfOutput())) {
        return Result.reject(
            Refusal.VRF_KEY_BAD_PROOF,
            output.isPresent() ? "VRF output does not match the header" : "VRF proof invalid");
      }
    }
    boolean led =
        LeaderElection.isLeader(
            LeaderElection.leaderValue(in.vrfOutput()), in.sigma(), in.activeSlotCoeff());
    if (!led) {
      return Result.reject(
          Refusal.VRF_LEADER_VALUE_TOO_BIG, "VRF output does not satisfy leader eligibility");
    }
    return Result.accept(reuseIntroduced);
  }

  /** Null when the PQ cold signature verifies; otherwise the refusal to return. */
  private static Result verifyPqOpCertSignature(Input in, byte[] coldVkey) {
    if (!PqSignatures.isSignaturePublicKeyObject(coldVkey)
        || !PqSignatures.isSignatureObject(in.ocertSignature())) {
      return Result.reject(
          Refusal.PQ_LEGACY_REJECTED,
          "OpCert cold key is not a post-quantum object: "
              + PqConfig.ERR_LEGACY_REJECTED.getMessage());
    }
    boolean ok;
    try {
      ok =
          PqSignatures.verifyObject(
              coldVkey,
              opCertSignable(in.hotVkey(), in.ocertCounter(), in.ocertKesPeriod()),
              in.ocertSignature());
    } catch (RuntimeException malformed) {
      return Result.reject(Refusal.INVALID_SIGNATURE_OCERT, malformed.getMessage());
    }
    return ok
        ? null
        : Result.reject(Refusal.INVALID_SIGNATURE_OCERT, "OpCert signature verification failed");
  }
}
