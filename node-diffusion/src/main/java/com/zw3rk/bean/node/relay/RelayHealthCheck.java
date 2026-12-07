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
package com.zw3rk.bean.node.relay;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import java.net.InetAddress;
import java.time.Duration;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * Self-health probe for a pool's <b>registered relays</b>. Diffusion of a forged block depends
 * entirely on peers being able to reach <em>our</em> relay and pull from it (N2N is pull-based —
 * see {@code lode/research/ouroboros-network/block-diffusion-and-pull-trigger.md}); if the address
 * a pool advertises on-chain is unreachable, or the inbound path does not actually terminate at our
 * node, every forged block silently orphans. This probe makes that observable from inside the node.
 *
 * <p>For one registered relay endpoint it: opens a TCP connection, completes the N2N
 * <b>handshake</b> (proving the endpoint is reachable and speaks our protocol on our network
 * magic), then runs one ChainSync <b>findIntersect</b> on our current tip. A relay that returns
 * {@code IntersectFound} at our tip <em>carries our chain</em> — and when the node probes its own
 * registered address, that round-trips out over the public relay and back to the network-protocols
 * relay server, so a found intersect is an end-to-end proof that the public inbound path reaches
 * this very node. The reply's tip also tells us how far the relay itself is synced.
 *
 * <p>Pure-ish and side-effect-free per call (one short-lived connection, always closed); never
 * throws — every failure becomes a {@link Result} so a self-check loop keeps running.
 */
public final class RelayHealthCheck {

  private RelayHealthCheck() {}

  /** A neutral, dialable relay descriptor; ledger registration values adapt to this at the node. */
  public sealed interface Endpoint permits Host, Address, Srv {}

  public record Host(String dnsName, int port) implements Endpoint {}

  public record Address(byte[] ip, int port) implements Endpoint {
    public Address {
      ip = ip.clone();
    }

    @Override
    public byte[] ip() {
      return ip.clone();
    }
  }

  public record Srv(String dnsName) implements Endpoint {}

  /**
   * Outcome of probing one registered relay endpoint of one of our pools. {@code tipHashHex} is the
   * relay-reported tip's block hash (lower-case hex; {@code ""} when unreachable or the reported
   * tip is the origin) and {@code tipBlockNo} its block number ({@code -1} when unknown) — together
   * with {@code relayTipSlot} these are the {@code [slot, hash]} + blockNo that let a fleet-wide
   * caller detect a <b>fork</b> (same blockNo, different hash) rather than just a lag (different
   * slot).
   */
  public record Result(
      String pool,
      String poolId,
      String endpoint,
      boolean reachable,
      int version,
      boolean carriesOurChain,
      long relayTipSlot,
      String tipHashHex,
      long tipBlockNo,
      long latencyMillis,
      String detail) {

    /** A one-line, emoji-tagged summary for the node log. */
    public String describe() {
      String status =
          !reachable ? "✗ UNREACHABLE" : carriesOurChain ? "✓ reaches us" : "⚠ no-our-tip";
      return String.format(
          "🩺 [relay] %s %-22s %s (v%d, %dms%s) — %s",
          pool,
          endpoint,
          status,
          version,
          latencyMillis,
          relayTipSlot >= 0 ? ", relay tip slot " + relayTipSlot : "",
          detail);
    }
  }

  /**
   * The TCP connect timeout for a probe budget: at least 1 ms, because {@link Mux#connectTcp}
   * treats 0 as "no connect timeout" and a zero-duration probe would park forever (ZD227).
   */
  static int connectTimeoutMillis(Duration timeout) {
    return (int) Math.max(1L, Math.min(Integer.MAX_VALUE, saturatedNanos(timeout) / 1_000_000L));
  }

  /**
   * AD164/AD165: {@code d} in nanoseconds, saturated at a quarter of {@code Long.MAX_VALUE} so an
   * absurd configured timeout neither throws {@link ArithmeticException} nor overflows a deadline.
   */
  static long saturatedNanos(Duration d) {
    final long cap = Long.MAX_VALUE / 4;
    try {
      return Math.min(cap, d.toNanos());
    } catch (ArithmeticException e) {
      return d.isNegative() ? 0L : cap;
    }
  }

