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
package com.zw3rk.bean.ledger.dijkstra;

import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqObject;
import com.zw3rk.bean.crypto.pq.PqSignatures;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The Dijkstra-side FN-DSA-512 Leios vote-list certificate: a CIP-0206 {@code
 * FN-DSA-512-VoteList} signature object whose body is the concatenation of the
 * signers' FN-DSA-512 signature objects in signer order — the same wire layout as
 * network-protocols' {@code PqVoteListCert} (the two codecs are cross-checked
 * byte-for-byte in the tests; the Dijkstra block body carries certificates, the
 * network layer carries the vote messages that feed them).
 *
 * <p>Gate: disabled networks refuse the vote-list object as not-enabled; enabled
 * networks refuse a classical BLS aggregate as legacy.
 */
public final class PqVoteListCertificate {

  /** One FN-DSA-512 signature object's total size (4-byte header + 666-byte body). */
  public static final int FN_SIG_OBJECT_SIZE = PqObject.HEADER_SIZE + 666;

  private PqVoteListCertificate() {}

  /** Wrap per-signer FN-DSA-512 signature objects (signer order) as a vote-list object. */
  public static byte[] encode(List<byte[]> fnSigObjects) {
    int total = 0;
    for (byte[] sigObj : fnSigObjects) {
      PqObject obj = PqObject.decodeAs(sigObj, PqObject.Kind.SIGNATURE);
      if (obj.alg() != PqAlgId.FN_DSA_512) {
        throw new IllegalArgumentException(
            "vote-list entry is " + obj.alg().displayName() + ", want FN-DSA-512");
      }
      total += sigObj.length;
    }
    byte[] body = new byte[total];
    int off = 0;
    for (byte[] sigObj : fnSigObjects) {
      System.arraycopy(sigObj, 0, body, off, sigObj.length);
      off += sigObj.length;
    }
    return PqObject.encode(PqAlgId.FN_DSA_512_VOTE_LIST, PqObject.Kind.SIGNATURE, body);
  }

  /** Split a vote-list object into its per-signer FN-DSA-512 signature objects. */
  public static List<byte[]> decodeSigs(byte[] certObj) {
    PqObject obj = PqObject.decodeAs(certObj, PqObject.Kind.SIGNATURE);
    if (obj.alg() != PqAlgId.FN_DSA_512_VOTE_LIST) {
      throw new IllegalArgumentException(
          "certificate is " + obj.alg().displayName() + ", want FN-DSA-512-VoteList");
    }
    byte[] body = obj.body();
    if (body.length % FN_SIG_OBJECT_SIZE != 0) {
      throw new IllegalArgumentException(
          "vote-list body is " + body.length + " bytes, not a multiple of "
              + FN_SIG_OBJECT_SIZE);
    }
    List<byte[]> sigs = new ArrayList<>(body.length / FN_SIG_OBJECT_SIZE);
    for (int off = 0; off < body.length; off += FN_SIG_OBJECT_SIZE) {
      byte[] sigObj = Arrays.copyOfRange(body, off, off + FN_SIG_OBJECT_SIZE);
      PqObject sig = PqObject.decodeAs(sigObj, PqObject.Kind.SIGNATURE);
      if (sig.alg() != PqAlgId.FN_DSA_512) {
        throw new IllegalArgumentException(
            "vote-list entry is " + sig.alg().displayName() + ", want FN-DSA-512");
      }
      sigs.add(sigObj);
    }
    return sigs;
  }

  /** Whether {@code certObj} is a well-formed FN-DSA-512 vote-list object. */
  public static boolean isVoteListObject(byte[] certObj) {
    try {
      return PqObject.decodeAs(certObj, PqObject.Kind.SIGNATURE).alg()
          == PqAlgId.FN_DSA_512_VOTE_LIST;
    } catch (RuntimeException malformed) {
      return false;
    }
  }

  /**
   * Verify every listed signature over {@code signedMessage} under the signers'
   * FN-DSA-512 public-key objects, in order.
   *
   * @return false when the counts differ or any signature does not verify
   * @throws IllegalArgumentException with the not-enabled reason when PQ is disabled
   *     and a vote-list object appears, or the legacy reason when PQ is enabled and
   *     the certificate signature is not a vote-list object
   */
  public static boolean verify(
      byte[] certObj, List<byte[]> signerPkObjects, byte[] signedMessage, PqConfig config) {
    if (!PqConfig.active(config)) {
      if (PqObject.isObject(certObj)) {
        throw new IllegalArgumentException(PqConfig.ERR_NOT_ENABLED.getMessage());
      }
      return false;
    }
    List<byte[]> sigs;
    try {
      sigs = decodeSigs(certObj);
    } catch (RuntimeException malformed) {
      throw new IllegalArgumentException(PqConfig.ERR_LEGACY_REJECTED.getMessage(), malformed);
    }
    if (sigs.size() != signerPkObjects.size()) {
      return false;
    }
    for (int i = 0; i < sigs.size(); i++) {
      boolean ok;
      try {
        ok = PqSignatures.verifyObject(signerPkObjects.get(i), signedMessage, sigs.get(i));
      } catch (RuntimeException malformed) {
        return false;
      }
      if (!ok) {
        return false;
      }
    }
    return true;
  }
}
