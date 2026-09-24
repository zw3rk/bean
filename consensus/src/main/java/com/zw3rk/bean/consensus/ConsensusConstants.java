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
package com.zw3rk.bean.consensus;

/**
 * Shared constants for the Ouroboros consensus protocol, gathered here so every module that needs
 * one references the same value instead of re-declaring it.
 */
public final class ConsensusConstants {

  private ConsensusConstants() {}

  /**
   * <b>Mainnet's</b> Ouroboros security parameter k — the maximum rollback depth a settled chain
   * must tolerate. Bounds the undo log, the deep-rollback guard, and each candidate fragment's
   * window.
   *
   * <p><b>k is per-network, not a constant of the protocol</b> (K-KPARAM). Preprod coincides with
   * mainnet at 2160, but Preview declares 432 and the magic-164 Leios devnet declares 108. A node
   * that bounds its committed store by this value on such a network accepts (and destructively
   * re-folds) reorgs 5× / 20× deeper than the protocol permits, and never bans a peer offering
   * one. Every network-scoped user must therefore resolve k from that network's {@code
   * shelley-genesis.json} — see {@code com.zw3rk.bean.node.SecurityParam} — and use this
   * constant only as mainnet's published value.
   */
  public static final int MAINNET_SECURITY_PARAM_K = 2160;
}
