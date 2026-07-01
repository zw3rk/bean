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
import java.lang.foreign.ValueLayout;
import java.util.Arrays;

/**
 * LeiosAnnounce mini-protocol messages. Tags are bean's pinned working convention until upstream
 * assigns a frozen wire codec.
 */
public sealed interface LeiosAnnounce {

  record RequestNext(int credit) implements LeiosAnnounce {
    public RequestNext {
      LeiosCbor.requireCredit(credit, "credit");
    }
  }

  record BlockAnnouncement(long slot, byte[] ebHash, long blockHeight) implements LeiosAnnounce {
    public BlockAnnouncement {
      if (slot < 0 || blockHeight < 0) {
        throw new IllegalArgumentException("slot and blockHeight must be non-negative");
      }
      ebHash = LeiosCbor.requireHash32(ebHash, "ebHash");
    }

    @Override
    public byte[] ebHash() {
      return ebHash.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof BlockAnnouncement that
          && slot == that.slot
          && blockHeight == that.blockHeight
          && Arrays.equals(ebHash, that.ebHash);
    }

    @Override
    public int hashCode() {
      int h = Long.hashCode(slot);
      h = 31 * h + Arrays.hashCode(ebHash);
      return 31 * h + Long.hashCode(blockHeight);
    }
  }

  record Done() implements LeiosAnnounce {}

  default byte[] encode() {
    CborWriter w = new CborWriter();
    switch (this) {
      case RequestNext request -> w.writeArrayHeader(2).writeUInt(0).writeUInt(request.credit());
      case BlockAnnouncement announcement ->
          w.writeArrayHeader(4)
              .writeUInt(1)
              .writeUInt(announcement.slot())
              .writeBytes(announcement.ebHash())
              .writeUInt(announcement.blockHeight());
      case Done ignored -> w.writeArrayHeader(1).writeUInt(2);
    }
    return w.toByteArray();
  }

  static LeiosAnnounce decode(byte[] bytes) {
    return decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  static LeiosAnnounce decode(CborReader r) {
    long arity = r.readArrayHeader();
    long tag = r.readUInt();
    return switch ((int) tag) {
      case 0 -> {
        LeiosCbor.requireArity(arity, 2, "MsgLeiosAnnounceRequestNext");
        yield new RequestNext(Math.toIntExact(r.readUInt()));
      }
      case 1 -> {
        LeiosCbor.requireArity(arity, 4, "MsgLeiosBlockAnnouncement");
        yield new BlockAnnouncement(
            r.readUInt(), r.readByteString().toArray(ValueLayout.JAVA_BYTE), r.readUInt());
      }
      case 2 -> {
        LeiosCbor.requireArity(arity, 1, "MsgDone");
        yield new Done();
      }
      default -> throw new ProtocolException("unexpected LeiosAnnounce tag " + tag);
    };
  }
}
