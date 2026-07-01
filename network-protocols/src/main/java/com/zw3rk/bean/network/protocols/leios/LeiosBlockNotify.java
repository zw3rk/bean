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

/** Credit-windowed EB availability notifications from CIP-0164's IER table. */
public sealed interface LeiosBlockNotify {

  record RequestNext(int credit) implements LeiosBlockNotify {
    public RequestNext {
      LeiosCbor.requireCredit(credit, "credit");
    }
  }

  record BlockOffer(long slot, byte[] ebHash, long blockHeight) implements LeiosBlockNotify {
    public BlockOffer {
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
      return other instanceof BlockOffer that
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

  record BlockTxsOffer(long slot, byte[] ebHash, long blockHeight) implements LeiosBlockNotify {
    public BlockTxsOffer {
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
      return other instanceof BlockTxsOffer that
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

  record Done() implements LeiosBlockNotify {}

  default byte[] encode() {
    CborWriter w = new CborWriter();
    switch (this) {
      case RequestNext request -> w.writeArrayHeader(2).writeUInt(0).writeUInt(request.credit());
      case BlockOffer offer ->
          w.writeArrayHeader(4)
              .writeUInt(1)
              .writeUInt(offer.slot())
              .writeBytes(offer.ebHash())
              .writeUInt(offer.blockHeight());
      case BlockTxsOffer offer ->
          w.writeArrayHeader(4)
              .writeUInt(2)
              .writeUInt(offer.slot())
              .writeBytes(offer.ebHash())
              .writeUInt(offer.blockHeight());
      case Done ignored -> w.writeArrayHeader(1).writeUInt(3);
    }
    return w.toByteArray();
  }

  static LeiosBlockNotify decode(byte[] bytes) {
    return decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  static LeiosBlockNotify decode(CborReader r) {
    long arity = r.readArrayHeader();
    long tag = r.readUInt();
    return switch ((int) tag) {
      case 0 -> {
        LeiosCbor.requireArity(arity, 2, "MsgLeiosBlockNotifyRequestNext");
        yield new RequestNext(Math.toIntExact(r.readUInt()));
      }
      case 1 -> {
        LeiosCbor.requireArity(arity, 4, "MsgLeiosBlockOffer");
        yield new BlockOffer(
            r.readUInt(), r.readByteString().toArray(ValueLayout.JAVA_BYTE), r.readUInt());
      }
      case 2 -> {
        LeiosCbor.requireArity(arity, 4, "MsgLeiosBlockTxsOffer");
        yield new BlockTxsOffer(
            r.readUInt(), r.readByteString().toArray(ValueLayout.JAVA_BYTE), r.readUInt());
      }
      case 3 -> {
        LeiosCbor.requireArity(arity, 1, "MsgDone");
        yield new Done();
      }
      default -> throw new ProtocolException("unexpected LeiosBlockNotify tag " + tag);
    };
  }
}
