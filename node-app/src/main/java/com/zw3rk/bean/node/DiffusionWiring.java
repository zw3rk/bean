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

import com.zw3rk.bean.network.protocols.keepalive.RttTracker;

/**
 * Diffusion-telemetry wiring for {@link FullNodeMain}: the three shared instances every serve path
 * (relay egress, inbound {@code RelayServer}, the multi-peer follower's outbound duplex, and the
 * producer→relay egress) feed with announce/pull timings — the consumer registry (#48), the shared
 * per-peer KeepAlive RTT tracker (#49/#170), and the {@link DiffusionTracker} (perf D10) that joins
 * them into {@code forge-diffusion.csv}. Extracted verbatim from the composition root (REUSE-3,
 * 2026-07-13 deep review); the objects and their wiring are exactly as they were inline.
 */
final class DiffusionWiring {
  private DiffusionWiring() {}

  /**
   * The shared diffusion-telemetry parts. All three are shared instances used by every serve path
   * below the composition root; kept together so the wiring order (registry + RTT before the
   * tracker that reads them) is expressed once.
   */
  record Telemetry(ConsumerRegistry consumers, RttTracker rtt, DiffusionTracker tracker) {}

  /**
   * Construct the diffusion-telemetry parts. Pure construction — no I/O, no ordering side effects
   * beyond the (registry, RTT) → tracker read dependency. The registry keys every consumer by
   * connection/session id (never the source IP: the reverse-SSH tunnel makes every inbound peer
   * 127.0.0.1); the tracker samples the registry's parked-at-tip count at each forge for the {@code
   * ready_consumers} column and reads the RTT tracker for the {@code rtt_ms} column.
   */
  static Telemetry build(String network) {
    ConsumerRegistry consumers = new ConsumerRegistry();
    // #170 (Lat-2): ONE shared per-peer KeepAlive RttTracker (#49) so the DiffusionTracker can READ
    // the RTT the multi-peer follower records on each outbound dial — decomposing the forge→pull
    // gap
    // into network RTT vs the peer's fetch-decision latency without any new measurement. The RTT
    // view
    // maps a puller's connection LABEL (e.g. "outbound:1.2.3.4:3001") to the tracker key (the raw
    // host:port the prover recorded under) by dropping the scheme prefix; a peer with no probed
    // sample (an inbound responder-side peer, or the relay egress) yields Double.NaN ⇒ a blank
    // rtt_ms in forge-pull-detail-<net>.csv.
    RttTracker sharedRtt = new RttTracker();
    DiffusionTracker diffusion =
        new DiffusionTracker(
            consumers::parkedAtTipCount,
            label ->
                sharedRtt
                    .smoothed(stripPeerScheme(label))
                    .map(d -> d.toNanos() / 1e6)
                    .orElse(Double.NaN),
            network);
    return new Telemetry(consumers, sharedRtt, diffusion);
  }

  /**
   * #170: map a consumer/serve-path LABEL to the {@code RttTracker} key. The serve paths tag a peer
   * as {@code "<scheme>:<address>"} (e.g. {@code "outbound:1.2.3.4:3001"}, {@code
   * "relay-egress:1.2.3.4:4001"}, {@code "inbound:/127.0.0.1:40001"}), while the multi-peer
   * follower records each outbound dial's KeepAlive RTT keyed by the raw {@code host:port} address.
   * The scheme is the token before the first colon (an address's own colons come later), so
   * dropping it yields the tracker key — an exact match for {@code outbound:} peers; other schemes
   * have no recorded RTT and simply miss (blank rtt_ms), which is the honest result.
   */
  static String stripPeerScheme(String label) {
    if (label == null) {
      return "";
    }
    int colon = label.indexOf(':');
    return colon < 0 ? label : label.substring(colon + 1);
  }
}
