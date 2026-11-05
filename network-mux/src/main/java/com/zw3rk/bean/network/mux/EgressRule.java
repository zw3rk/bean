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
package com.zw3rk.bean.network.mux;

/**
 * A connection's rank rule and charge sink for scheduled egress, as upstream's {@code mkEgressRule}
 * returns them ({@code ouroboros-network/lib/Ouroboros/Network/Diffusion/PoolAllowances.hs:234-304}
 * at {@code 2f1c154f}).
 *
 * <p>Both are called by {@link EgressBudget} under its lock: {@link #tierAt} when the connection
 * queues, while it waits (every refresh) and in the transaction that grants it; {@link #charge}
 * right after the rule was asked in that granting transaction, with the bytes the grant carries
 * (SDU header included). The sink charges whichever bucket gave the tier the rule last answered.
 */
public interface EgressRule {

  /** The connection's tier at {@code nowNanos} (monotonic, {@link System#nanoTime()} scale). */
  EgressTier tierAt(long nowNanos);

  /** Charge {@code bytes} of {@code protocolId} granted at {@code nowNanos}. */
  void charge(long nowNanos, int protocolId, int bytes);

  /** A rule that always answers {@code tier} and charges nothing (tests, fixed standings). */
  static EgressRule fixed(EgressTier tier) {
    return new EgressRule() {
      @Override
      public EgressTier tierAt(long nowNanos) {
        return tier;
      }

      @Override
      public void charge(long nowNanos, int protocolId, int bytes) {}
    };
  }
}
