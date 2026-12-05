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
package com.zw3rk.bean.node;

/**
 * A read-only view of the live Praos epoch nonce(s) the {@link LeadershipScheduleEmitter} consults
 * to compute our pools' leader slots — the <b>same η the producer forges with</b>, abstracted over
 * the node's follow topology so one emitter loop serves all three:
 *
 * <ul>
 *   <li><b>multi-peer</b> — {@link LiveEpochNonce}, the network η published by the winning per-peer
 *       validator after each cross-peer adoption;
 *   <li><b>single-peer + snapshot</b> — {@link HeaderMonitorEpochNonceView} over the {@link
 *       HeaderMonitor}, which maintains the network-matching η from every followed header;
 *   <li><b>single-peer from-genesis devnet</b> — {@link SeedEpochNonceView}, the genesis seed η the
 *       producer self-maintains (the neutral nonce) when there is no snapshot and so no monitor.
 * </ul>
 *
 * <p>All three carry the same contract as {@link LiveEpochNonce}: {@link #forEpoch} returns η only
 * when the followed chain has reached the queried epoch (else {@code null}), {@link #currentEpoch}
 * and {@link #networkTipSlot} are {@link Long#MIN_VALUE} until known. Byte arrays returned by
 * {@link #forEpoch}/{@link #nextEpochNonce} are read-only references — callers must not mutate
 * them.
 *
 * <p>One named exception: the from-genesis empty-chain source serves the η₀ fixed point for any
 * epoch while the chain is still empty (no block ever folded, no hole recorded) — the ticked
 * nonce upstream computes for those slots. Whether an empty-chain slot may actually forge is a
 * separate per-slot forecast-horizon gate in the producer, not part of this interface.
 */
public interface EpochNonceView {

  /** The epoch the followed chain is in, or {@link Long#MIN_VALUE} before it is known. */
  long currentEpoch();

  /** The chain's η for {@code epoch}, or {@code null} when the chain has not reached it. */
  byte[] forEpoch(long epoch);

  /**
   * The projected η of the epoch after {@link #currentEpoch}, or {@code null} before it is known.
   */
  byte[] nextEpochNonce();

  /** The best network tip slot known, or {@link Long#MIN_VALUE} before any is observed. */
  long networkTipSlot();
}
