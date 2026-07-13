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
import com.zw3rk.bean.sentry.protocol.SentryInbound;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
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
 * @param readTimeoutMillis steady-state per-connection read timeout (a sentry KeepAlives every 20
 *     s, so it sheds a dead peer faster than the mux's node-sized 135 s default)
 * @param seenTxMax per-network recent-txid LRU size — the only sizeable heap cache. It just avoids
 *     re-fetching a body seen within a short window (the fleet bloom does the real dedup), so a
 *     pipe keeps it small (~72 B/entry); default 128 Ki ≈ ~9 MB/network
 * @param seenBlockMax per-network recent block-hash LRU size (block hashes are low-volume)
 * @param advertiseV4 our public IPv4 to advertise over PeerSharing (so peers dial our inbound), or
 *     empty
 * @param advertiseV6 our public IPv6 to advertise over PeerSharing, or empty
 * @param outboundPeerselection drive outbound capture through master's PeerSelectionLoop
 *     (PeerSelectionOutbound) instead of the SentryFollower/PeerPool/governor (default off; the
 *     staged cutover for sentry-outbound-on-peerselection.md)
 * @param inboundMaxConnections global inbound connection cap per network (SENTRY-3) — tier-
 *     appropriate, far below the node-sized 256, so the un-shed inbound capture path cannot OOM the
 *     memory-shed microVM; default {@link SentryInbound#DEFAULT_MAX_INBOUND_CONNECTIONS}
 * @param region the sensor's own coarse region label (e.g. a fly.io region) emitted as {@code
 *     sensor_region} on peer_handshake_complete (Workstream B); from the {@code region} property or
 *     the {@code SENTRY_REGION} env, "" if unset (privacy-safe — coarse region only)
 * @param networks the networks to follow — one {@link NetworkUnit} per network; the first is the
 *     primary ({@code network}/{@code peers}/{@code targetPeers} mirror it) and drives the sensor
 *     identity (lode/plan/bean-sentry-multi-network.md)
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
    long bloomRefreshIntervalMillis,
    long readTimeoutMillis,
    int seenTxMax,
    int seenBlockMax,
    String advertiseV4,
    String advertiseV6,
    boolean outboundPeerselection,
    int inboundMaxConnections,
    String region,
    List<NetworkUnit> networks) {

  /**
   * One network the sentry follows: its {@link Network}, seed peers, target follow-count, and
   * inbound capture port ({@code 0} ⇒ no inbound listener — outbound-only for this network). The
   * inbound port is where peers <em>dial us</em> to push their mempool (the dialer-pushes
   * direction).
   */
  public record NetworkUnit(
      Network network, List<PeerAddress> peers, int targetPeers, int inboundPort) {}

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
    String profile = p.getProperty("profile", "light-body");
    Path spoolDir = Path.of(p.getProperty("spool.dir", "sentry-data/spool"));
    Path outDir = Path.of(p.getProperty("out.dir", "sentry-data/out"));
    byte[] hmac = resolveHmacSecret(p);
    String hmacKeyId = p.getProperty("hmac.key.id", "default");
    int defaultTarget = (int) longProp(p, "target.peers", 10);

    // One or many networks; the first is the primary (mirrored into network/peers/targetPeers and
    // used for the sensor identity + sensor-local event tagging).
    List<NetworkUnit> networks = parseNetworks(p, defaultTarget);
    NetworkUnit primary = networks.get(0);

    return new SentryConfig(
        sensorId,
        primary.network(),
        profile,
        primary.peers(),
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
        primary.targetPeers(),
        p.getProperty("collector.url", "").trim(),
        p.getProperty("collector.token", "").trim(),
        longProp(p, "collector.max.batch.bytes", 16L << 20),
        p.getProperty("coordinator.url", "").trim(),
        p.getProperty("coordinator.token", "").trim(),
        longProp(p, "bloom.refresh.interval.millis", 60_000),
        longProp(p, "read.timeout.millis", 60_000),
        (int) longProp(p, "seen.tx.max", 131_072), // ~9 MB/network; the bloom does the real dedup
        (int) longProp(p, "seen.block.max", 4_096),
        p.getProperty("advertise.v4", "").trim(),
        p.getProperty("advertise.v6", "").trim(),
        Boolean.parseBoolean(p.getProperty("outbound.peerselection", "false")),
        (int)
            longProp(
                p, "inbound.max.connections", SentryInbound.DEFAULT_MAX_INBOUND_CONNECTIONS),
        regionFrom(p),
        networks);
  }

  /**
   * The sensor's own coarse region label (Workstream B {@code sensor_region}): the {@code region}
   * property if set, else the {@code SENTRY_REGION} environment variable (the natural source on a
   * fly.io / containerised deploy), else "". Coarse region only — never a finer location.
   */
  private static String regionFrom(Properties p) {
    String fromProp = p.getProperty("region", "").trim();
    if (!fromProp.isEmpty()) {
      return fromProp;
    }
    String env = System.getenv("SENTRY_REGION");
    return env == null ? "" : env.trim();
  }

  /** The publicly-known literal the agent used to fall back to — never use it (SENTRY-5). */
  private static final String KNOWN_INSECURE_HMAC = "bean-sentry-default-secret";

  /**
   * Resolve the peer-id HMAC secret (SENTRY-5). Never fall back to a publicly-known literal: anyone
   * who knows it can HMAC any IP and de-anonymise the published {@code peer_id_hmac}, defeating
   * peer-id anonymisation fleet-wide. When {@code hmac.secret} is unset, blank, or the old public
   * default, generate a random per-boot secret instead and warn loudly — privacy is preserved (the
   * secret is unknown to attackers), degrading gracefully to no cross-sensor/-boot correlation until
   * a shared {@code hmac.secret} is set fleet-wide (the fly entrypoint injects {@code
   * SENTRY_HMAC_SECRET} from {@code fly secrets}). An explicitly configured secret flows through
   * verbatim.
   */
  private static byte[] resolveHmacSecret(Properties p) {
    String configured = p.getProperty("hmac.secret");
    if (configured != null && !configured.isBlank() && !configured.equals(KNOWN_INSECURE_HMAC)) {
      return configured.getBytes(StandardCharsets.UTF_8);
    }
    byte[] random = new byte[32];
    new SecureRandom().nextBytes(random);
    System.err.println(
        "bean-sentry: hmac.secret unset — using a random per-boot secret; peer-id correlation across"
            + " sensors/reboots is DISABLED until SENTRY_HMAC_SECRET is set fleet-wide (SENTRY-5:"
            + " refusing the publicly-known default that would defeat anonymisation)");
    return random;
  }

  /**
   * Parse the network units. Multi-network when {@code networks = a,b,c} is set ({@code
   * <net>.peers}, {@code <net>.magic}, {@code <net>.target.peers} per entry); otherwise a single
   * unit from the legacy {@code network}/{@code peers}/{@code target.peers}.
   */
  private static List<NetworkUnit> parseNetworks(Properties p, int defaultTarget) {
    List<NetworkUnit> units = new ArrayList<>();
    String multi = p.getProperty("networks", "").trim();
    if (!multi.isEmpty()) {
      for (String entry : multi.split(",")) {
        String tag = entry.trim();
        if (tag.isEmpty()) {
          continue;
        }
        units.add(
            new NetworkUnit(
                resolveNetwork(tag, p.getProperty(tag + ".magic")),
                parsePeers(p.getProperty(tag + ".peers", "")),
                (int) longProp(p, tag + ".target.peers", defaultTarget),
                (int) longProp(p, tag + ".inbound.port", 0)));
      }
    }
    if (units.isEmpty()) {
      units.add(
          new NetworkUnit(
              resolveNetwork(p.getProperty("network", "preview"), p.getProperty("network.magic")),
              parsePeers(p.getProperty("peers", "")),
              defaultTarget,
              (int) longProp(p, "inbound.port", 0)));
    }
    return units;
  }

  private static Network resolveNetwork(String tag, String magicStr) {
    return Network.resolve(
        tag,
        magicStr == null ? OptionalLong.empty() : OptionalLong.of(Long.parseLong(magicStr.trim())));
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
