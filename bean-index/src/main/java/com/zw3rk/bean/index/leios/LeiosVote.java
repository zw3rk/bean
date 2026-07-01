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

import java.util.Arrays;

/** Normalized Leios vote record, deduped by {@code (ebHash, voter)} in index backends. */
public record LeiosVote(byte[] ebHash, byte[] voter, long slot, byte[] signature, byte[] rawBytes)
    implements Comparable<LeiosVote> {

  public LeiosVote {
    ebHash = LeiosBytes.copyHash32(ebHash, "ebHash");
    voter = LeiosBytes.copyNonEmpty(voter, "voter");
    signature = LeiosBytes.copy(signature, "signature");
    rawBytes = LeiosBytes.copy(rawBytes, "rawBytes");
    if (slot < 0) {
      throw new IllegalArgumentException("slot must be non-negative: " + slot);
    }
  }

  @Override
  public byte[] ebHash() {
    return ebHash.clone();
  }

  @Override
  public byte[] voter() {
    return voter.clone();
  }

  @Override
  public byte[] signature() {
    return signature.clone();
  }

  @Override
  public byte[] rawBytes() {
    return rawBytes.clone();
  }

  @Override
  public int compareTo(LeiosVote other) {
    int bySlot = Long.compare(slot, other.slot);
    if (bySlot != 0) {
      return bySlot;
    }
    int byEb = LeiosBytes.compare(ebHash, other.ebHash);
    return byEb != 0 ? byEb : LeiosBytes.compare(voter, other.voter);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof LeiosVote other
        && slot == other.slot
        && Arrays.equals(ebHash, other.ebHash)
        && Arrays.equals(voter, other.voter)
        && Arrays.equals(signature, other.signature)
        && Arrays.equals(rawBytes, other.rawBytes);
  }

  @Override
  public int hashCode() {
    int h = Long.hashCode(slot);
    h = 31 * h + Arrays.hashCode(ebHash);
    h = 31 * h + Arrays.hashCode(voter);
    h = 31 * h + Arrays.hashCode(signature);
    return 31 * h + Arrays.hashCode(rawBytes);
  }

  @Override
  public String toString() {
    return "LeiosVote[ebHash="
        + LeiosBytes.hex(ebHash)
        + ", voter="
        + LeiosBytes.hex(voter)
        + ", slot="
        + slot
        + "]";
  }
}
