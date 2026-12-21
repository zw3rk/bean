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
package com.zw3rk.bean.consensus.peras;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;

/**
 * A voter's proof of eligibility for a Peras round: upstream {@code PerasVoteEligibilityProof}
 * ({@code Peras/Vote/V1.hs}). Persistent committee members carry no proof — CBOR {@code [0]}.
 * Non-persistent members carry their VRF output, a 48-byte BLS12-381 MinSig signature ({@code
 * "VRF:PERAS/LEDGER:V0"} over the round/epoch-nonce hash; the VRF is BLS, never Ed25519-ECVRF) —
 * CBOR {@code [1, bstr48]}. Any other length/tag pair is refused.
 */
public sealed interface PerasVoteEligibilityProof
    permits PerasVoteEligibilityProof.Persistent, PerasVoteEligibilityProof.NonPersistent {

  /** Persistent committee membership: no eligibility proof. */
  record Persistent() implements PerasVoteEligibilityProof {}

  /**
   * Non-persistent committee membership via local sortition.
   *
   * @param vrfOutput the 48-byte BLS VRF output signature
   */
  record NonPersistent(byte[] vrfOutput) implements PerasVoteEligibilityProof {

    public NonPersistent {
      vrfOutput =
          PerasCbor.requireFixedBytes(vrfOutput, PerasCbor.BLS_SIG_LEN, "Peras VRF output");
    }

    @Override
    public byte[] vrfOutput() {
      return vrfOutput.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof NonPersistent that && Arrays.equals(vrfOutput, that.vrfOutput);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(vrfOutput);
    }
  }

  static Persistent persistent() {
    return new Persistent();
  }

  static NonPersistent nonPersistent(byte[] vrfOutput48) {
    return new NonPersistent(vrfOutput48);
  }

  default boolean isPersistent() {
    return this instanceof Persistent;
  }

  /** The VRF output of a non-persistent proof, or {@code null} for a persistent proof. */
  default byte[] vrfOutputOrNull() {
    return this instanceof NonPersistent proof ? proof.vrfOutput() : null;
  }

  static CborWriter writeProofTo(CborWriter w, PerasVoteEligibilityProof proof) {
    if (proof instanceof Persistent) {
      w.writeArrayHeader(1);
      w.writeUInt(0);
    } else if (proof instanceof NonPersistent nonPersistent) {
      w.writeArrayHeader(2);
      w.writeUInt(1);
      w.writeBytes(nonPersistent.vrfOutput());
    } else {
      throw new IllegalArgumentException("unknown PerasVoteEligibilityProof: " + proof);
    }
    return w;
  }

  static PerasVoteEligibilityProof readProofFrom(CborReader r) {
    long len = r.readArrayHeader();
    // Validate the length BEFORE reading the tag (upstream Word8 tag): an empty array []
    // must be refused without reading past it.
    if (len != 1 && len != 2) {
      throw new CborException(
          "PerasVoteEligibilityProof: invalid length/tag: (" + len + ", <none>)");
    }
    int tag = PerasCbor.readWord8(r, "PerasVoteEligibilityProof tag");
    if (!((len == 1 && tag == 0) || (len == 2 && tag == 1))) {
      throw new CborException(
          "PerasVoteEligibilityProof: invalid length/tag: (" + len + ", " + tag + ")");
    }
    if (len == 1 && tag == 0) {
      return new Persistent();
    }
    if (len == 2 && tag == 1) {
      return new NonPersistent(
          PerasCbor.readFixedBytes(r, PerasCbor.BLS_SIG_LEN, "Peras VRF output"));
    }
    throw new CborException(
        "PerasVoteEligibilityProof: invalid length/tag: (" + len + ", " + tag + ")");
  }
}
