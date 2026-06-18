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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * The wire codecs for the N2C LocalStateQuery UTxO queries — the CBOR shapes {@link SnapshotUtxo}
 * serves and the query arguments it consumes: the {@code UTxO} result map, the {@code Set TxIn} /
 * {@code Set Addr} query filters, and a Conway {@code TxOut}'s address. Pure functions extracted
 * from {@code SnapshotUtxo} so the serve/apply/persist state machine no longer also owns the wire
 * format.
 */
final class UtxoCodec {

  private UtxoCodec() {}

  /** Assemble a {@code UTxO} CBOR map {@code { [txid, ix] => txOut }}. */
  static byte[] encodeUtxoMap(Map<Transaction.Input, byte[]> utxo) {
    CborWriter w = new CborWriter().writeMapHeader(utxo.size());
    utxo.forEach(
        (in, txOut) -> {
          w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index()); // TxIn key
          w.writeEncoded(txOut); // TxOut value (verbatim)
        });
    return w.toByteArray();
  }

  /** A {@code Set TxIn} (optional set tag 258) of {@code [txid, ix]} pairs. */
  static Set<Transaction.Input> decodeTxInSet(byte[] cbor) {
    Set<Transaction.Input> ins = new HashSet<>();
    if (cbor == null) {
      return ins;
    }
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    if (r.peekMajorType() == 6) {
      r.readTag(); // 258 (set)
    }
    long n = r.readArrayHeader();
    boolean indef = n < 0;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      r.readArrayHeader(); // [txid, ix]
      byte[] txid = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
      ins.add(new Transaction.Input(txid, r.readUInt()));
    }
    return ins;
  }

  /** A {@code Set Addr} (optional set tag 258) of address byte strings. */
  static Set<AddrKey> decodeAddressSet(byte[] cbor) {
    Set<AddrKey> addrs = new HashSet<>();
    if (cbor == null) {
      return addrs;
    }
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    if (r.peekMajorType() == 6) {
      r.readTag(); // 258 (set)
    }
    long n = r.readArrayHeader();
    boolean indef = n < 0;
    for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
      addrs.add(new AddrKey(r.readByteString().toArray(ValueLayout.JAVA_BYTE)));
    }
    return addrs;
  }

  /**
   * The address of a Conway TxOut: map form {@code {0: addr, …}} or legacy array {@code [addr, …]}.
   */
  static byte[] addressOfConway(byte[] txOut) {
    CborReader r = new CborReader(MemorySegment.ofArray(txOut));
    if (r.peekMajorType() == 5) { // post-Alonzo map form
      long n = r.readMapHeader();
      boolean indef = n < 0;
      for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
        long key = r.readUInt();
        if (key == 0) {
          return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
        }
        r.skipValue();
      }
      return null;
    }
    r.readArrayHeader(); // legacy [address, value, …]
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  /** A byte[] wrapper with value equality, for using raw addresses as set keys. */
  record AddrKey(byte[] bytes) {
    @Override
    public boolean equals(Object o) {
      return o instanceof AddrKey k && Arrays.equals(bytes, k.bytes);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(bytes);
    }
  }
}
