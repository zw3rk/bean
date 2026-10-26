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
 * The <b>LeiosBlockNotify</b> mini-protocol (CIP-0164 §7): the producer signals when an EB body and
 * its referenced transactions are ready to be pulled (over {@link LeiosFetch}). Two offer kinds let
 * a consumer fetch the EB body and its transactions independently. State machine mirrors {@link
 * LeiosAnnounce}: consumer grants credit, producer emits offers.
 *
 * <pre>
 *   StIdle --MsgRequestNext(n)--&gt; StBusy
 *   StBusy --MsgBlockOffer{slot, ebHash, ebSize}--&gt; StIdle
 *   StBusy --MsgBlockTxsOffer{ebHash, txCount}--&gt; StIdle
 *   StIdle --MsgDone--&gt; StDone
 * </pre>
 *
 * <p><b>PIN-AT-BUILD (pre-freeze):</b> wire tags + mux id are bean's working convention (round-trip
 * tested); re-pin against {@code ouroboros-network}.
 */
public sealed interface LeiosBlockNotify {

  /** {@code [0, n]} — consumer grants credit for up to {@code n} offers. */
  record RequestNext(int credit) implements LeiosBlockNotify {}

  /** {@code [1, slot, eb_hash, eb_size]} — an EB body is available; {@code ebSize} is a uint32. */
  record BlockOffer(long slot, byte[] ebHash, long ebSize) implements LeiosBlockNotify {
    public BlockOffer {
      ebHash = LeiosCbor.requireHash32(ebHash, "eb_hash").clone();
      if (ebSize < 0 || ebSize > LeiosRbFields.MAX_EB_SIZE) {
        throw new IllegalArgumentException("eb_size out of uint32 range: " + ebSize);
      }
    }

    /** WARNING: returns the internal array by reference; do not mutate. */
    @Override
    public byte[] ebHash() {
      return ebHash;
    }
  }

  /**
   * {@code [2, eb_hash, tx_count]} — all {@code tx_count} transactions an EB references are
   * available.
   */
  record BlockTxsOffer(byte[] ebHash, long txCount) implements LeiosBlockNotify {
    public BlockTxsOffer {
      ebHash = LeiosCbor.requireHash32(ebHash, "eb_hash").clone();
      if (txCount < 0) {
        throw new IllegalArgumentException("tx_count must be non-negative: " + txCount);
      }
    }

    /** WARNING: returns the internal array by reference; do not mutate. */
    @Override
    public byte[] ebHash() {
      return ebHash;
    }
  }

  /** {@code [3]} — consumer ends the stream. */
  record Done() implements LeiosBlockNotify {}

  default byte[] encode() {
    CborWriter w = new CborWriter();
    switch (this) {
      case RequestNext m -> w.writeArrayHeader(2).writeUInt(0).writeUInt(m.credit());
      case BlockOffer m ->
          w.writeArrayHeader(4)
              .writeUInt(1)
              .writeUInt(m.slot())
              .writeBytes(m.ebHash())
              .writeUInt(m.ebSize());
      case BlockTxsOffer m ->
          w.writeArrayHeader(3).writeUInt(2).writeBytes(m.ebHash()).writeUInt(m.txCount());
      case Done ignored -> w.writeArrayHeader(1).writeUInt(3);
    }
    return w.toByteArray();
  }

  static LeiosBlockNotify decode(byte[] bytes) {
    return decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  static LeiosBlockNotify decode(CborReader r) {
    long n = r.readArrayHeader();
    long tagRaw = r.readUInt();
    if (Long.compareUnsigned(tagRaw, 3L) > 0) {
      throw new ProtocolException(
          "unexpected LeiosBlockNotify tag " + Long.toUnsignedString(tagRaw));
    }
    int tag = (int) tagRaw;
    return switch (tag) {
      case 0 ->
          LeiosCbor.requireArity(
              n,
              2,
              "LeiosBlockNotify",
              new RequestNext(LeiosCbor.readBoundedUInt(r, Integer.MAX_VALUE, "credit")));
      case 1 ->
          LeiosCbor.requireArity(
              n,
              4,
              "LeiosBlockNotify",
              new BlockOffer(r.readUInt(), CborSegments.bytes(r.readByteString()), r.readUInt()));
      case 2 ->
          LeiosCbor.requireArity(
              n,
              3,
              "LeiosBlockNotify",
              new BlockTxsOffer(CborSegments.bytes(r.readByteString()), r.readUInt()));
      case 3 -> LeiosCbor.requireArity(n, 1, "LeiosBlockNotify", new Done());
      default -> throw new ProtocolException("unexpected LeiosBlockNotify tag " + tag);
    };
  }
}
