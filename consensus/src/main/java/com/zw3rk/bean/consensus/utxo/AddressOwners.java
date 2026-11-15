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
package com.zw3rk.bean.consensus.utxo;

import java.util.Arrays;
import java.util.List;

/**
 * The union of a batch's wanted-address sets, mapping each address to the batch positions of the
 * requests that asked for it — the filter of one shared {@code GetUTxOByAddress} scan ({@link
 * ByAddressBatcher}). Same shape as {@link SnapshotUtxoLsm.AddressSet}: a direct comparison when
 * the union holds one address, an open-addressed {@code byte[][]} table above that, so the
 * per-entry cost of a scan stays one hash-and-probe however many requests share it. Built once per
 * batch and read by the one scanning thread only.
 */
final class AddressOwners {

  private final byte[] single;
  private final int[] singleOwners;
  private final byte[][] table;
  private final int[][] owners;
  private final int mask;

  private AddressOwners(
      byte[] single, int[] singleOwners, byte[][] table, int[][] owners, int mask) {
    this.single = single;
    this.singleOwners = singleOwners;
    this.table = table;
    this.owners = owners;
    this.mask = mask;
  }

  /** The union of {@code sets}; owner {@code i} is {@code sets.get(i)}. */
  static AddressOwners of(List<SnapshotUtxoLsm.AddressSet> sets) {
    int total = 0;
    for (SnapshotUtxoLsm.AddressSet s : sets) {
      total += s.size();
    }
    int cap = Integer.highestOneBit(Math.max(16, total * 2 - 1)) << 1;
    int mask = cap - 1;
    byte[][] table = new byte[cap][];
    int[][] owners = new int[cap][];
    int[] distinct = {0};
    int[] lastSlot = {-1};
    for (int i = 0; i < sets.size(); i++) {
      int owner = i;
      sets.get(i)
          .forEach(
              a -> {
                int s = Arrays.hashCode(a) & mask;
                while (table[s] != null && !Arrays.equals(table[s], a)) {
                  s = (s + 1) & mask;
                }
                if (table[s] == null) {
                  table[s] = a;
                  owners[s] = new int[] {owner};
                  distinct[0]++;
                  lastSlot[0] = s;
                } else {
                  int[] o = owners[s];
                  // Each set is already de-duplicated, so an owner appears at most once per
                  // address.
                  int[] grown = Arrays.copyOf(o, o.length + 1);
                  grown[o.length] = owner;
                  owners[s] = grown;
                }
              });
    }
    if (distinct[0] == 1) {
      return new AddressOwners(table[lastSlot[0]], owners[lastSlot[0]], null, null, 0);
    }
    return new AddressOwners(null, null, table, owners, mask);
  }

  /**
   * The batch positions that want {@code addr}, ascending, or {@code null} when none does (or
   * {@code addr} is null). The returned array is shared; callers must not modify it.
   */
  int[] ownersOf(byte[] addr) {
    if (addr == null) {
      return null;
    }
    if (single != null) {
      return Arrays.equals(single, addr) ? singleOwners : null;
    }
    if (table == null) {
      return null;
    }
    int s = Arrays.hashCode(addr) & mask;
    while (table[s] != null) {
      if (Arrays.equals(table[s], addr)) {
        return owners[s];
      }
      s = (s + 1) & mask;
    }
    return null;
  }
}
