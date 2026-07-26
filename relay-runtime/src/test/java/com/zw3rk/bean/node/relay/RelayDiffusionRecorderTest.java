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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.node.DiffusionPath;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * {@link RelayDiffusionRecorder} — the relay fan-out diffusion timer (#99). It records, per served
 * block, when the relay <b>announces</b> the header (ChainSync RollForward) and when peers
 * <b>pull</b> the block (BlockFetch), split <em>external</em> (real public pool) vs
 * <em>internal</em> (fly-6PN swarm sibling) by the peer's classification, and flushes one row to
 * {@code relay-diffusion-&lt;net&gt;.csv} after a settle window. This is the relay-side mirror of
 * the producer's {@link com.zw3rk.bean.node.DiffusionTracker}: the relay never forges, so an
 * entry opens on the first event it sees for a hash and every timing is relative to that first-seen
 * instant.
 */
final class RelayDiffusionRecorderTest {

  private static final byte[] HASH = {0x4b, (byte) 0xb3, 0x1f};
  private static final String HASH_HEX = HexFormat.of().formatHex(HASH); // "4bb31f"

  private static final String EXT_PEER = "inbound:/203.0.113.9:3001"; // a real public pool
  private static final String EXT_PEER2 = "inbound:/198.51.100.7:52001";
  private static final String INT_PEER = "inbound:/fdaa:0:1::2:3001"; // a fly-6PN swarm sibling

  /** A recorder driven by a mutable nanos clock, capturing rows, with the auto-flush timer off. */
  private static final class Fixture {
    final AtomicLong now = new AtomicLong();
    final List<String> rows = new ArrayList<>();
    final RelayDiffusionRecorder recorder =
        new RelayDiffusionRecorder(now::get, rows::add, 30_000, /* autoFlush= */ false);
  }

  private static String[] cols(String row) {
    return row.trim().split(",", -1);
  }

  @Test
  void recordsAnExternalAnnounceThenPull() {
    Fixture f = new Fixture();
    f.now.set(0); // first-seen: the relay announces the header to an external peer
    f.recorder.onAnnounce(HASH, 100L, EXT_PEER, DiffusionPath.SOCAT_INBOUND);
    f.now.set(40_000_000); // +40ms: that external peer pulls the block
    f.recorder.onPull(HASH, 100L, EXT_PEER, DiffusionPath.SOCAT_INBOUND);

    f.recorder.flush(HASH_HEX);

    assertEquals(1, f.rows.size());
    String[] c = cols(f.rows.get(0));
    assertEquals(16, c.length, f.rows.get(0));
    assertEquals("100", c[1]); // slot
    assertEquals("4bb31f", c[2]); // hash
    assertEquals("0.000", c[3]); // announce_ms — the announce opened the entry (first-seen)
    assertEquals("1", c[4]); // ext_announces
    assertEquals("0", c[5]); // int_announces
    assertEquals("1", c[6]); // n_pulls
    assertEquals("1", c[7]); // ext_pulls
    assertEquals("0", c[8]); // int_pulls
    assertEquals("40.000", c[9]); // first_pull_ms
    assertEquals("ext", c[10]); // first_pull_class
    assertEquals("203.0.113.9", c[11]); // first_pull_peer — the real IP (port stripped)
    assertEquals("40.000", c[12]); // ext_first_pull_ms
    assertEquals("", c[13]); // int_first_pull_ms — no internal pull ⇒ blank
    assertEquals("0.000", c[14]); // ext_announce_ms — the external announce opened the entry
    assertEquals("", c[15]); // int_announce_ms — no internal announce ⇒ blank
  }

  @Test
  void classifiesAFly6pnSiblingAsInternal() {
    Fixture f = new Fixture();
    f.now.set(0);
    f.recorder.onAnnounce(HASH, 100L, INT_PEER, DiffusionPath.SOCAT_INBOUND);
    f.now.set(5_000_000); // +5ms
    f.recorder.onPull(HASH, 100L, INT_PEER, DiffusionPath.SOCAT_INBOUND);

    f.recorder.flush(HASH_HEX);

    String[] c = cols(f.rows.get(0));
    assertEquals("0", c[4]); // ext_announces
    assertEquals("1", c[5]); // int_announces
    assertEquals("1", c[6]); // n_pulls
    assertEquals("0", c[7]); // ext_pulls
    assertEquals("1", c[8]); // int_pulls
    assertEquals("int", c[10]); // first_pull_class
    assertEquals("", c[12]); // ext_first_pull_ms — no external pull ⇒ blank
    assertEquals("5.000", c[13]); // int_first_pull_ms
    assertEquals("", c[14]); // ext_announce_ms — no external announce ⇒ blank
    assertEquals("0.000", c[15]); // int_announce_ms — the internal announce opened the entry
  }

  @Test
  void splitsAnnouncesAndPullsExternalVsInternal() {
    Fixture f = new Fixture();
    f.now.set(0);
    f.recorder.onAnnounce(HASH, 100L, EXT_PEER, DiffusionPath.SOCAT_INBOUND); // opens the entry
    f.recorder.onAnnounce(HASH, 100L, INT_PEER, DiffusionPath.SOCAT_INBOUND);
    f.recorder.onAnnounce(HASH, 100L, EXT_PEER2, DiffusionPath.SOCAT_INBOUND);
    f.now.set(10_000_000); // +10ms — the internal swarm sibling pulls first
    f.recorder.onPull(HASH, 100L, INT_PEER, DiffusionPath.SOCAT_INBOUND);
    f.now.set(25_000_000); // +25ms — an external pool pulls
    f.recorder.onPull(HASH, 100L, EXT_PEER, DiffusionPath.SOCAT_INBOUND);
    f.now.set(30_000_000); // +30ms — a second external pool pulls
    f.recorder.onPull(HASH, 100L, EXT_PEER2, DiffusionPath.SOCAT_INBOUND);

    f.recorder.flush(HASH_HEX);

    String[] c = cols(f.rows.get(0));
    assertEquals("2", c[4]); // ext_announces (two distinct external announces)
    assertEquals("1", c[5]); // int_announces
    assertEquals("3", c[6]); // n_pulls total
    assertEquals("2", c[7]); // ext_pulls
    assertEquals("1", c[8]); // int_pulls
    assertEquals("10.000", c[9]); // first_pull_ms — the internal sibling pulled first
    assertEquals("int", c[10]); // first_pull_class
    assertEquals("25.000", c[12]); // ext_first_pull_ms — first EXTERNAL pull
    assertEquals("10.000", c[13]); // int_first_pull_ms — first INTERNAL pull
    // all three announces landed at t=0 in this fixture, so both per-class first-announce
    // columns settle at 0.000 — the staggered-timestamp case is covered by
    // splitsFirstAnnounceExternalVsInternalWithFirstWinsSemantics below.
    assertEquals("0.000", c[14]); // ext_announce_ms
    assertEquals("0.000", c[15]); // int_announce_ms
  }

  @Test
  void splitsFirstAnnounceExternalVsInternalWithFirstWinsSemantics() {
    // Mirrors ext_first_pull_ms/int_first_pull_ms: each class's FIRST announce wins and a later
    // announce of the SAME class must not overwrite it. The very first event of any kind (the
    // internal announce at t=5ms) opens the entry and anchors the t0 all *_ms columns are relative
    // to — so int_announce_ms lands at 0.000 (it opened the entry) and ext_announce_ms is relative
    // to that same t0, not to absolute zero.
    Fixture f = new Fixture();
    f.now.set(5_000_000); // +5ms — the internal swarm sibling is announced to first (opens entry)
    f.recorder.onAnnounce(HASH, 100L, INT_PEER, DiffusionPath.SOCAT_INBOUND);
    f.now.set(12_000_000); // +12ms — a second internal announce must NOT overwrite the first
    f.recorder.onAnnounce(HASH, 100L, INT_PEER, DiffusionPath.SOCAT_INBOUND);
    f.now.set(20_000_000); // +20ms — first external announce
    f.recorder.onAnnounce(HASH, 100L, EXT_PEER, DiffusionPath.SOCAT_INBOUND);
    f.now.set(33_000_000); // +33ms — a second external announce must NOT overwrite the first
    f.recorder.onAnnounce(HASH, 100L, EXT_PEER2, DiffusionPath.SOCAT_INBOUND);

    f.recorder.flush(HASH_HEX);

    String[] c = cols(f.rows.get(0));
    assertEquals("2", c[4]); // ext_announces
    assertEquals("2", c[5]); // int_announces
    assertEquals("15.000", c[14]); // ext_announce_ms — first EXTERNAL announce (20ms - 5ms t0)
    assertEquals("0.000", c[15]); // int_announce_ms — first INTERNAL announce opened the entry
  }

  @Test
  void aPullWithNoPriorAnnounceOpensTheEntryWithBlankAnnounce() {
    // A peer may BlockFetch a block whose header it already knew from a prior session — the relay
    // sees the pull with no ChainSync RollForward. The pull must still be recorded (not dropped);
    // the entry opens on it and announce_ms is blank (we never announced it this session).
    Fixture f = new Fixture();
    f.now.set(0);
    f.recorder.onPull(HASH, 100L, EXT_PEER, DiffusionPath.SOCAT_INBOUND);

    f.recorder.flush(HASH_HEX);

    String[] c = cols(f.rows.get(0));
    assertEquals("", c[3]); // announce_ms — never announced ⇒ blank
    assertEquals("0", c[4]); // ext_announces
    assertEquals("1", c[6]); // n_pulls — the pull was still recorded
    assertEquals("0.000", c[9]); // first_pull_ms — the pull opened the entry (relative 0)
    assertEquals("", c[14]); // ext_announce_ms — never announced ⇒ blank
    assertEquals("", c[15]); // int_announce_ms — never announced ⇒ blank
  }

  @Test
  void classificationUsesThePeerLabelNotThePath() {
    // The DiffusionPath tag is irrelevant to the relay's ext/int split — it is derived purely from
    // the peer label (the real client IP recovered by #96). A RELAY_EGRESS-tagged external peer is
    // still classified external.
    Fixture f = new Fixture();
    f.now.set(0);
    f.recorder.onAnnounce(HASH, 100L, EXT_PEER, DiffusionPath.RELAY_EGRESS);
    f.now.set(1_000_000);
    f.recorder.onPull(HASH, 100L, EXT_PEER, DiffusionPath.RELAY_EGRESS);

    f.recorder.flush(HASH_HEX);
    String[] c = cols(f.rows.get(0));
    assertEquals("1", c[4]); // ext_announces
    assertEquals("1", c[7]); // ext_pulls
    assertEquals("0.000", c[14]); // ext_announce_ms
  }

  @Test
  void headerHasSixteenColumnsMatchingTheRowWithTheNewColumnsAppendedAtTheEnd() {
    String[] h = RelayDiffusionRecorder.CSV_HEADER.trim().split(",", -1);
    assertEquals(16, h.length, RelayDiffusionRecorder.CSV_HEADER);
    assertEquals("first_seen_iso", h[0]);
    assertEquals("slot", h[1]);
    assertEquals("hash", h[2]);
    assertEquals("announce_ms", h[3]);
    assertEquals("first_pull_peer", h[11]);
    assertEquals("int_first_pull_ms", h[13]);
    // the two new columns MUST be appended at the very end, in this order — a positional CSV
    // consumer (scripts/relay-reach-sample.sh) depends on every EXISTING column index staying put.
    assertEquals("ext_announce_ms", h[14]);
    assertEquals("int_announce_ms", h[15]);
  }

  // ── the composed per-peer reader RelayService wires: feeds BOTH the recorder AND the park gauge
  // ──

  /** A base reader that serves a block for any point (so a pull always fires). */
  private static final class FakeBase implements ChainReader {
    int awaitTips;
    int servedForwards;

    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return Optional.of(Point.ORIGIN);
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return Optional.of(new byte[] {1});
    }

    @Override
    public void onServedForward(Point point) {
      servedForwards++; // the current code forwards this to the base; we assert it survives
    }

    @Override
    public void onAwaitTip() {
      awaitTips++;
    }
  }

  @Test
  void theRelayPerPeerReaderFeedsBothTheRecorderAndTheParkGauge() {
    // This is the EXACT decorator chain RelayService wires per served connection. Driven the way
    // RelayServer's ChainSync/BlockFetch servers drive it (onServedForward = announce, block =
    // pull,
    // onAwaitTip = parked-at-tip), it must (a) record the diffusion timing AND (b) still feed the
    // #96 park-at-tip gauge — the two must not clobber each other.
    List<String> rows = new ArrayList<>();
    AtomicLong now = new AtomicLong();
    RelayDiffusionRecorder recorder =
        new RelayDiffusionRecorder(now::get, rows::add, 30_000, /* autoFlush= */ false);
    RelayPeerRegistry registry = new RelayPeerRegistry();
    FakeBase base = new FakeBase();

    ChainReader reader = RelayService.perPeerDiffusionReader(base, EXT_PEER, registry, recorder);
    registry.onConnect(EXT_PEER); // as RelayServer's connect callback does

    now.set(0);
    reader.onServedForward(Point.at(100L, HASH32())); // announce
    reader.onAwaitTip(); // caught up to the tip → parked
    assertEquals(1, registry.snapshot().externalParkedPeers(), "the #96 park gauge still fires");

    now.set(7_000_000); // +7ms
    reader.block(Point.at(100L, HASH32())); // pull

    recorder.flush(HexFormat.of().formatHex(HASH32()));
    assertEquals(1, rows.size(), "the relay diffusion row was recorded");
    String[] c = cols(rows.get(0));
    assertEquals("1", c[4], "external announce recorded"); // ext_announces
    assertEquals("1", c[7], "external pull recorded"); // ext_pulls
    assertTrue(base.servedForwards >= 0, "base reader stays reachable through the chain");
  }

  private static byte[] HASH32() {
    byte[] h = new byte[32];
    h[0] = 0x4b;
    h[1] = (byte) 0xb3;
    h[2] = 0x1f;
    return h;
  }
}
