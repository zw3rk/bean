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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.Objects;

/**
 * A Peras vote: upstream {@code PerasVote} ({@code Peras/Vote/V1.hs}), the 5-element CBOR array
 * {@code [roundNo, boostedBlock, seatIndex, eligibilityProof, signature]}. The signature is a
 * 48-byte BLS12-381 MinSig signature (cardano-base's fixed POP DST, {@code
 * "VOTE:PERAS/LEDGER:V0"} prefix), and {@code seatIndex} is a {@code Word16}.
 *
 * @param roundNo the election (round) identifier
 * @param boostedBlock the block being voted for
 * @param seatIndex the voter's committee seat ({@code Word16})
 * @param eligibilityProof persistent (no proof) or non-persistent (48-byte BLS VRF output)
 * @param signature the 48-byte BLS vote signature
 */
public record PerasVote(
    PerasRoundNo roundNo,
    PerasBoostedBlock boostedBlock,
    int seatIndex,
    PerasVoteEligibilityProof eligibilityProof,
    byte[] signature) {

  public PerasVote {
    Objects.requireNonNull(roundNo, "roundNo");
    Objects.requireNonNull(boostedBlock, "boostedBlock");
    Objects.requireNonNull(eligibilityProof, "eligibilityProof");
    if (seatIndex < 0 || seatIndex > 0xFFFF) {
      throw new IllegalArgumentException("Peras seat index out of Word16 range: " + seatIndex);
    }
    signature = PerasCbor.requireFixedBytes(signature, PerasCbor.BLS_SIG_LEN, "Peras vote signature");
  }

  @Override
  public byte[] signature() {
    return signature.clone();
  }

  public CborWriter writeTo(CborWriter w) {
    w.writeArrayHeader(5);
    roundNo.writeTo(w);
    boostedBlock.writeTo(w);
    w.writeUInt(seatIndex);
    PerasVoteEligibilityProof.writeProofTo(w, eligibilityProof);
    w.writeBytes(signature);
    return w;
  }

  public static PerasVote readFrom(CborReader r) {
    PerasCbor.requireArray(r, 5, "PerasVote");
    PerasRoundNo roundNo = PerasRoundNo.readFrom(r);
    PerasBoostedBlock boostedBlock = PerasBoostedBlock.readFrom(r);
    int seatIndex = PerasCbor.readWord16(r, "PerasVote seatIndex");
    PerasVoteEligibilityProof proof = PerasVoteEligibilityProof.readProofFrom(r);
    byte[] signature =
        PerasCbor.readFixedBytes(r, PerasCbor.BLS_SIG_LEN, "Peras vote signature");
    return new PerasVote(roundNo, boostedBlock, seatIndex, proof, signature);
  }

  public byte[] encode() {
    return writeTo(new CborWriter(128)).toByteArray();
  }

  public static PerasVote decode(byte[] encoded) {
    CborReader r = PerasCbor.reader(encoded);
    PerasVote vote = readFrom(r);
    PerasCbor.requireExhausted(r, "PerasVote");
    return vote;
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof PerasVote that
        && roundNo.equals(that.roundNo)
        && boostedBlock.equals(that.boostedBlock)
        && seatIndex == that.seatIndex
        && eligibilityProof.equals(that.eligibilityProof)
        && Arrays.equals(signature, that.signature);
  }

  @Override
  public int hashCode() {
    int result = Objects.hash(roundNo, boostedBlock, seatIndex, eligibilityProof);
    return 31 * result + Arrays.hashCode(signature);
  }
}
