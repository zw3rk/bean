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
package com.zw3rk.bean.sentry.agent;

import com.zw3rk.bean.sentry.protocol.CaptureConfig;
import com.zw3rk.bean.sentry.protocol.Network;
import com.zw3rk.bean.sentry.protocol.PeerAddress;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Properties;

/**
 * The edge agent's configuration, loaded from a Java {@code .properties} file (no YAML dependency —
 * the edge stays minimal). Every key has a sensible default so a minimal config need only set
 * {@code sensor.id}, {@code network}, and {@code peers}. See {@code
 * config/sentry.properties.example}.
 *
 * @param sensorId stable sensor identity
 * @param network the Cardano network
 * @param profile capture profile name ("light-body" | "light-id")
 * @param peers the peers to follow
 * @param spoolDir where the durable upload queue lives
 * @param outDir where the local uploader writes captured events/objects
 * @param hmacSecret the daily HMAC secret for peer-id privacy (never uploaded)
 * @param hmacKeyId identifier of the current HMAC key
 * @param eventSegmentBytes event-spool segment rotation size
 * @param eventMaxBytes event-spool byte cap
 * @param rawSegmentBytes raw-spool segment rotation size
 * @param rawMaxBytes raw-spool byte cap
 * @param reconnectBackoffMillis pause before reconnecting a dropped peer
 * @param connectTimeoutMillis TCP connect timeout
 * @param uploadIntervalMillis how often the uploader drains the spools
 * @param clockErrorBoundMicros reported wall-clock error bound
 * @param computeTxId compute the Cardano txid at the edge (default off; central recomputes)
 * @param peerSharing discover sentry-peers over the P2P network via PeerSharing (default on)
 * @param peerShareAmount addresses to request per PeerSharing round
 * @param peerShareIntervalMillis how often to ask a connected peer for more addresses
 * @param targetPeers how many peers to follow concurrently (the {@code peers} list seeds discovery)
 * @param collectorUrl bean-sentry-ingest base URL; when empty the local-dir uploader is used
 * @param collectorToken optional bearer token for the collector
 * @param collectorMaxBatchBytes byte cap per upload batch (keeps under the server's body limit)
 */
public record SentryConfig(
    String sensorId,
    Network network,
    String profile,
    List<PeerAddress> peers,
    Path spoolDir,
    Path outDir,
    byte[] hmacSecret,
    String hmacKeyId,
    long eventSegmentBytes,
    long eventMaxBytes,
    long rawSegmentBytes,
    long rawMaxBytes,
    long reconnectBackoffMillis,
    int connectTimeoutMillis,
    long uploadIntervalMillis,
    long clockErrorBoundMicros,
    boolean computeTxId,
    boolean peerSharing,
    int peerShareAmount,
    long peerShareIntervalMillis,
    int targetPeers,
    String collectorUrl,
    String collectorToken,
    long collectorMaxBatchBytes,
    String coordinatorUrl,
    String coordinatorToken,
    long bloomRefreshIntervalMillis) {

  /** The {@link CaptureConfig} this config's profile selects. */
  public CaptureConfig captureConfig() {
    CaptureConfig base =
        switch (profile) {
          case "light-id" -> CaptureConfig.lightId();
          case "global-dedup" -> CaptureConfig.globalDedup();
          default -> CaptureConfig.lightBody();
        };
    return new CaptureConfig(
        base.capturePolicy(),
        base.blockPolicy(),
        computeTxId,
        reconnectBackoffMillis,
        peerSharing,
        peerShareAmount,
        peerShareIntervalMillis);
  }

  /** Load from a {@code .properties} file, applying defaults for any unset key. */
  public static SentryConfig load(Path file) {
    Properties p = new Properties();
    try (var in = Files.newInputStream(file)) {
      p.load(in);
    } catch (IOException e) {
      throw new UncheckedIOException("loading sentry config " + file, e);
    }
    return fromProperties(p);
  }

  /** Build from already-parsed properties (so tests need not touch the filesystem). */
  public static SentryConfig fromProperties(Properties p) {
    String sensorId = p.getProperty("sensor.id", "sentry-local");
    // network = a tag (any label); network.magic pairs with it for custom nets (leios/devnets).
    String networkTag = p.getProperty("network", "preview");
    String magicStr = p.getProperty("network.magic");
    Network network =
        Network.resolve(
            networkTag,
            magicStr == null
                ? java.util.OptionalLong.empty()
                : java.util.OptionalLong.of(Long.parseLong(magicStr.trim())));
    String profile = p.getProperty("profile", "light-body");
    List<PeerAddress> peers = parsePeers(p.getProperty("peers", ""));
    Path spoolDir = Path.of(p.getProperty("spool.dir", "sentry-data/spool"));
    Path outDir = Path.of(p.getProperty("out.dir", "sentry-data/out"));
    byte[] hmac =
        p.getProperty("hmac.secret", "bean-sentry-default-secret").getBytes(StandardCharsets.UTF_8);
    String hmacKeyId = p.getProperty("hmac.key.id", "default");
    return new SentryConfig(
        sensorId,
        network,
        profile,
        peers,
        spoolDir,
        outDir,
        hmac,
        hmacKeyId,
        longProp(p, "event.segment.bytes", 8L << 20),
        longProp(p, "event.max.bytes", 512L << 20),
        longProp(p, "raw.segment.bytes", 16L << 20),
        longProp(p, "raw.max.bytes", 4L << 30),
        longProp(p, "reconnect.backoff.millis", 2_000),
        (int) longProp(p, "connect.timeout.millis", 10_000),
        longProp(p, "upload.interval.millis", 5_000),
        longProp(p, "clock.error.bound.micros", 5_000),
        Boolean.parseBoolean(p.getProperty("compute.txid", "false")),
        Boolean.parseBoolean(p.getProperty("peer.sharing", "true")),
        (int) longProp(p, "peer.share.amount", 10),
        longProp(p, "peer.share.interval.millis", 60_000),
        (int) longProp(p, "target.peers", 10),
        p.getProperty("collector.url", "").trim(),
        p.getProperty("collector.token", "").trim(),
        longProp(p, "collector.max.batch.bytes", 16L << 20),
        p.getProperty("coordinator.url", "").trim(),
        p.getProperty("coordinator.token", "").trim(),
        longProp(p, "bloom.refresh.interval.millis", 60_000));
  }

  private static List<PeerAddress> parsePeers(String csv) {
    List<PeerAddress> out = new ArrayList<>();
    for (String entry : csv.split(",")) {
      String s = entry.trim();
      if (s.isEmpty()) {
        continue;
      }
      int colon = s.lastIndexOf(':');
      if (colon <= 0) {
        throw new IllegalArgumentException("peer must be host:port, got '" + s + "'");
      }
      out.add(new PeerAddress(s.substring(0, colon), Integer.parseInt(s.substring(colon + 1))));
    }
    return out;
  }

  private static long longProp(Properties p, String key, long dflt) {
    String v = p.getProperty(key);
    return v == null ? dflt : Long.parseLong(v.trim());
  }
}
