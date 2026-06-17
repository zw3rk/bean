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
package com.zw3rk.bean.consensus.leios;

import java.util.Arrays;

/**
 * One pool's active stake at an epoch boundary — the input to Leios committee selection. {@code
 * poolId} is the pool's key hash (the stable per-pool identity); {@code stake} is its active stake
 * in lovelace.
 *
 * <p>Used by {@link LeiosCommittee#select} to order pools by stake. See {@code
 * lode/research/leios/cip-0164.md} §4.
 */
public record PoolStake(byte[] poolId, long stake) {

  public PoolStake {
    poolId = poolId.clone();
    if (stake < 0) {
      throw new IllegalArgumentException("stake must be non-negative: " + stake);
    }
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] poolId() {
    return poolId;
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof PoolStake p && p.stake == stake && Arrays.equals(p.poolId, poolId);
  }

  @Override
  public int hashCode() {
    return 31 * Long.hashCode(stake) + Arrays.hashCode(poolId);
  }
}
