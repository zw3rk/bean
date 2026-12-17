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
package com.zw3rk.bean.network.protocols.leios;

import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqObject;
import com.zw3rk.bean.crypto.pq.PqSignatures;

/**
 * FN-DSA-512 Leios votes behind the {@link PqConfig} gate, mirroring gouroboros {@code
 * ledger/common/leios.go} ({@code ValidateLeiosSignature}) and the prototype-vote
 * binding in {@code protocol/leiosnotify}: a PQ vote signature is a CIP-0206
 * FN-DSA-512 signature object over the announcing ranking block hash's raw 32 bytes.
 * The 48-byte BLS form remains the classical shape.
 *
 * <p>Shape checks are context-free (decode-time); the gate is here: with PQ disabled
 * a PQ vote signature is refused as not-enabled, and with PQ enabled only FN-DSA-512
 * vote objects verify — a classical BLS-shaped signature is refused as legacy.
 */
public final class PqLeiosVotes {

  /** The classical Leios BLS signature size. */
  public static final int BLS_SIGNATURE_SIZE = 48;

  private PqLeiosVotes() {}

  /** Whether {@code sig} is a CIP-0206 signature object (any signature scheme). */
  public static boolean isPqVoteSignature(byte[] sig) {
    return PqSignatures.isSignatureObject(sig);
  }

  /**
   * The context-free signature shape: 48-byte BLS, or a CIP-0206 signature object.
   *
   * @throws IllegalArgumentException on any other shape
   */
  public static void validateSignatureShape(String name, byte[] sig) {
    if (PqSignatures.isSignatureObject(sig)) {
      return;
    }
    if (sig.length != BLS_SIGNATURE_SIZE) {
      throw new IllegalArgumentException(
          name + " must be " + BLS_SIGNATURE_SIZE + " bytes (BLS signature), got " + sig.length);
    }
  }

  /**
   * Verify an FN-DSA-512 prototype vote: {@code sigObj} must verify under {@code
   * voterPkObj} over {@code rbHash} (the announcing RB header hash, raw bytes).
   *
   * @return false for a well-formed object pair whose signature does not verify
   * @throws IllegalArgumentException with the not-enabled reason when PQ is disabled
   *     and a PQ object appears, or the legacy reason when PQ is enabled and the vote
   *     is not an FN-DSA-512 object pair
   */
  public static boolean verifyVote(
      byte[] voterPkObj, byte[] rbHash, byte[] sigObj, PqConfig config) {
    if (!PqConfig.active(config)) {
      if (PqObject.isObject(sigObj) || PqObject.isObject(voterPkObj)) {
        throw new IllegalArgumentException(PqConfig.ERR_NOT_ENABLED.getMessage());
      }
      return false; // classical BLS votes verify on the BLS path, not here
    }
    PqObject pk;
    PqObject sig;
    try {
      pk = PqObject.decodeAs(voterPkObj, PqObject.Kind.PUBLIC_KEY);
      sig = PqObject.decodeAs(sigObj, PqObject.Kind.SIGNATURE);
    } catch (PqObject.MalformedObjectException malformed) {
      throw new IllegalArgumentException(PqConfig.ERR_LEGACY_REJECTED.getMessage(), malformed);
    }
    if (pk.alg() != PqAlgId.FN_DSA_512 || sig.alg() != PqAlgId.FN_DSA_512) {
      throw new IllegalArgumentException(PqConfig.ERR_LEGACY_REJECTED.getMessage());
    }
    return PqSignatures.verifyObject(voterPkObj, rbHash, sigObj);
  }
}