  /**
   * Probe one of {@code pool}'s registered {@code relay} endpoints against {@code ourTip}. Never
   * throws; {@code timeout} bounds the whole exchange. {@link Srv} endpoints are not dialed
   * directly (they need an SRV lookup) and report unreachable with a note.
   */
  public static Result probe(
      String pool,
      String poolId,
      Endpoint relay,
      long networkMagic,
      Point ourTip,
      Duration timeout) {
    Optional<String[]> endpoint = hostPort(relay);
    if (endpoint.isEmpty()) {
      return new Result(
          pool,
          poolId,
          describeRelay(relay),
          false,
          0,
          false,
          -1,
          "",
          -1,
          0,
          "SRV relay — not probed");
    }
    String host = endpoint.get()[0];
    int port = Integer.parseInt(endpoint.get()[1]);
    String label = host + ":" + port;
    long start = System.nanoTime();
    long budgetNanos = Math.max(1L, saturatedNanos(timeout));
    long deadlineNanos = start + budgetNanos;
    try (Mux mux = Mux.connectTcp(host, port, connectTimeoutMillis(timeout))) {
      long hsRemaining = deadlineNanos - System.nanoTime();
      if (hsRemaining <= 0) {
        throw new MuxException("relay probe timeout exceeded");
      }
      HandshakeResult hs =
          HandshakeClient.negotiate(
              mux.channel(MiniProtocolId.HANDSHAKE),
              networkMagic,
              Handshake.MIN_VERSION,
              HandshakeClient.maxNegotiableVersion(),
              true,
              0,
              hsRemaining);
      if (!(hs instanceof HandshakeResult.Accepted accepted)) {
        return new Result(
            pool,
            poolId,
            label,
            false,
            0,
            false,
            -1,
            "",
            -1,
            millis(start),
            "handshake refused: " + hs);
      }
      // One ChainSync intersect on our tip: IntersectFound at our point ⇒ the relay carries our
      // chain (when probing our own registered address, the loop reached this node).
      long csRemaining = deadlineNanos - System.nanoTime();
      if (csRemaining <= 0) {
        throw new MuxException("relay probe timeout exceeded");
      }
      ChainSyncMessage reply =
          new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC), csRemaining)
              .findIntersect(List.of(ourTip));
      boolean carries =
          reply instanceof ChainSyncMessage.IntersectFound found && found.point().equals(ourTip);
      // The reply always carries the relay's own tip (whether or not it intersects ours) — keep
      // the full [slot, hash] + blockNo so a fleet-wide caller can tell a FORK (same blockNo,
      // different hash) apart from a mere lag (different slot, same branch).
      Optional<Tip> replyTip =
          switch (reply) {
            case ChainSyncMessage.IntersectFound f -> Optional.of(f.tip());
            case ChainSyncMessage.IntersectNotFound nf -> Optional.of(nf.tip());
            default -> Optional.empty();
          };
      long relayTipSlot = replyTip.map(t -> t.point().slotNo()).orElse(-1L);
      String tipHashHex = replyTip.map(t -> HexFormat.of().formatHex(t.point().hash())).orElse("");
      long tipBlockNo = replyTip.map(Tip::blockNo).orElse(-1L);
      String detail =
          carries
              ? "carries our tip (inbound path reaches this node)"
              : "reachable, but does not carry our tip yet";
      return new Result(
          pool,
          poolId,
          label,
          true,
          accepted.version(),
          carries,
          relayTipSlot,
          tipHashHex,
          tipBlockNo,
          millis(start),
          detail);
    } catch (Exception e) {
      String msg = e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
      return new Result(pool, poolId, label, false, 0, false, -1, "", -1, millis(start), msg);
    }
  }

  /** Map a {@link Relay} to a dialable {@code [host, port]}, or empty for SRV (needs a lookup). */
  static Optional<String[]> hostPort(Endpoint relay) {
    return switch (relay) {
      case Host h -> Optional.of(new String[] {h.dnsName(), Integer.toString(h.port())});
      case Address a -> {
        try {
          String ip = InetAddress.getByAddress(a.ip()).getHostAddress();
          yield Optional.of(new String[] {ip, Integer.toString(a.port())});
        } catch (Exception e) {
          yield Optional.empty();
        }
      }
      case Srv s -> Optional.empty();
    };
  }

  private static String describeRelay(Endpoint relay) {
    return switch (relay) {
      case Host h -> h.dnsName() + ":" + h.port();
      case Address a -> "ip:" + a.port();
      case Srv s -> "srv:" + s.dnsName();
    };
  }

  private static long millis(long startNanos) {
    return (System.nanoTime() - startNanos) / 1_000_000L;
  }
}
