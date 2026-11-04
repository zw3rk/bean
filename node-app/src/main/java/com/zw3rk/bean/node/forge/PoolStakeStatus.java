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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.ledger.conway.Ratio;

/** One epoch's distribution lookup, preserving unavailable, absent, and zero-stake-member cases. */
public record PoolStakeStatus(boolean available, boolean member, Ratio sigma) {
  public PoolStakeStatus {
    if (available != (sigma != null) || (member && !available)) {
      throw new IllegalArgumentException("inconsistent pool stake status");
    }
  }

  public static PoolStakeStatus unavailable() {
    return new PoolStakeStatus(false, false, null);
  }

  public static PoolStakeStatus absent() {
    return new PoolStakeStatus(true, false, Ratio.ZERO);
  }

  public static PoolStakeStatus member(Ratio sigma) {
    return new PoolStakeStatus(true, true, sigma);
  }
}
