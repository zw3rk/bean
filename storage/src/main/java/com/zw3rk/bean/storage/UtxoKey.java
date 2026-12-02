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
package com.zw3rk.bean.storage;

import java.lang.invoke.MethodHandles;
import java.lang.invoke.VarHandle;
import java.nio.ByteOrder;
import java.util.Arrays;

/**
 * A UTxO key: a 32-byte transaction id and a non-negative output index. The {@link MemTable} sorts
 * by this key, and its ordering matches a {@link UtxoRun}'s on-disk key order ({@code txId}
 * compared as unsigned bytes, then {@code ix} numerically — exactly the 40-byte {@code txId ‖
 * ix-BE} layout a run sorts by), so a memtable flush feeds the run builder an already-sorted
 * stream.
 *
 * <p>Byte-oriented (no ledger types) so {@code storage} stays a leaf. The {@code txId} array is
 * defensively copied; treat the accessor's array as read-only.
 */
public record UtxoKey(byte[] txId, long ix) implements Comparable<UtxoKey> {

  public UtxoKey {
    if (txId.length != 32) {
      throw new IllegalArgumentException("txId must be 32 bytes, was " + txId.length);
    }
    if (ix < 0) {
      throw new IllegalArgumentException("ix must be non-negative, was " + ix);
    }
    txId = txId.clone();
  }

  /**
   * The transaction id <b>without</b> the defensive copy — for read-only lookups that never retain
   * the array. The record stays immutable: callers must treat the result as read-only.
   */
  public byte[] txIdReadOnly() {
    return txId;
  }

  @Override
  public int compareTo(UtxoKey o) {
    int c = Arrays.compareUnsigned(txId, o.txId);
    return c != 0 ? c : Long.compare(ix, o.ix); // ix >= 0, so signed compare == numeric order
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof UtxoKey k && ix == k.ix && Arrays.equals(txId, k.txId);
  }

  /**
   * Native-order 64-bit view of the txId (no byte swap). The hash is in-process only, so the byte
   * order is free; a tx id is a uniform hash, so any 8 bytes are well distributed.
   */
  private static final VarHandle LONG_NATIVE =
      MethodHandles.byteArrayViewVarHandle(long[].class, ByteOrder.nativeOrder());

  @Override
  public int hashCode() {
    // O(1): fold txId[0..7] ^ txId[24..31] (the constructor pins length 32; the guard keeps any
    // shorter synthetic array safe). Mixing both ends defeats a prefix-only collision attack.
    // Equal keys have equal txId bytes, so equal hashes.
    long h =
        txId.length >= 32
            ? (long) LONG_NATIVE.get(txId, 0) ^ (long) LONG_NATIVE.get(txId, 24)
            : Arrays.hashCode(txId);
    return (int) (h ^ (h >>> 32)) * 31 + Long.hashCode(ix);
  }

  @Override
  public String toString() {
    return "UtxoKey[" + java.util.HexFormat.of().formatHex(txId, 0, 4) + "…#" + ix + "]";
  }
}
