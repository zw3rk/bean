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
package com.zw3rk.bean.index.leios;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/**
 * A <b>normalized</b> per-EB list of referenced transaction hashes — the in-EB-reference order of
 * the {@code EndorserBlock}'s {@code TxRef.txHash}, with the byte sizes dropped (the index keeps the
 * summed {@code totalTxBytes} on the {@link EbRecord}). Demo-wire-free (plan §1, §2b).
 */
public record EbTxRefs(byte[] ebHash, List<byte[]> txHashes) {

  /** Defensively copies the EB hash and every tx hash (CLAUDE.md byte[]-copy rule). */
  public EbTxRefs {
    ebHash = ebHash.clone();
    List<byte[]> copy = new ArrayList<>(txHashes.size());
    for (byte[] h : txHashes) {
      copy.add(h.clone());
    }
    txHashes = List.copyOf(copy);
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] ebHash() {
    return ebHash;
  }

  /**
   * WARNING: the returned list is immutable, but each {@code byte[]} element is the internal array
   * by reference; do not mutate the elements.
   */
  @Override
  public List<byte[]> txHashes() {
    return txHashes;
  }

  /** Number of transaction references. */
  public int size() {
    return txHashes.size();
  }

  @Override
  public boolean equals(Object o) {
    if (!(o instanceof EbTxRefs r) || !Arrays.equals(r.ebHash, ebHash)) {
      return false;
    }
    if (r.txHashes.size() != txHashes.size()) {
      return false;
    }
    for (int i = 0; i < txHashes.size(); i++) {
      if (!Arrays.equals(r.txHashes.get(i), txHashes.get(i))) {
        return false;
      }
    }
    return true;
  }

  @Override
  public int hashCode() {
    int h = Arrays.hashCode(ebHash);
    for (byte[] x : txHashes) {
      h = 31 * h + Arrays.hashCode(x);
    }
    return h;
  }

  @Override
  public String toString() {
    return "EbTxRefs(eb=" + HexFormat.of().formatHex(ebHash) + ", refs=" + txHashes.size() + ")";
  }
}
