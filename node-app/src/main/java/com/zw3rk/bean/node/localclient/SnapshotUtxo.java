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
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.channels.FileChannel;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Serves N2C {@code GetUTxOByTxIn}/{@code GetUTxOByAddress} from a snapshot's UTxO-HD {@code
 * tables} file, on demand. Rather than materialise the whole (multi-million-entry) UTxO on the
 * heap, each query memory-maps the file and scans it once, matching the requested inputs (cheap
 * {@code Transaction.Input} equality) or addresses (via {@link MemPackTxOut#addressOf}) and
 * re-encoding only the matches to Conway CBOR. A query touches the file but keeps the resident set
 * flat — the UTxO stays off-heap (mmap), aligned with cardano-bean's footprint goal. The result is
 * the {@code UTxO} value a {@code cardano-cli} expects: a CBOR map {@code { [txid, ix] => txOut }}.
 */
public final class SnapshotUtxo {

  private final Path tables;
  private final int networkId;

  public SnapshotUtxo(Path tables, int networkId) {
    this.tables = tables;
    this.networkId = networkId;
  }

  /**
   * {@code GetUTxOByTxIn}: the outputs at the queried inputs ({@code Set TxIn} = {@code [txid,
   * ix]}).
   */
  public byte[] byTxIn(byte[] txInSetCbor) {
    Set<Transaction.Input> wanted = decodeTxInSet(txInSetCbor);
    if (wanted.isEmpty()) {
      return emptyMap();
    }
    return scan((input, value) -> wanted.contains(input));
  }

  /**
   * {@code GetUTxOByAddress}: the outputs paying any of the queried addresses ({@code Set Addr}).
   */
  public byte[] byAddress(byte[] addressSetCbor) {
    Set<AddrKey> wanted = decodeAddressSet(addressSetCbor);
    if (wanted.isEmpty()) {
      return emptyMap();
    }
    return scan(
        (input, value) -> wanted.contains(new AddrKey(MemPackTxOut.addressOf(value, networkId))));
  }

  /** Scan the table, re-encode matching entries, and assemble the {@code { txin => txOut }} map. */
  private byte[] scan(Match match) {
    List<byte[]> keys = new ArrayList<>();
    List<byte[]> outs = new ArrayList<>();
    try (Arena arena = Arena.ofConfined();
        FileChannel ch = FileChannel.open(tables, StandardOpenOption.READ)) {
      MemorySegment seg = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size(), arena);
      CborReader r = new CborReader(seg);
      r.readArrayHeader(); // array(1) wrapping the map
      long n = r.readMapHeader();
      boolean indef = n < 0;
      for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
        byte[] key = r.readByteString().toArray(ValueLayout.JAVA_BYTE); // MemPack TxIn
        MemorySegment value = r.readByteString(); // MemPack TxOut (mmap slice)
        Transaction.Input input = inputOf(key);
        if (match.matches(input, value)) {
          keys.add(key);
          outs.add(MemPackTxOut.toConwayTxOut(value, networkId));
        }
      }
    } catch (IOException e) {
      throw new UncheckedIOException("scanning UTxO table " + tables + " failed", e);
    }
    CborWriter w = new CborWriter().writeMapHeader(keys.size());
    for (int i = 0; i < keys.size(); i++) {
      byte[] key = keys.get(i);
      // TxIn key = [txid (32 bytes), ix].
      w.writeArrayHeader(2).writeBytes(Arrays.copyOf(key, 32)).writeUInt(ixOf(key));
      w.writeEncoded(outs.get(i));
    }
    return w.toByteArray();
  }

  /** A {@code Set TxIn} (optional set tag 258) of {@code [txid, ix]} pairs. */
  private static Set<Transaction.Input> decodeTxInSet(byte[] cbor) {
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
      long ix = r.readUInt();
      ins.add(new Transaction.Input(txid, ix));
    }
    return ins;
  }

  /** A {@code Set Addr} (optional set tag 258) of address byte strings. */
  private static Set<AddrKey> decodeAddressSet(byte[] cbor) {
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

  private static Transaction.Input inputOf(byte[] key) {
    return new Transaction.Input(Arrays.copyOf(key, 32), ixOf(key));
  }

  /** The big-endian TxIx packed after the 32-byte tx id in a MemPack TxIn key. */
  private static long ixOf(byte[] key) {
    long ix = 0;
    for (int b = 32; b < key.length; b++) {
      ix = (ix << 8) | (key[b] & 0xFF);
    }
    return ix;
  }

  private static byte[] emptyMap() {
    return new CborWriter().writeMapHeader(0).toByteArray();
  }

  /** A byte[] wrapper with value equality, for using raw addresses as set keys. */
  private record AddrKey(byte[] bytes) {
    @Override
    public boolean equals(Object o) {
      return o instanceof AddrKey k && Arrays.equals(bytes, k.bytes);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(bytes);
    }
  }

  @FunctionalInterface
  private interface Match {
    boolean matches(Transaction.Input input, MemorySegment txOutValue);
  }
}
