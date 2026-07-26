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
 * How a forged block reaches the network — the serve path a {@link DiffusionObserver} event travels
 * over. A block can diffuse over more than one path at once; the node's diffusion tracker buckets
 * the timings so the forge PDF stays truthful as we retire the {@code socat} forwarder and lean on
 * the {@code bean-relays} fly app (see {@code lode/plan/relay-metrics-tracking.md} §A).
 *
 * <p>Only {@link #RELAY_EGRESS} is broken out in {@code forge-diffusion-<net>.csv} (the trailing
 * {@code relay_announce_ms}/{@code relay_n_pulls} columns); the two direct-peer paths ({@link
 * #SOCAT_INBOUND}, {@link #OUTBOUND_BIDIRECTIONAL}) share the legacy {@code announce_ms}/{@code
 * n_pulls} columns, so continuity with pre-A1 rows is preserved. The enum is finer-grained than the
 * CSV needs today so a later forge-outcome attribution pass (plan §D) can compute a dominant path
 * without a schema change.
 */
public enum DiffusionPath {

  /** An inbound peer pulling over the WG/socat forwarder — the {@code RelayServer} serve path. */
  SOCAT_INBOUND,

  /**
   * A peer syncing our chain over an outbound duplex connection we dialed (NAT-friendly, no inbound
   * listener) — the {@code MultiPeerFollower} / {@code NodeFollower} serve path.
   */
  OUTBOUND_BIDIRECTIONAL,

  /**
   * The {@code bean-relays} fly app being served our chain over the producer→relay upstream link
   * ({@code RelayUpstreamClient}, {@code :4001}/{@code :4002}). This is the egress that had no
   * diffusion hooks, so a relay-only forge logged {@code announce=blank,n_pulls=0} even though the
   * block landed — the gap A1 closes.
   */
  RELAY_EGRESS;

  /** True only for {@link #RELAY_EGRESS} — the single path broken out into its own CSV columns. */
  public boolean isRelayEgress() {
    return this == RELAY_EGRESS;
  }
}
