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
 * Test-only bridge to {@link Mempool}'s package-private seams, so a node-app test can leave the
 * mempool with a pparams change that no completed rebuild has cleared (the state a failed rebuild
 * leaves behind), or turn its prompt expiry eviction off, without touching product code.
 */
public final class MempoolTestSeam {
  private MempoolTestSeam() {}

  /** The next rebuild throws {@code fault} after clearing the incremental flag; see Mempool. */
  public static void failNextRebuild(Mempool mempool, RuntimeException fault) {
    mempool.failNextRebuild(fault);
  }

  /** The prompt expiry eviction's kill switch for one mempool; see Mempool. */
  public static void setEvictExpiredPromptly(Mempool mempool, boolean enabled) {
    mempool.setEvictExpiredPromptly(enabled);
  }
}
