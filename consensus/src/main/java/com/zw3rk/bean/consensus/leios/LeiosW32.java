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

/**
 * The owner gate for the {@code prototype-2026w32} Leios voting rework.
 *
 * <p><b>What w32 changed.</b> Upstream deleted the pool-id key derivation ({@code
 * ouroboros-consensus@49bb070ef}) and now builds the committee from the BLS verification keys that
 * travel with the stake distribution, selecting seats by stake rather than seating everyone:
 *
 * <ul>
 *   <li>Committee: {@code mkCommitteeEveryoneVotes} (normalised weights, seats sorted
 *       <b>ascending</b> by weight) → {@code selectCommitteeByStake σ_c} (raw {@code
 *       individualPoolStake} weights, sorted <b>descending</b>, truncated at the coverage target)
 *       fed to {@code mkLeiosCommittee}.
 *   <li>Keys: a seat is keyed only by the pool's registered {@code leios_key} whose proof of
 *       possession verifies; an absent or bad registration yields a <b>keyless</b> seat that can
 *       never vote.
 *   <li>Signing: the operator's own BLS signing key comes from the command line ({@code
 *       --shelley-bls-key}); a node without one is a non-voting relay.
 * </ul>
 *
 * <p><b>Why a gate.</b> Every one of those is acceptance-changing and <em>consensus-shared</em>: a
 * seat index names a pool positionally, so if bean and its peers disagree about the ordering, the
 * truncation, or which seats are keyed, then every vote resolves to the wrong key and nothing
 * verifies in either direction. bean must therefore switch in lockstep with the network it is
 * talking to, not on a build date. Absent / false — the default — leaves the pre-respin behaviour
 * ({@link LeiosCommittee}) exactly as it is.
 *
 * <p>Confirmed against {@code ouroboros-consensus@6dc84b8fe} ({@code LeiosDemoTypes.hs}, {@code
 * Shelley/Ledger/Ledger.hs}) and {@code cardano-base@9c6078d9c} ({@code Cardano/Crypto/Leios.hs});
 * see {@link LeiosSeatCommittee} for the per-rule citations.
 */
public final class LeiosW32 {

  /**
   * Explicit owner gate. Absent/false keeps the pre-w32 committee and key derivation; only an
   * explicit {@code true} lets w32 semantics affect what bean signs, seats, or accepts.
   */
  public static final String ENFORCE_PROPERTY = "cardano.bean.leios.w32.enforce";

  private LeiosW32() {}

  /**
   * Resolve the current property value. Construction sites decide whether to sample once (the
   * repo's convention, so a running node cannot change committee semantics mid-epoch) or re-read.
   */
  public static boolean enforcementConfigured() {
    return Boolean.getBoolean(ENFORCE_PROPERTY);
  }
}
