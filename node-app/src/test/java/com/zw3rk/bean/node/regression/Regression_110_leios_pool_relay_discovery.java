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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.Relay;
import com.zw3rk.bean.network.protocols.peerselection.DnsResolver;
import com.zw3rk.bean.network.protocols.peerselection.LedgerPeers.PoolRelays;
import com.zw3rk.bean.network.protocols.peerselection.Rational;
import com.zw3rk.bean.network.protocols.peerselection.RelayAccessPoint;
import com.zw3rk.bean.network.protocols.peersharing.PeerAddress;
import com.zw3rk.bean.node.p2p.GovernorPeerProvider;
import java.lang.foreign.MemorySegment;
import java.net.InetAddress;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * Regression for #110 / P1.3 (leios upstream diversity — see {@code
 * lode/plan/forge-adoption-diffusion-improvement-plan.md} §P1.3).
 *
 * <p><b>Symptom.</b> The magic-164 / Musashi leios producer's "multi-peer" follow can degenerate to
 * a SINGLE upstream: the on-chain Dijkstra pool-registration relays ARE parsed and fed to
 * ledger-peer discovery, but the discovery is stake-weighted ({@code sqrt(σ)}), and on a
 * from-genesis Dijkstra net the σ fold under-credits SPO stake (the P3.1 σ≈0 storm), so the sample
 * collapses to whichever pool carries the stake. With one upstream {@code bestCandidateBlockNo}
 * reflects only that hub, so if the hub lags/feeds a stale branch the producer has no corroborating
 * peer to reveal the canonical tip — the tip stays stale and the forge is born on a fork.
 *
 * <p><b>Fix.</b> An opt-in stake-INDEPENDENT diversity floor ({@code --ledger-peer-min-distinct N},
 * off by default so preview/preprod are byte-identical): after the stake-weighted sample the
 * all-ledger fill tops up from {@link
 * com.zw3rk.bean.network.protocols.peerselection.LedgerPeers#distinctRelays} until it holds
 * ≥N distinct upstreams, so a σ under-credit can no longer collapse the follow to one hub.
 *
 * <p>This test walks the WHOLE path with synthetic on-chain records: it decodes Dijkstra
 * pool-registration relay records with {@link Relay#decodeList} — the exact era-agnostic decoder
 * the Dijkstra cert path reuses (Dijkstra rejects cert tags 0/1 then delegates the surviving tags,
 * including pool_registration, to the Conway decoder), and the same one {@code
 * LedgerState.applyPoolRegister} populates {@code poolRelays} / the governor's {@code
 * LedgerPeerSource} from — then feeds the resulting pools (with the degenerate σ the leios fold
 * produces) into {@link GovernorPeerProvider} and asserts the floor yields ≥3 distinct upstreams
 * while the default (floor off) collapses to one.
 */
final class Regression_110_leios_pool_relay_discovery {

  // ---- CBOR relay-record helpers (conway.cddl relay grammar, unchanged in Dijkstra) ----------

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private static List<Relay> decodeRelays(String hexArray) {
    return Relay.decodeList(new CborReader(MemorySegment.ofArray(hex(hexArray))));
  }

  // ---- (a) the Dijkstra pool-registration relay record format decodes to a host:port set ------

  @Test
  void dijkstraPoolRegistrationRelayRecordDecodesToHostPortSet() {
    // A relays : [* relay] array mirroring what real Musashi SPOs register (ports 3010/3031 and the
    // literal IPs seen on the live magic-164 follow, e.g. 152.53.17.13:3010):
    //   1) single_host_addr ipv4 152.53.17.13 : 3010  -> 84 00 19 0bc2 44 9835110d f6
    //   2) single_host_name "relay.spo.io" : 3031      -> 83 01 19 0bd7 6c <"relay.spo.io">
    //   3) multi_host_name  "_svc.spo.io" (SRV)        -> 82 02 6b <"_svc.spo.io">
    String relays =
        "83"
            + "84 00 19 0bc2 44 9835110d f6"
            + "83 01 19 0bd7 6c 72656c61792e73706f2e696f"
            + "82 02 6b 5f7376632e73706f2e696f";
    List<Relay> decoded = decodeRelays(relays);

    assertEquals(3, decoded.size(), "all three relay arms decode");
    assertEquals(new Relay.Address(hex("9835110d"), 3010), decoded.get(0));
    assertEquals(new Relay.Host("relay.spo.io", 3031), decoded.get(1));
    assertEquals(new Relay.Srv("_svc.spo.io"), decoded.get(2));

    // The dialable host:port projection (single_host_addr → ip:port, single_host_name → dns:port;
    // the SRV multi_host_name carries no port and is not directly dialable).
    List<String> hostPorts = new ArrayList<>();
    for (Relay r : decoded) {
      switch (r) {
        case Relay.Address a -> hostPorts.add(ipv4(a.ip()) + ":" + a.port());
        case Relay.Host h -> hostPorts.add(h.dnsName() + ":" + h.port());
        case Relay.Srv s -> {
          /* SRV: no port on the record — skip */
        }
      }
    }
    assertEquals(List.of("152.53.17.13:3010", "relay.spo.io:3031"), hostPorts);
  }

  @Test
  void unknownFutureRelayArmIsSkippedNotFatal() {
    // Defensive / fail-soft on the moving Musashi CDDL: an unknown relay discriminant (5) is
    // consumed and ignored; a following valid single_host_name still decodes.
    List<Relay> decoded = decodeRelays("82 82 05 18 63 83 01 19 0bc2 62 6869");
    assertEquals(List.of(new Relay.Host("hi", 3010)), decoded);
  }

  // ---- (b) ledger-peer discovery yields ≥3 distinct upstreams from a multi-pool set ----------

  // Each pool declares a single_host_name relay; the fake resolver maps each domain to a distinct
  // public IPv4 so the discovered upstream set is deterministic and countable.
  private static final DnsResolver RESOLVER =
      relay -> {
        if (relay instanceof RelayAccessPoint.Domain d && d.name().startsWith("spo")) {
          int n = Integer.parseInt(d.name().substring(3, 4)); // "spoN.musashi" -> N
          return List.of(new PeerAddress.Ipv4(((long) n << 24) | n, 3010)); // N.0.0.N
        }
        return List.of();
      };

  /** Decode a synthetic Dijkstra single_host_name relay and map it to the governor's relay type. */
  private static RelayAccessPoint domainRelay(String name, int port) {
    // single_host_name = [1, port(uint16), dns_name] wrapped in a 1-element relays array.
    String dnsHex = toHex(name);
    String cbor =
        "81 83 01 19 " + String.format("%04x", port) + " " + tstrHeader(name) + " " + dnsHex;
    Relay r = decodeRelays(cbor).get(0);
    Relay.Host h = (Relay.Host) r; // the Dijkstra record decoded to a dialable A/AAAA host
    return new RelayAccessPoint.Domain(h.dnsName(), h.port());
  }

  private static List<PoolRelays> musashiPools() {
    // One σ=1 pool + three σ=0 pools — the leios from-genesis under-credit: only the first pool has
    // any draw probability under sqrt(σ) weighting, so the stake-weighted sample sees a single hub.
    return List.of(
        new PoolRelays(Rational.of(1, 1), List.of(domainRelay("spo1.musashi", 3001))),
        new PoolRelays(Rational.of(0, 1), List.of(domainRelay("spo2.musashi", 3010))),
        new PoolRelays(Rational.of(0, 1), List.of(domainRelay("spo3.musashi", 3010))),
        new PoolRelays(Rational.of(0, 1), List.of(domainRelay("spo4.musashi", 3010))));
  }

  @Test
  void discoveryYieldsAtLeastThreeDistinctUpstreamsWithTheFloor() {
    // Default (floor off) → the σ-collapsed sample resolves ONE ledger upstream.
    GovernorPeerProvider.GovernorPeers off =
        GovernorPeerProvider.governorPeers(
            List.of(), musashiPools(), RESOLVER, 8, 0, new Random(3));
    assertEquals(1, off.all().size(), "without the floor the follow degenerates to one upstream");

    // With --ledger-peer-min-distinct 5 → ≥3 (here all 4) distinct magic-164 SPO upstreams.
    GovernorPeerProvider.GovernorPeers floored =
        GovernorPeerProvider.governorPeers(
            List.of(), musashiPools(), RESOLVER, 8, 0, new Random(3), 5);
    assertTrue(
        floored.all().size() >= 3,
        "the diversity floor discovers ≥3 distinct SPO relays, was " + floored.all());
    assertTrue(floored.all().containsAll(off.all()), "the stake-weighted pick is retained");
  }

  // ---- (c) the preview/preprod path is unchanged (floor off is byte-identical) ---------------

  @Test
  void previewPreprodPathIsUnchangedWhenFloorOff() {
    List<PoolRelays> pools = musashiPools();
    // The default overload (no minDistinct) and the explicit 0 must produce identical output — this
    // is the guard that preview/preprod (which never set --ledger-peer-min-distinct) do not shift.
    GovernorPeerProvider.GovernorPeers legacy =
        GovernorPeerProvider.governorPeers(
            List.of("10.0.0.1:3001"), pools, RESOLVER, 8, 2, new Random(11));
    GovernorPeerProvider.GovernorPeers floorZero =
        GovernorPeerProvider.governorPeers(
            List.of("10.0.0.1:3001"), pools, RESOLVER, 8, 2, new Random(11), 0);
    assertEquals(
        legacy.all(), floorZero.all(), "floor off ⇒ `all` byte-identical to the legacy path");
    assertEquals(legacy.bigLedger(), floorZero.bigLedger(), "floor off ⇒ backbone byte-identical");
  }

  // ---- small formatting helpers --------------------------------------------------------------

  private static String ipv4(byte[] ip) {
    try {
      return InetAddress.getByAddress(ip).getHostAddress();
    } catch (Exception e) {
      throw new RuntimeException(e);
    }
  }

  private static String toHex(String ascii) {
    StringBuilder sb = new StringBuilder();
    for (byte b : ascii.getBytes(java.nio.charset.StandardCharsets.US_ASCII)) {
      sb.append(String.format("%02x", b));
    }
    return sb.toString();
  }

  /** The CBOR text-string header for an ASCII name ≤ 23 bytes (major type 3, short form). */
  private static String tstrHeader(String ascii) {
    int len = ascii.getBytes(java.nio.charset.StandardCharsets.US_ASCII).length;
    if (len > 23) {
      throw new IllegalArgumentException("helper only handles short tstr");
    }
    return String.format("%02x", 0x60 | len);
  }
}
