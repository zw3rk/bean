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
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;

/**
 * The <b>LeiosAnnounce</b> mini-protocol (CIP-0164 §7): a pull/credit-based stream by which a
 * producer rapidly diffuses Endorser-Block announcements. State machine:
 *
 * <pre>
 *   StIdle (consumer agency) --MsgRequestNext(n)--&gt; StBusy (producer agency)
 *   StBusy --MsgBlockAnnouncement{slot, ebHash, height}--&gt; StIdle   (repeatable while credit remains)
 *   StIdle --MsgDone--&gt; StDone
 * </pre>
 *
 * The consumer feeds credit ({@code n}); the producer may send up to that many announcements
 * without a further round-trip (reactive-streams batching).
 *
 * <p><b>PIN-AT-BUILD (pre-freeze).</b> CIP-0164 does not freeze the Leios mini-protocols' wire
 * encodings or their mux ids; these tags are bean's working convention, exercised by round-trip
 * tests only. Re-pin against {@code ouroboros-network} when the Leios protocols are published.
 */
public sealed interface LeiosAnnounce {

  /** {@code [0, n]} — consumer grants credit for up to {@code n} announcements. */
  record RequestNext(int credit) implements LeiosAnnounce {}

  /** {@code [1, slot, eb_hash, height]} — producer announces an EB available for fetch. */
  record BlockAnnouncement(long slot, byte[] ebHash, long height) implements LeiosAnnounce {
    public BlockAnnouncement {
      ebHash = LeiosCbor.requireHash32(ebHash, "endorser_block_hash").clone();
    }

    /** WARNING: returns the internal array by reference; do not mutate. */
    @Override
    public byte[] ebHash() {
      return ebHash;
    }
  }

  /** {@code [2]} — consumer ends the stream. */
  record Done() implements LeiosAnnounce {}

  default byte[] encode() {
    CborWriter w = new CborWriter();
    switch (this) {
      case RequestNext m -> w.writeArrayHeader(2).writeUInt(0).writeUInt(m.credit());
      case BlockAnnouncement m ->
          w.writeArrayHeader(4)
              .writeUInt(1)
              .writeUInt(m.slot())
              .writeBytes(m.ebHash())
              .writeUInt(m.height());
      case Done ignored -> w.writeArrayHeader(1).writeUInt(2);
    }
    return w.toByteArray();
  }

  static LeiosAnnounce decode(byte[] bytes) {
    return decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  static LeiosAnnounce decode(CborReader r) {
    long n = r.readArrayHeader();
    long tagRaw = r.readUInt();
    if (Long.compareUnsigned(tagRaw, 2L) > 0) {
      throw new ProtocolException("unexpected LeiosAnnounce tag " + Long.toUnsignedString(tagRaw));
    }
    int tag = (int) tagRaw;
    return switch (tag) {
      case 0 ->
          LeiosCbor.requireArity(
              n,
              2,
              "LeiosAnnounce",
              new RequestNext(LeiosCbor.readBoundedUInt(r, Integer.MAX_VALUE, "credit")));
      case 1 ->
          LeiosCbor.requireArity(
              n,
              4,
              "LeiosAnnounce",
              new BlockAnnouncement(
                  r.readUInt(), CborSegments.bytes(r.readByteString()), r.readUInt()));
      case 2 -> LeiosCbor.requireArity(n, 1, "LeiosAnnounce", new Done());
      default -> throw new ProtocolException("unexpected LeiosAnnounce tag " + tag);
    };
  }
}
