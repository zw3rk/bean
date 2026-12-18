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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqObject;
import com.zw3rk.bean.crypto.pq.PqSignatures;

/**
 * The post-quantum gate over transaction vkey witnesses, mirroring gouroboros
 * {@code ledger/common/pq.go} ({@code ValidatePQWitnesses} / {@code
 * rejectPQWitnesses}). Decoding is context-free — a witness field is the classical
 * Ed25519 length or a well-formed CIP-0206 object — and this gate decides whether
 * the network accepts the form it carries:
 *
 * <ul>
 *   <li>PQ disabled (the default): a PQ object in either field is refused with the
 *       {@link PqConfig#ERR_NOT_ENABLED} reason; classical witnesses are untouched
 *       (their Ed25519 verification stays with {@link Witnessing#invalidVkeys}).
 *   <li>PQ enabled: every vkey witness must be a CIP-0206 signature scheme object
 *       pair verifying over the transaction id via {@link
 *       PqSignatures#verifyObject}; a classical 32/64-byte witness is refused with
 *       the {@link PqConfig#ERR_LEGACY_REJECTED} reason, a bootstrap witness is
 *       refused likewise, and a well-formed object whose signature does not verify
 *       is an invalid-witness refusal. Which signature scheme a role uses is
 *       tooling policy, so any signature scheme is accepted.
 * </ul>
 *
 * <p>The key hash a witness provides is {@code Blake2b-224(vkey bytes)} either way —
 * over the 32-byte Ed25519 key classically, over the full CIP-0206 object on a PQ
 * network (gouroboros {@code witnessKeyHashes}) — so {@link
 * Witnessing#presentKeyHashes} needs no PQ arm.
 */
public final class PqWitnessValidator {

  /** Raw ML-DSA-44 public key size (IOG profile witnesses; FIPS 204). */
  public static final int IOG_VKEY_SIZE = 1312;

  /** Raw ML-DSA-44 signature size (IOG profile witnesses; FIPS 204). */
  public static final int IOG_SIG_SIZE = 2420;

  /**
   * Whether the context-free transaction decoder accepts raw ML-DSA-44 witness sizes. Armed
   * once by the node's boot when the IOG profile is selected (next to the PQ header dispatch
   * arming); off in every other process, where {@code ConwayTx} decode keeps its classical +
   * CIP-0206 shape exactly. Decoding stays context-free in the reference's sense — the arm
   * only widens the accepted field sizes on an IOG-profile network; acceptance (signature
   * verification) remains {@link #validate}'s gate.
   */
  private static volatile boolean iogDecodeArmed;

  /** Arm/disarm raw ML-DSA-44 witness sizes in {@code ConwayTx} decode; set once by boot. */
  public static void armIogDecode(boolean armed) {
    iogDecodeArmed = armed;
  }

  /** Whether {@code ConwayTx} decode currently accepts raw ML-DSA-44 witness sizes. */
  public static boolean iogDecodeArmed() {
    return iogDecodeArmed;
  }

  private PqWitnessValidator() {}

  /** The key hash a vkey witness provides: Blake2b-224 over the vkey bytes as carried. */
  public static byte[] keyHash(byte[] vkey) {
    return Blake2b.hash224(vkey);
  }

  /**
   * Refuse any PQ object among the witness set's vkey fields. Called on the classical
   * path so a PQ witness on a classical network fails as not-enabled rather than as
   * an opaque bad Ed25519 signature.
   *
   * @throws ValidationException carrying the {@link PqConfig#ERR_NOT_ENABLED} reason
   */
  public static void rejectPqObjects(WitnessSet witnessSet) {
    if (witnessSet == null) {
      return;
    }
    for (WitnessSet.VkeyWitness witness : witnessSet.vkeyWitnesses()) {
      rejectIfPqObject(witness);
    }
  }

