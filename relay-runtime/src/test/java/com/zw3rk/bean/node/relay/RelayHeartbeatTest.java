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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Unit tests for {@link RelayHeartbeat} — the periodic relay-fleet health line. Each tick reads the
 * {@link RelayPeerRegistry} peer counts + the served window {@link Tip} and emits one structured,
 * scrapable line: peer counts + tip slot/block + a "parked" (tip-not-advancing) backhaul-stall
 * signal. The tests drive {@link RelayHeartbeat#tick()} directly (deterministic — no thread/sleep).
 *
 * <p>Positive: counts + tip surface in the sample/line; a moving tip is not parked. Negative/edge:
 * a stalled tip is flagged parked, the first tick has no baseline, origin/rollback tips format
 * without error, and the CSV row lines up with the header.
 */
final class RelayHeartbeatTest {

  private static Tip tipAt(long slot, long block) {
    return new Tip(Point.at(slot, new byte[] {1, 2, 3}), block);
  }

  /** A heartbeat over a fixed registry + a mutable tip holder, emitting into {@code lines}. */
  private static RelayHeartbeat heartbeat(
      RelayPeerRegistry reg, AtomicReference<Tip> tip, List<String> lines) {
    return new RelayHeartbeat(reg, tip::get, 2L /* preview */, 30_000L, lines::add);
  }

  @Test
  void aTickSurfacesPeerCountsAndTheServedTip() {
    RelayPeerRegistry reg = new RelayPeerRegistry();
    reg.onConnect("inbound:/1.2.3.4:40001"); // external pool
    reg.onConnect("inbound:/fdaa:0:1::2:3001"); // fly-6PN sibling
    AtomicReference<Tip> tip = new AtomicReference<>(tipAt(1000, 42));
    List<String> lines = new ArrayList<>();

    RelayHeartbeat.Sample s = heartbeat(reg, tip, lines).tick();

    assertEquals("preview", s.network());
    assertEquals(1000, s.servedTipSlot());
    assertEquals(42, s.servedTipBlock());
    assertEquals(1, s.externalPeers());
    assertEquals(1, s.internalPeers());
    assertEquals(2, s.activeConnections());
    assertFalse(s.parked(), "the first tick has no baseline ⇒ not parked");
    assertEquals(1, lines.size(), "one line emitted per tick");
    assertTrue(lines.get(0).contains("ext=1"), "line carries the external-peer count");
    assertTrue(lines.get(0).contains("preview"), "line names the network");
  }

  @Test
  void aMovingTipIsNotParkedAndReportsForwardAdvance() {
    RelayPeerRegistry reg = new RelayPeerRegistry();
    AtomicReference<Tip> tip = new AtomicReference<>(tipAt(1000, 10));
    RelayHeartbeat hb = heartbeat(reg, tip, new ArrayList<>());

    hb.tick(); // baseline at slot 1000
    tip.set(tipAt(1020, 11)); // the follow advanced one block (~one slot-group)
    RelayHeartbeat.Sample s = hb.tick();

    assertEquals(20, s.tipAdvance(), "advance = new slot − previous slot");
    assertFalse(s.parked(), "a tip that advanced is healthy");
  }

  @Test
  void aStalledTipIsFlaggedParkedAsABackhaulStallSignal() {
    RelayPeerRegistry reg = new RelayPeerRegistry();
    AtomicReference<Tip> tip = new AtomicReference<>(tipAt(1000, 10));
    List<String> lines = new ArrayList<>();
    RelayHeartbeat hb = heartbeat(reg, tip, lines);

    hb.tick(); // baseline
    RelayHeartbeat.Sample s = hb.tick(); // tip unchanged across the interval

    assertEquals(0, s.tipAdvance());
    assertTrue(s.parked(), "no forward progress across a heartbeat ⇒ parked (backhaul stall?)");
    assertTrue(lines.get(1).contains("PARKED"), "the parked line is human-flagged for scraping");
  }

  @Test
  void aRolledBackTipCountsAsNoForwardProgress() {
    RelayPeerRegistry reg = new RelayPeerRegistry();
    AtomicReference<Tip> tip = new AtomicReference<>(tipAt(1000, 10));
    RelayHeartbeat hb = heartbeat(reg, tip, new ArrayList<>());

    hb.tick();
    tip.set(tipAt(980, 9)); // a rollback moved the tip backwards
    RelayHeartbeat.Sample s = hb.tick();

    assertEquals(-20, s.tipAdvance());
    assertTrue(s.parked(), "a backwards tip is not forward progress");
  }

  @Test
  void anOriginTipFormatsWithoutError() {
    RelayPeerRegistry reg = new RelayPeerRegistry();
    AtomicReference<Tip> tip = new AtomicReference<>(new Tip(Point.ORIGIN, 0));
    RelayHeartbeat.Sample s = heartbeat(reg, tip, new ArrayList<>()).tick();

    assertEquals(-1, s.servedTipSlot(), "Point.ORIGIN slot is -1");
    assertEquals(0, s.servedTipBlock());
    // logLine + csvRow must not throw on an origin tip.
    assertTrue(s.logLine().contains("slot=-1"));
    assertFalse(s.csvRow().isBlank());
  }

  @Test
  void theCsvRowLinesUpWithTheHeader() {
    RelayPeerRegistry reg = new RelayPeerRegistry();
    reg.onConnect("inbound:/1.2.3.4:40001");
    AtomicReference<Tip> tip = new AtomicReference<>(tipAt(1000, 42));
    RelayHeartbeat.Sample s = heartbeat(reg, tip, new ArrayList<>()).tick();

    int headerCols = RelayHeartbeat.csvHeader().split(",", -1).length;
    int rowCols = s.csvRow().split(",", -1).length;
    assertEquals(headerCols, rowCols, "every header column has a value");
    assertTrue(RelayHeartbeat.csvHeader().contains("external_peers"));
    assertTrue(RelayHeartbeat.csvHeader().contains("parked"));
  }

  @Test
  void aTickSurfacesTheExternalParkedCountInTheSampleAndLine() {
    RelayPeerRegistry reg = new RelayPeerRegistry();
    String pool = "inbound:/1.2.3.4:40001"; // external pool
    String sibling = "inbound:/fdaa:0:1::2:3001"; // fly-6PN sibling
    reg.onConnect(pool);
    reg.onConnect(sibling);
    reg.onParked(pool); // the external pool caught up and is parked at our tip
    reg.onParked(sibling); // a swarm sibling parked too — must NOT count as external-parked
    AtomicReference<Tip> tip = new AtomicReference<>(tipAt(1000, 42));
    List<String> lines = new ArrayList<>();

    RelayHeartbeat.Sample s = heartbeat(reg, tip, lines).tick();

    assertEquals(1, s.externalParkedPeers(), "one external pool parked at the tip");
    assertEquals(1, s.externalPeers());
    assertTrue(lines.get(0).contains("ext-parked=1"), "the line carries the ext-parked gauge");
    assertTrue(lines.get(0).contains("ext=1"), "and still the external-peer count");
    assertTrue(RelayHeartbeat.csvHeader().contains("external_parked_peers"));
  }

  /** A heartbeat with a SW-1a fleet-max reference (the swarm's leading-tip gossip). */
  private static RelayHeartbeat heartbeat(
      RelayPeerRegistry reg,
      AtomicReference<Tip> tip,
      List<String> lines,
      Supplier<OptionalLong> fleetMax) {
    return new RelayHeartbeat(reg, tip::get, 2L /* preview */, 30_000L, lines::add, fleetMax);
  }

  // ---- SW-1a: the absolute-lag STALE signal replaces the blind PARKED forward-progress flag
  // ------

  @Test
  void aMachineAtTheFleetLeadingTipIsNotFlaggedStaleEvenWhenQuiet() {
    // The live false-positive: fra sat at the LEADING preprod tip (fleet-max == our own block) yet
    // was flagged ⚠ PARKED because preprod blocks arrive slower than one heartbeat. With a
    // fleet-max
    // reference the machine is quiet, NOT stale — no warning.
    RelayPeerRegistry reg = new RelayPeerRegistry();
    AtomicReference<Tip> tip = new AtomicReference<>(tipAt(1000, 4904257));
    List<String> lines = new ArrayList<>();
    RelayHeartbeat hb = heartbeat(reg, tip, lines, () -> OptionalLong.of(4904257));

    hb.tick(); // baseline
    RelayHeartbeat.Sample s = hb.tick(); // tip unchanged (a slow-block quiet interval)

    assertFalse(s.stale(), "a machine AT the fleet-leading tip is quiet, not stale");
    assertEquals(4904257, s.fleetMaxBlock(), "the sample carries the fleet-max reference");
    assertFalse(lines.get(1).contains("STALE"), "no STALE warning at the leading tip");
    assertFalse(lines.get(1).contains("PARKED"), "the blind PARKED flag is superseded by SW-1a");
  }

  @Test
  void aMachineFrozenBehindTheFleetMaxIsFlaggedStale() {
    // The frozen-stale bug: a laggard pinned ~1200 blocks behind the fleet-max. It MUST be flagged
    // (no false-negative), distinctly from a quiet leading-tip machine.
    RelayPeerRegistry reg = new RelayPeerRegistry();
    AtomicReference<Tip> tip = new AtomicReference<>(tipAt(1000, 4903054));
    List<String> lines = new ArrayList<>();
    RelayHeartbeat hb = heartbeat(reg, tip, lines, () -> OptionalLong.of(4904257));

    hb.tick(); // baseline
    RelayHeartbeat.Sample s = hb.tick(); // still frozen ~1200 behind

    assertTrue(s.stale(), "frozen well below the fleet-max ⇒ STALE (a genuine backhaul stall)");
    assertTrue(lines.get(1).contains("STALE"), "the STALE line is human-flagged for scraping");
    assertTrue(lines.get(1).contains("4904257"), "the STALE line names the fleet-max it is behind");
    assertTrue(RelayHeartbeat.csvHeader().contains("stale"), "the CSV carries the SW-1a signal");
    assertTrue(RelayHeartbeat.csvHeader().contains("fleet_max_block"));
  }

  @Test
  void networkNamesResolveFromMagicWithAFallback() {
    assertEquals("mainnet", RelayHeartbeat.networkName(764824073L));
    assertEquals("preview", RelayHeartbeat.networkName(2L));
    assertEquals("preprod", RelayHeartbeat.networkName(1L));
    assertEquals("leios", RelayHeartbeat.networkName(164L));
    assertEquals("magic-42", RelayHeartbeat.networkName(42L), "an unknown magic falls back");
  }
}
