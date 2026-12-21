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
import java.util.Objects;

/**
 * The identifier of a Peras vote (upstream {@code PerasVoteId} in {@code Peras/Types.hs}): the
 * pair {@code (roundNo, seatIndex)}, CBOR-encoded as the 2-element array {@code [roundNo,
 * seatIndex::Word16]} ({@code encodeListLen 2 <> toCBOR class}). This is the object-id type of
 * the PerasVote ObjectDiffusion protocol (N2N 17); {@code PerasRoundNo} is the id type of the
 * PerasCert protocol (N2N 16).
 *
 * @param roundNo the election (round) identifier
 * @param seatIndex the voter's committee seat ({@code Word16})
 */
public record PerasVoteId(PerasRoundNo roundNo, int seatIndex) implements Comparable<PerasVoteId> {

  public PerasVoteId {
    Objects.requireNonNull(roundNo, "roundNo");
    if (seatIndex < 0 || seatIndex > 0xFFFF) {
      throw new IllegalArgumentException("Peras seat index out of Word16 range: " + seatIndex);
    }
  }

  /** The id of {@code vote}. */
  public static PerasVoteId of(PerasVote vote) {
    Objects.requireNonNull(vote, "vote");
    return new PerasVoteId(vote.roundNo(), vote.seatIndex());
  }

  @Override
  public int compareTo(PerasVoteId other) {
    int byRound = roundNo.compareTo(other.roundNo);
    return byRound != 0 ? byRound : Integer.compare(seatIndex, other.seatIndex);
  }

  public CborWriter writeTo(CborWriter w) {
    w.writeArrayHeader(2);
    roundNo.writeTo(w);
    return w.writeUInt(seatIndex);
  }

  public static PerasVoteId readFrom(CborReader r) {
    PerasCbor.requireArray(r, 2, "PerasVoteId");
    PerasRoundNo roundNo = PerasRoundNo.readFrom(r);
    int seatIndex = PerasCbor.readWord16(r, "PerasVoteId seatIndex");
    return new PerasVoteId(roundNo, seatIndex);
  }

  public byte[] encode() {
    return writeTo(new CborWriter(16)).toByteArray();
  }

  public static PerasVoteId decode(byte[] encoded) {
    CborReader r = PerasCbor.reader(encoded);
    PerasVoteId id = readFrom(r);
    PerasCbor.requireExhausted(r, "PerasVoteId");
    return id;
  }
}
