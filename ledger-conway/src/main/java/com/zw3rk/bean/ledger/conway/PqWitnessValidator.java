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
}
