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

/** Credit-windowed Leios vote diffusion messages. */
public sealed interface LeiosVotes {

  record RequestNext(int credit) implements LeiosVotes {
    public RequestNext {
      LeiosCbor.requireCredit(credit, "credit");
    }
  }

  record Vote(LeiosVote vote) implements LeiosVotes {}

  record Done() implements LeiosVotes {}

  default byte[] encode() {
    CborWriter w = new CborWriter();
    switch (this) {
      case RequestNext request -> w.writeArrayHeader(2).writeUInt(0).writeUInt(request.credit());
      case Vote vote -> {
        w.writeArrayHeader(2).writeUInt(1);
        vote.vote().encode(w);
      }
      case Done ignored -> w.writeArrayHeader(1).writeUInt(2);
    }
    return w.toByteArray();
  }

  static LeiosVotes decode(byte[] bytes) {
    return decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  static LeiosVotes decode(CborReader r) {
    long arity = r.readArrayHeader();
    long tag = r.readUInt();
    return switch ((int) tag) {
      case 0 -> {
        LeiosCbor.requireArity(arity, 2, "MsgLeiosVotesRequestNext");
        yield new RequestNext(Math.toIntExact(r.readUInt()));
      }
      case 1 -> {
        LeiosCbor.requireArity(arity, 2, "MsgLeiosVote");
        yield new Vote(LeiosVote.decode(r));
      }
      case 2 -> {
        LeiosCbor.requireArity(arity, 1, "MsgDone");
        yield new Done();
      }
      default -> throw new ProtocolException("unexpected LeiosVotes tag " + tag);
    };
  }
}
