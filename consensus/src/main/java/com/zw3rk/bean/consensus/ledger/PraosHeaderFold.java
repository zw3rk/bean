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
package com.zw3rk.bean.consensus.ledger;

import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;

/**
 * The one Praos header fold: the live chain, a candidate branch and the settled checkpoint all fold
 * headers through it (X3).
 *
 * <p>S1 fixes the signature only. The body arrives with S5, which moves the fold out of {@code
 * HeaderMonitor.check} and {@code PeerHeaderValidator.fastForwardThrough}.
 */
public final class PraosHeaderFold {

  /**
   * The epoch parameters the fold reads (slots per epoch, randomness stabilisation window, KES
   * period length, ...). S1 declares the seam; S5 fixes its methods when the fold moves here.
   */
  public interface EpochRules {}

  private PraosHeaderFold() {}

  /**
   * The state after folding {@code h} into {@code s}. Pure: {@code s} is not modified.
   *
   * @throws UnsupportedOperationException until S5
   */
  public static HeaderState fold(HeaderState s, BlockHeader h, EpochRules rules) {
    throw new UnsupportedOperationException("PraosHeaderFold.fold: implemented in S5 (X3)");
  }
}
