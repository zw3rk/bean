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
package com.zw3rk.bean.network.protocols.leios.demo;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * The <b>LeiosFetch</b> mini-protocol of the live Leios testnet (mux id <b>19</b>) — the demo wire
 * of {@code LeiosDemoOnlyTestFetch} (ch1bo PR #2074). Pull EB bodies (and, not modelled here, their
 * transactions) by {@link DemoPoint}. Tags ({@code [key, …]}):
 *
 * <pre>
 *   [0, point]                       MsgLeiosBlockRequest   (consumer asks for an EB body)
 *   [1, eb]                          MsgLeiosBlock          (eb = map { txHash => word32 size })
 *   [2, point, txBitmaps]            MsgLeiosBlockTxsRequest  (not modelled — tx-body download)
 *   [3, point, txBitmaps, [* tx]]    MsgLeiosBlockTxs         (not modelled)
 *   [9]                              MsgDone
 * </pre>
 *
 * This models the <b>EB-body fetch</b> path (BlockRequest → Block): enough to download an EB's
 * transaction-reference set. Decoded with the lenient {@link DemoCbor}. PIN-AT-BUILD prototype
 * wire; see {@code lode/research/leios/testnet-wire.md}.
 */
public sealed interface DemoLeiosFetch {

  /** Mux mini-protocol number on the testnet. */
  int MINI_PROTOCOL_ID = 19;

  /** One transaction reference inside an EB: its hash and serialized byte size. */
  record TxRef(byte[] txHash, long txSize) {
    public TxRef {
      txHash = txHash.clone();
    }

    @Override
    public byte[] txHash() {
      return txHash;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof TxRef r && r.txSize == txSize && Arrays.equals(r.txHash, txHash);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(txSize) + Arrays.hashCode(txHash);
    }
  }

  /** {@code [0, point]} — request the EB body at this point. */
  record BlockRequest(DemoPoint point) implements DemoLeiosFetch {}

  /** {@code [1, { txHash => size }]} — the EB body: its ordered transaction references. */
  record Block(List<TxRef> references) implements DemoLeiosFetch {
    public Block {
      references = List.copyOf(references);
    }

    /** Total byte size of the referenced transactions. */
    public long totalTxBytes() {
      long sum = 0;
      for (TxRef r : references) {
        sum += r.txSize();
      }
      return sum;
    }
  }

  /** {@code [9]} — end the protocol. */
  record Done() implements DemoLeiosFetch {}

  default byte[] encode() {
    CborWriter w = new CborWriter();
    switch (this) {
      case BlockRequest m -> {
        w.writeArrayHeader(2).writeUInt(0);
        m.point().encode(w);
      }
      case Block m -> {
        w.writeArrayHeader(2).writeUInt(1);
        w.writeMapHeader(m.references().size());
        for (TxRef r : m.references()) {
          w.writeBytes(r.txHash()).writeUInt(r.txSize());
        }
      }
      case Done ignored -> w.writeArrayHeader(1).writeUInt(9);
    }
    return w.toByteArray();
  }

  static DemoLeiosFetch decode(byte[] bytes) {
    return decode(new DemoCbor(bytes));
  }

  static DemoLeiosFetch decode(DemoCbor r) {
    r.readArrayLen();
    int key = Math.toIntExact(r.readUInt());
    return switch (key) {
      case 0 -> new BlockRequest(DemoPoint.decode(r));
      case 1 -> {
        long n = r.readMapLen(); // eb = map { txHash => size }
        List<TxRef> refs = new ArrayList<>((int) Math.min(n, 1 << 16));
        for (long i = 0; i < n; i++) {
          byte[] hash = r.readBytes();
          long size = r.readUInt();
          refs.add(new TxRef(hash, size));
        }
        yield new Block(refs);
      }
      case 9 -> new Done();
      default -> throw new IllegalStateException("unexpected/unmodelled LeiosFetch key " + key);
    };
  }
}
