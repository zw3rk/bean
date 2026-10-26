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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;

/**
 * The <b>LeiosVotes</b> mini-protocol (CIP-0164 §7): a pull/credit-based stream diffusing committee
 * {@link LeiosVote}s. Votes are small, so the consumer simply keeps the producer supplied with
 * credit and the producer sends as they arrive. State machine mirrors {@link LeiosAnnounce}:
 *
 * <pre>
 *   StIdle --MsgRequestNext(n)--&gt; StBusy
 *   StBusy --MsgVote(vote)--&gt; StIdle          (repeatable while credit remains)
 *   StIdle --MsgDone--&gt; StDone
 * </pre>
 *
 * <p><b>PIN-AT-BUILD (pre-freeze):</b> wire tags + mux id are bean's working convention (round-trip
 * tested); re-pin against {@code ouroboros-network}.
 */
public sealed interface LeiosVotes {

  /** {@code [0, n]} — consumer grants credit for up to {@code n} votes. */
  record RequestNext(int credit) implements LeiosVotes {}

  /** {@code [1, vote]} — producer delivers one committee vote. */
  record Vote(LeiosVote vote) implements LeiosVotes {}

  /** {@code [2]} — consumer ends the stream. */
  record Done() implements LeiosVotes {}

  default byte[] encode() {
    CborWriter w = new CborWriter(this instanceof Vote m ? 2 + m.vote().encodedSizeHint() : 16);
    switch (this) {
      case RequestNext m -> w.writeArrayHeader(2).writeUInt(0).writeUInt(m.credit());
      case Vote m -> {
        w.writeArrayHeader(2).writeUInt(1);
        m.vote().encode(w);
      }
      case Done ignored -> w.writeArrayHeader(1).writeUInt(2);
    }
    return w.toByteArray();
  }

  static LeiosVotes decode(byte[] bytes) {
    return decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  static LeiosVotes decode(CborReader r) {
    long n = r.readArrayHeader();
    long tagRaw = r.readUInt();
    if (Long.compareUnsigned(tagRaw, 2L) > 0) {
      throw new ProtocolException("unexpected LeiosVotes tag " + Long.toUnsignedString(tagRaw));
    }
    int tag = (int) tagRaw;
    return switch (tag) {
      case 0 ->
          LeiosCbor.requireArity(
              n,
              2,
              "LeiosVotes",
              new RequestNext(LeiosCbor.readBoundedUInt(r, Integer.MAX_VALUE, "credit")));
      case 1 -> LeiosCbor.requireArity(n, 2, "LeiosVotes", new Vote(LeiosVote.decode(r)));
      case 2 -> LeiosCbor.requireArity(n, 1, "LeiosVotes", new Done());
      default -> throw new ProtocolException("unexpected LeiosVotes tag " + tag);
    };
  }
}