  /**
   * Single-witness form of {@link #rejectPqObjects(WitnessSet)}, so the classical
   * {@link Witnessing#invalidVkeys} path can reject PQ objects in the same single pass
   * over {@code witnessSet.vkeyWitnesses()}.
   */
  static void rejectIfPqObject(WitnessSet.VkeyWitness witness) {
    if (PqObject.isObject(witness.vkey()) || PqObject.isObject(witness.signature())) {
      throw new ValidationException(
          "post-quantum vkey witness rejected: not enabled on this network: "
              + PqConfig.ERR_NOT_ENABLED.getMessage());
    }
  }

  /**
   * The full witness gate for {@code txId} under {@code config} (null reads as
   * disabled). When PQ is disabled this is {@link #rejectPqObjects} only — classical
   * signature verification is {@link Witnessing#invalidVkeys}' job, unchanged.
   *
   * @throws ValidationException on a gate violation or a non-verifying PQ witness
   */
  public static void validate(byte[] txId, WitnessSet witnessSet, PqConfig config) {
    if (witnessSet == null || !PqConfig.active(config)) {
      rejectPqObjects(witnessSet);
      return;
    }
    if (config.isIog()) {
      validateIog(txId, witnessSet);
      return;
    }
    if (witnessSet.bootstrapWitnessesPresent() && !witnessSet.bootstrapWitnesses().isEmpty()) {
      throw new ValidationException(
          "bootstrap witness rejected: post-quantum cryptography is enabled: "
              + PqConfig.ERR_LEGACY_REJECTED.getMessage());
    }
    for (WitnessSet.VkeyWitness witness : witnessSet.vkeyWitnesses()) {
      if (!PqSignatures.isSignaturePublicKeyObject(witness.vkey())
          || !PqSignatures.isSignatureObject(witness.signature())) {
        throw new ValidationException(
            "vkey witness is not a post-quantum object: "
                + PqConfig.ERR_LEGACY_REJECTED.getMessage());
      }
      boolean ok;
      try {
        ok = PqSignatures.verifyObject(witness.vkey(), txId, witness.signature());
      } catch (PqObject.MalformedObjectException malformed) {
        throw new ValidationException("invalid post-quantum vkey witness: " + malformed.getMessage());
      }
      if (!ok) {
        throw new ValidationException("invalid vkey signature: post-quantum signature verification failed");
      }
    }
  }

  /**
   * The IOG-profile witness gate: every vkey witness must be a raw ML-DSA-44 pair (1,312-byte
   * public key, 2,420-byte signature, no CIP-0206 framing) verifying over the transaction id.
   * The key hash a witness provides stays {@code Blake2b-224(rawVkey)} — {@link #keyHash} over
   * the bytes as carried — so {@code Witnessing.presentKeyHashes} needs no IOG arm. Classical
   * 32/64-byte Ed25519 witnesses and CIP-0206 objects are both refused as legacy on this
   * profile, and a bootstrap witness is refused likewise.
   */
  private static void validateIog(byte[] txId, WitnessSet witnessSet) {
    if (witnessSet.bootstrapWitnessesPresent() && !witnessSet.bootstrapWitnesses().isEmpty()) {
      throw new ValidationException(
          "bootstrap witness rejected: post-quantum cryptography is enabled: "
              + PqConfig.ERR_LEGACY_REJECTED.getMessage());
    }
    for (WitnessSet.VkeyWitness witness : witnessSet.vkeyWitnesses()) {
      if (PqObject.isObject(witness.vkey()) || PqObject.isObject(witness.signature())) {
        throw new ValidationException(
            "vkey witness is a CIP-0206 object; the IOG profile carries raw ML-DSA-44 "
                + "witnesses: " + PqConfig.ERR_LEGACY_REJECTED.getMessage());
      }
      if (witness.vkey().length != IOG_VKEY_SIZE || witness.signature().length != IOG_SIG_SIZE) {
        throw new ValidationException(
            "vkey witness is not a raw ML-DSA-44 witness (1312-byte key, 2420-byte signature): "
                + PqConfig.ERR_LEGACY_REJECTED.getMessage());
      }
      boolean ok = PqSignatures.verify(PqAlgId.ML_DSA_44, witness.vkey(), txId, witness.signature());
      if (!ok) {
        throw new ValidationException("invalid vkey signature: post-quantum signature verification failed");
      }
    }
  }
}
