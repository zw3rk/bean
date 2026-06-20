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
package com.zw3rk.bean.sentry.protocol;

/**
 * The per-follower capture tunables.
 *
 * @param capturePolicy which announced bodies to fetch (design §4.1)
 * @param blockPolicy which block bodies to fetch (design §4.2)
 * @param computeTxId whether to compute the Cardano txid at the edge (off by default — the central
 *     enricher recomputes it from the spooled raw bytes; §2/§9)
 * @param reconnectBackoffMillis pause before reconnecting after a connection drop
 * @param peerSharing advertise PeerSharing and discover sentry-peers over the P2P network (§6.1)
 * @param peerShareAmount how many addresses to request per PeerSharing round (0–255)
 * @param peerShareIntervalMillis how often to ask a connected peer for more addresses
 */
public record CaptureConfig(
    CapturePolicy capturePolicy,
    BlockPolicy blockPolicy,
    boolean computeTxId,
    long reconnectBackoffMillis,
    boolean peerSharing,
    int peerShareAmount,
    long peerShareIntervalMillis) {

  private static final int DEFAULT_SHARE_AMOUNT = 10;
  private static final long DEFAULT_SHARE_INTERVAL_MILLIS = 60_000;

  /** The default light-body capture profile (P2P peer discovery on). */
  public static CaptureConfig lightBody() {
    return new CaptureConfig(
        CapturePolicy.bodiesNewLocal(),
        BlockPolicy.bodyFirstPeer(),
        false,
        2_000,
        true,
        DEFAULT_SHARE_AMOUNT,
        DEFAULT_SHARE_INTERVAL_MILLIS);
  }

  /** The cheapest ids-only / headers-only profile (P2P peer discovery on). */
  public static CaptureConfig lightId() {
    return new CaptureConfig(
        CapturePolicy.idsOnly(),
        BlockPolicy.headersOnly(),
        false,
        2_000,
        true,
        DEFAULT_SHARE_AMOUNT,
        DEFAULT_SHARE_INTERVAL_MILLIS);
  }

  /**
   * Global-dedup profile: ids everywhere, but a body is fetched only if the fleet doesn't already
   * have it (the coordinator's bloom) and is pushed straight to R2 — each unique body once
   * fleet-wide (lode/plan/bean-sentry-coordinator.md). Needs the coordinator wired in the agent.
   */
  public static CaptureConfig globalDedup() {
    return new CaptureConfig(
        CapturePolicy.globalDedup(),
        BlockPolicy.bodyFirstPeer(),
        false,
        2_000,
        true,
        DEFAULT_SHARE_AMOUNT,
        DEFAULT_SHARE_INTERVAL_MILLIS);
  }
}
