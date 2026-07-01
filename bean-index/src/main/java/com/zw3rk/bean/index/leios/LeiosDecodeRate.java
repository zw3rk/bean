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

/** Best-effort EB transaction body decode tally. Indexing never fails because this rate is low. */
public record LeiosDecodeRate(byte[] ebHash, int decodedTxs, int totalTxs) {

  public LeiosDecodeRate {
    ebHash = LeiosBytes.copyHash32(ebHash, "ebHash");
    if (decodedTxs < 0 || totalTxs < 0 || decodedTxs > totalTxs) {
      throw new IllegalArgumentException("invalid decode rate " + decodedTxs + "/" + totalTxs);
    }
  }

  @Override
  public byte[] ebHash() {
    return ebHash.clone();
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof LeiosDecodeRate other
        && decodedTxs == other.decodedTxs
        && totalTxs == other.totalTxs
        && Arrays.equals(ebHash, other.ebHash);
  }

  @Override
  public int hashCode() {
    int h = decodedTxs;
    h = 31 * h + totalTxs;
    return 31 * h + Arrays.hashCode(ebHash);
  }
}
