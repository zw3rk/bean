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
package com.zw3rk.bean.ledger.conway;

/**
 * One {@code PState.psFutureStakePoolParams} entry: the VRF key hash and the pool parameters a
 * re-registration puts in force at the next epoch boundary.
 *
 * <p>cardano-ledger {@code a8202cd7f3} ({@code PoolReap.hs} {@code poolReapTransition}) copies
 * these onto the live pool inside POOLREAP, keeping that pool's deposit and delegators. Conway's
 * EPOCH runs POOLREAP after SNAP ({@code Conway/Rules/Epoch.hs} {@code epochTransition}), so the
 * reward update — which pays the {@code go} snapshot frozen at SNAP — does not see the new margin,
 * cost, pledge, reward account, or owners until a later boundary.
 */
public record FutureStakePool(byte[] vrfKeyHash, PoolParameters params) {
  public FutureStakePool {
    if (vrfKeyHash == null || params == null) {
      throw new IllegalArgumentException("a future stake pool needs a VRF key hash and parameters");
    }
    vrfKeyHash = vrfKeyHash.clone();
  }

  /** The VRF key hash that replaces the pool's current one at activation. <b>Returns a copy.</b> */
  @Override
  public byte[] vrfKeyHash() {
    return vrfKeyHash.clone();
  }
}
