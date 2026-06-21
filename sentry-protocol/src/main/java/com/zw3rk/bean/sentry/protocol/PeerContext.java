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

import java.util.UUID;

/**
 * The per-connection, privacy-safe peer identity stamped onto every event captured on a link: a
 * fresh {@code connectionId} (so events on one connection group together) and the peer's {@link
 * PeerHmac} (never a raw IP). Built once per dial.
 *
 * <p>The {@code geo} + {@code sensorRegion} fields carry the coarse, privacy-safe location labels
 * resolved <b>at dial</b> from the raw host — <em>before that host is discarded</em> (Workstream B;
 * lode/plan/bean-sentry-enrichment-design.md §B). This is the natural plug point: {@link #forPeer}
 * already has the raw host in-memory to compute the HMAC, so it resolves the coarse label in the
 * same breath and the raw host still never leaves the process. Emit points read {@link #geo()} /
 * {@link #sensorRegion()} onto the {@code peer_handshake_complete} {@code PeerEvent} only — never
 * the raw host.
 *
 * @param connectionId unique per connection
 * @param peerIdHmac HMAC of the peer address (design §8)
 * @param peerHmacKeyId which daily key produced {@code peerIdHmac}
 * @param network the network tag this connection speaks (a connection speaks exactly one) — so an
 *     event is tagged with its <em>connection's</em> network, letting one sensor capture many
 *     networks into one spool (lode/plan/bean-sentry-multi-network.md)
 * @param networkMagic the network magic of this connection
 * @param geo coarse, privacy-safe geo/ASN labels resolved from the raw host at dial (ASN + org +
 *     2-letter country only; {@link GeoResolver.GeoData#UNKNOWN} when unresolved)
 * @param sensorRegion the sensor's own coarse region label (e.g. a fly.io region), "" if unset
 */
public record PeerContext(
    String connectionId,
    String peerIdHmac,
    String peerHmacKeyId,
    String network,
    long networkMagic,
    GeoResolver.GeoData geo,
    String sensorRegion) {

  public PeerContext {
    geo = geo == null ? GeoResolver.GeoData.UNKNOWN : geo;
    sensorRegion = sensorRegion == null ? "" : sensorRegion;
  }

  /**
   * A peerless context for sensor-local events (e.g. health) — network falls back to the identity.
   */
  public static final PeerContext NONE =
      new PeerContext("", "", "", "", 0L, GeoResolver.GeoData.UNKNOWN, "");

  /**
   * The historical 5-field shape (no geo enrichment) — defaults {@code geo} to UNKNOWN and {@code
   * sensorRegion} to "". Kept so existing construction/test sites compile unchanged.
   */
  public PeerContext(
      String connectionId,
      String peerIdHmac,
      String peerHmacKeyId,
      String network,
      long networkMagic) {
    this(
        connectionId,
        peerIdHmac,
        peerHmacKeyId,
        network,
        networkMagic,
        GeoResolver.GeoData.UNKNOWN,
        "");
  }

  /** Build a context for a freshly-dialled peer on {@code network}, computing its HMAC. */
  public static PeerContext forPeer(
      String network, String host, int port, long magic, byte[] dailySecret, String hmacKeyId) {
    return forPeer(network, host, port, magic, dailySecret, hmacKeyId, GeoResolver.NONE, "");
  }

  /**
   * Build a context for a freshly-dialled peer, computing its HMAC <em>and</em> resolving the
   * coarse geo/ASN labels from {@code host} (Workstream B). The raw {@code host} is used here to
   * derive the HMAC and the coarse label, then discarded — only the HMAC + the coarse {@link
   * GeoResolver.GeoData} (ASN + org + country) leave this method, never the host itself.
   */
  public static PeerContext forPeer(
      String network,
      String host,
      int port,
      long magic,
      byte[] dailySecret,
      String hmacKeyId,
      GeoResolver geo,
      String sensorRegion) {
    return new PeerContext(
        UUID.randomUUID().toString(),
        PeerHmac.of(dailySecret, host, port, magic),
        hmacKeyId,
        network,
        magic,
        geo == null ? GeoResolver.GeoData.UNKNOWN : geo.resolve(host),
        sensorRegion == null ? "" : sensorRegion);
  }
}
