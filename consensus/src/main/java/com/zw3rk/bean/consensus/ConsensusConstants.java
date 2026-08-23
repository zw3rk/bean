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
   * The Ouroboros security parameter k (mainnet: 2160) — the maximum rollback depth a settled
   * chain must tolerate. Bounds the undo log, the deep-rollback guard, and each candidate
   * fragment's window.
   */
  public static final int SECURITY_PARAM_K = 2160;
}
