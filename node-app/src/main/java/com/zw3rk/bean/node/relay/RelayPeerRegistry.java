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

import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * The relay-side inbound-peer registry — the DIRECT measurement of #89. It consumes the exact peer
 * labels {@link com.zw3rk.bean.network.protocols.relay.RelayServer} hands to its
 * connect/disconnect callbacks ({@code "inbound:" + remoteSocketAddress}) and answers the one
 * retire-socat readiness question: how many DISTINCT <em>real external</em> peers (actual pools)
 * are pulling on the public fan-out port right now, versus how many are just our own fly-6PN swarm
 * siblings.
 *
 * <p><b>External vs internal classification.</b> On the fly relay app the sibling machines follow
 * each other over the fly 6PN private network, whose addresses live in the {@code fdaa::/16} ULA
 * range — so a peer label containing {@code fdaa:} is an <em>internal</em> swarm sibling, and
 * everything else (a public IPv4/IPv6 pool, or a loopback peer arriving through the socat/SSH
 * forwarder) is a <em>real external</em> peer. This is exactly the "0 external peers" signal that
 * told us the relay was a dead-end (see {@code lode/plan/relay-metrics-tracking.md} §B).
 *
 * <p><b>Distinct counting.</b> A single pool may open several connections; the external/internal
 * counts are of DISTINCT source hosts (the ephemeral source port is stripped), while {@code
 * activeConnections} is the raw live-connection total. The classification and host-key derivation
 * ({@link #isInternal}, {@link #hostKey}) are static + side-effect-free so the band-aid sampler and
 * the observatory can align on the identical rule.
 *
 * <p><b>Thread-safety.</b> {@code RelayServer} fires its callbacks from many per-connection virtual
 * threads, so the small bookkeeping maps are confined behind {@code lock}; each callback and each
 * {@link #snapshot()} is a short critical section. {@link Snapshot} is an immutable value carried
 * out of the lock.
 */
public final class RelayPeerRegistry {

  /** The fly 6PN ULA prefix marker — a peer address in {@code fdaa::/16} is a swarm sibling. */
  private static final String FLY_6PN_MARKER = "fdaa:";

  private final Object lock = new Object();

  // host key → number of live connections from that host (>0 while the host is connected).
  private final Map<String, Integer> connectionsByHost = new HashMap<>();
  // host key → true when internal (fly-6PN sibling). Cached so snapshot() need not re-parse.
  private final Map<String, Boolean> internalByHost = new HashMap<>();
  // #96: the full connection LABELS (with the ephemeral port, so per-connection) whose ChainSync is
  // currently PARKED AT THE TIP — the peer has caught up and is awaiting the next block. This is
  // the
  // true #89 signal: an external peer parked at the served tip is following us in real time (not
  // merely mid-catch-up), so `ext-parked` is the sharpest retire-socat readiness number. Fed by the
  // per-peer reader's onAwaitTip/onTipAvailable hooks; a label is also dropped on disconnect.
  private final Set<String> parkedLabels = new HashSet<>();
  // Total live connections (counts every connection, including duplicates from one host).
  private int activeConnections;

  /** Register a peer that just finished the handshake and started serving (a connect callback). */
  public void onConnect(String peerLabel) {
    String host = hostKey(peerLabel);
    boolean internal = isInternal(peerLabel);
    synchronized (lock) {
      connectionsByHost.merge(host, 1, Integer::sum);
      internalByHost.putIfAbsent(host, internal);
      activeConnections++;
    }
  }

  /** Unregister a peer whose connection tore down (a disconnect callback). Never goes negative. */
  public void onDisconnect(String peerLabel) {
    String host = hostKey(peerLabel);
    synchronized (lock) {
      // Drop any parked mark for this exact connection (a peer that dropped while parked at tip).
      parkedLabels.remove(peerLabel);
      Integer count = connectionsByHost.get(host);
      if (count == null) {
        return; // an unmatched disconnect (never registered) — a no-op, not an underflow
      }
      if (count <= 1) {
        connectionsByHost.remove(host);
        internalByHost.remove(host);
      } else {
        connectionsByHost.put(host, count - 1);
      }
      if (activeConnections > 0) {
        activeConnections--;
      }
    }
  }

  /**
   * Mark this connection as PARKED AT THE TIP — its ChainSync has caught up to the served tip and
   * is awaiting the next block (the per-peer reader's {@code onAwaitTip} hook). Keyed by the full
   * connection label so two connections from one host are tracked independently.
   */
  public void onParked(String peerLabel) {
    synchronized (lock) {
      parkedLabels.add(peerLabel);
    }
  }

  /** The park wait ended (chain grew, or the peer disconnected) — no longer parked at the tip. */
  public void onUnparked(String peerLabel) {
    synchronized (lock) {
      parkedLabels.remove(peerLabel);
    }
  }

  /** An immutable, point-in-time count of the inbound surface for one heartbeat. */
  public Snapshot snapshot() {
    synchronized (lock) {
      int external = 0;
      int internal = 0;
      for (boolean isInternal : internalByHost.values()) {
        if (isInternal) {
          internal++;
        } else {
          external++;
        }
      }
      // #96: distinct EXTERNAL hosts that have at least one connection parked at the served tip —
      // the sharpest #89 signal (real pools following us in real time, not just mid-catch-up). A
      // swarm sibling parked at the tip is internal, so it never counts here; a parked external
      // peer
      // counts once regardless of how many of its connections are parked.
      Set<String> externalParkedHosts = new HashSet<>();
      for (String label : parkedLabels) {
        if (!isInternal(label)) {
          externalParkedHosts.add(hostKey(label));
        }
      }
      return new Snapshot(externalParkedHosts.size(), external, internal, activeConnections);
    }
  }

  /**
   * The inbound surface at a moment.
   *
   * @param externalParkedPeers distinct real external peers currently PARKED AT THE TIP (caught up,
   *     awaiting the next block) — the sharpest retire-socat readiness number
   * @param externalPeers distinct real external peers (non-{@code fdaa:}) currently connected — the
   *     retire-socat readiness number
   * @param internalPeers distinct fly-6PN swarm siblings ({@code fdaa:}) currently connected
   * @param activeConnections total live inbound connections (duplicates from one host counted)
   */
  public record Snapshot(
      int externalParkedPeers, int externalPeers, int internalPeers, int activeConnections) {}

  /**
   * Classify a peer label as an internal fly-6PN swarm sibling. True iff the address is in the fly
   * 6PN ULA range {@code fdaa::/16} (the label carries the literal IPv6 address, so the {@code
   * fdaa:} marker with its trailing colon cannot collide with a port or a hostname).
   * Case-insensitive because IPv6 literals may be rendered upper- or lower-case.
   */
  static boolean isInternal(String peerLabel) {
    return peerLabel != null && peerLabel.toLowerCase(Locale.ROOT).contains(FLY_6PN_MARKER);
  }

  /**
   * Derive the distinct-peer host key from a {@code RelayServer} peer label ({@code "inbound:" +
   * remoteSocketAddress}). The remote-socket-address rendering is {@code [hostname]/<literal-ip>:
   * <port>}; we keep the literal IP after the last {@code '/'} and drop the trailing {@code :port}
   * (the port is always numeric and after the last colon, so this is unambiguous for both IPv4 and
   * an unbracketed IPv6 literal). Malformed labels are returned as-is rather than throwing — a
   * heartbeat must never fault on an odd label.
   */
  static String hostKey(String peerLabel) {
    if (peerLabel == null) {
      return "";
    }
    String s = peerLabel;
    int prefix = s.indexOf("inbound:");
    if (prefix >= 0) {
      s = s.substring(prefix + "inbound:".length());
    }
    int slash = s.lastIndexOf('/'); // "hostname/1.2.3.4" or "/127.0.0.1" → keep the literal IP
    if (slash >= 0) {
      s = s.substring(slash + 1);
    }
    int colon = s.lastIndexOf(':'); // strip the ephemeral :port (numeric, after the last colon)
    if (colon > 0 && isAllDigits(s, colon + 1)) {
      s = s.substring(0, colon);
    }
    return s;
  }

  /** True when {@code s} from index {@code from} to its end is non-empty and all ASCII digits. */
  private static boolean isAllDigits(String s, int from) {
    if (from >= s.length()) {
      return false;
    }
    for (int i = from; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < '0' || c > '9') {
        return false;
      }
    }
    return true;
  }
}
