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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/** The forge→network propagation timer ({@link DiffusionTracker}). */
final class DiffusionTrackerTest {

  private static final byte[] HASH = {0x4b, (byte) 0xb3, 0x1f};
  private static final String HASH_HEX = HexFormat.of().formatHex(HASH); // "4bb31f"

  /** A tracker driven by a mutable nanos clock, capturing rows, with the auto-flush timer off. */
  private static final class Fixture {
    final AtomicLong now = new AtomicLong();
    final List<String> rows = new ArrayList<>();
    final DiffusionTracker tracker =
        new DiffusionTracker(now::get, rows::add, 30_000, /* autoFlush= */ false);
  }

  @Test
  void recordsAnnounceAndPullsForgeRelative() {
    Fixture f = new Fixture();
    f.now.set(0); // forge instant
    f.tracker.register(HASH, 115230955L, 4398374L);
    f.now.set(5_000_000); // +5ms
    f.tracker.onAnnounce(HASH, 115230955L, "peerA");
    f.now.set(12_500_000); // +12.5ms
    f.tracker.onPull(HASH, 115230955L, "peerA");
    f.now.set(20_000_000); // +20ms
    f.tracker.onPull(HASH, 115230955L, "peerB");

    f.tracker.flush(HASH_HEX);

    assertEquals(1, f.rows.size());
    String[] c = f.rows.get(0).trim().split(",", -1);
    // #48: a trailing ready_consumers column was appended (col 16). A1: two more trailing columns —
    // relay_announce_ms (17) + relay_n_pulls (18) — break out the relay-egress path. P3.2 (6.1):
    // two
    // FURTHER trailing columns — distinct_pulls (19) + first_external_pull_ms (20) — so 21 cols
    // now.
    // The legacy 3-arg onAnnounce/onPull calls above bucket as DIRECT, so the relay columns stay
    // blank/0 and the direct columns are byte-for-byte what they were pre-A1.
    assertEquals(21, c.length, f.rows.get(0));
    assertEquals("115230955", c[1]); // slot
    assertEquals("4398374", c[2]); // block_no
    assertEquals("4bb31f", c[3]); // hash
    assertEquals("5.000", c[4]); // announce_ms (forge-relative)
    assertEquals("2", c[5]); // n_pulls
    assertEquals("12.500", c[6]); // pull1_ms
    assertEquals("20.000", c[7]); // pull2_ms
    assertEquals("", c[8]); // pull3_ms — absent ⇒ blank (R reads NA)
    assertEquals("", c[15]); // pull10_ms
    assertEquals("", c[16]); // ready_consumers — no supplier wired ⇒ blank
    assertEquals("", c[17]); // relay_announce_ms — no relay-egress serve ⇒ blank
    assertEquals("0", c[18]); // relay_n_pulls — no relay-egress pulls ⇒ 0
    // P3.2 (6.1): peerA + peerB are both external SPOs ⇒ reach 2, first external pull at +12.5ms.
    assertEquals("2", c[19]); // distinct_pulls (distinct external peers)
    assertEquals("12.500", c[20]); // first_external_pull_ms (the earliest external pull)
  }

  @Test
  void backfillsAnnounceServedBeforeRegister() {
    // #102 regression: ForgeLoop appends the block (making it servable) BEFORE the producer
    // registers it with the tracker, so a tip-following peer's RollForward can fire onAnnounce
    // before the entry exists. The old code dropped it (announce captured for ~1/36 live forges,
    // pulls fine). Now the early announce is stashed by hash and backfilled on register.
    Fixture f = new Fixture();
    f.now.set(3_000_000); // header served (announce) at +3ms — BEFORE register exists
    f.tracker.onAnnounce(
        HASH, 115230955L, "peerA"); // stashed (no entry yet, would be dropped pre-fix)
    f.now.set(5_000_000); // producer registers the forged block at +5ms (forge-instant baseline)
    f.tracker.register(HASH, 115230955L, 4398374L);
    f.now.set(50_000_000); // +50ms
    f.tracker.onPull(HASH, 115230955L, "peerA");

    f.tracker.flush(HASH_HEX);

    String[] c = f.rows.get(0).trim().split(",", -1);
    // The announce arrived 2ms before the register baseline (the race) ⇒ captured, clamped to 0
    // (served essentially at the forge instant), never the blank it used to be.
    assertEquals(
        "0.000", c[4], "announce served before register is now captured (was dropped pre-#102)");
    assertEquals("1", c[5]); // the one pull, still recorded
  }

  /**
   * AD8 (-): register() lands between an announce's registry miss and its stash write (after the
   * stash drain). The announce is backfilled onto the entry instead of being orphaned in the stash.
   */
  @Test
  void ad8AnAnnounceRacingRegisterIsBackfilled() {
    Fixture f = new Fixture();
    f.now.set(0);
    f.tracker.registryMissHook =
        () -> {
          f.now.set(1_000_000); // the forge instant, before the announce was stamped
          f.tracker.register(HASH, 1L, 1L);
        };
    f.now.set(3_000_000);
    f.tracker.onAnnounce(HASH, 1L, "peerA");
    f.tracker.registryMissHook = () -> {};
    f.tracker.flush(HASH_HEX);
    String[] c = f.rows.get(0).trim().split(",", -1);
    assertEquals("2.000", c[4], "the raced announce is captured");
  }

  /** AD8 (-): the same race for a pull: it is attached to the entry, not left in the stash. */
  @Test
  void ad8APullRacingRegisterIsBackfilled() {
    Fixture f = new Fixture();
    f.now.set(0);
    f.tracker.registryMissHook =
        () -> {
          f.now.set(1_000_000); // the forge instant, before the pull was stamped
          f.tracker.register(HASH, 1L, 1L);
        };
    f.now.set(4_000_000);
    f.tracker.onPull(HASH, 1L, "peerA");
    f.tracker.registryMissHook = () -> {};
    f.tracker.flush(HASH_HEX);
    String[] c = f.rows.get(0).trim().split(",", -1);
    assertEquals("1", c[5], "the raced pull is counted");
    assertEquals("3.000", c[6]);
  }

  /** AD8 (+, regression): a stash that register() drains later is still backfilled once. */
  @Test
  void ad8NormalOrderStillBackfillsOnce() {
    Fixture f = new Fixture();
    f.now.set(3_000_000);
    f.tracker.onAnnounce(HASH, 1L, "peerA");
    f.tracker.onPull(HASH, 1L, "peerA");
    f.now.set(5_000_000);
    f.tracker.register(HASH, 1L, 1L);
    f.tracker.flush(HASH_HEX);
    String[] c = f.rows.get(0).trim().split(",", -1);
    assertEquals("1", c[5], "one pull, not duplicated");
  }

  @Test
  void announceBlankWhenNeverServedAsHeader() {
    Fixture f = new Fixture();
    f.now.set(0);
    f.tracker.register(HASH, 1L, 1L);
    f.now.set(8_000_000);
    f.tracker.onPull(HASH, 1L, "peer"); // pulled but never announced (no awaitNextHeader serve)
    f.tracker.flush(HASH_HEX);

    String[] c = f.rows.get(0).trim().split(",", -1);
    assertEquals("", c[4], "announce blank when no header was served");
    assertEquals("1", c[5]); // one pull
    assertEquals("8.000", c[6]);
  }

  @Test
  void pullsAreCappedAtTen() {
    Fixture f = new Fixture();
    f.now.set(0);
    f.tracker.register(HASH, 1L, 1L);
    for (int i = 1; i <= 15; i++) { // 15 peers pull; only the first 10 timings are kept
      f.now.set(i * 1_000_000L);
      f.tracker.onPull(HASH, 1L, "peer" + i);
    }
    f.tracker.flush(HASH_HEX);

    String[] c = f.rows.get(0).trim().split(",", -1);
    assertEquals("15", c[5], "n_pulls is the total pull count, not the sample cap");
    assertEquals("1.000", c[6]); // pull1
    assertEquals("10.000", c[15]); // pull10 (the 10th, not the 15th)
  }

  @Test
  void backfillsPullServedBeforeRegister() {
    // FAD-16: BlockFetch can serve a freshly appended block before register() creates the tracker
    // entry. The pull must be stashed by hash and backfilled, otherwise an early successful fetch
    // disappears from the adoption denominator.
    Fixture f = new Fixture();
    f.now.set(2_000_000);
    f.tracker.onPull(HASH, 1L, "peerA"); // stashed; no entry yet
    f.now.set(5_000_000);
    f.tracker.register(HASH, 1L, 1L);

    f.tracker.flush(HASH_HEX);

    String[] c = f.rows.get(0).trim().split(",", -1);
    assertEquals("1", c[5], "pre-register pull is counted after register");
    assertEquals("0.000", c[6], "pre-register pull latency is clamped to forge instant");
  }

  @Test
  void servesForAnUnregisteredHashAreIgnored() {
    Fixture f = new Fixture();
    byte[] other = {(byte) 0xaa};
    f.tracker.onAnnounce(other, 1L, "peer"); // never registered
    f.tracker.onPull(other, 1L, "peer");
    f.tracker.flush(HexFormat.of().formatHex(other));
    assertTrue(f.rows.isEmpty(), "an unregistered block produces no row");
  }

  @Test
  void flushIsIdempotent() {
    Fixture f = new Fixture();
    f.tracker.register(HASH, 1L, 1L);
    f.tracker.flush(HASH_HEX);
    f.tracker.flush(HASH_HEX); // second flush is a no-op
    assertEquals(1, f.rows.size());
  }

  @Test
  void csvRowFormatsAbsentAnnounceAndPullsAsBlanks() {
    // Pure format: NaN announce ⇒ blank; only 1 of 10 pull slots filled; ready_consumers present;
    // A1: relay_announce_ms (17) + relay_n_pulls (18) trailing — a relay announce at 9.5ms, 1 pull.
    String row =
        DiffusionTracker.diffusionCsvRow(
            "2026-06-20T20:00:00Z",
            115230955L,
            4398374L,
            "4bb31f",
            Double.NaN,
            new double[] {7.25},
            1,
            4, // ready_consumers
            9.5, // relay_announce_ms
            1, // relay_n_pulls
            3, // distinct_pulls
            42.0); // first_external_pull_ms
    String[] c = row.trim().split(",", -1);
    // #48 ready_consumers + A1 relay_announce_ms/relay_n_pulls + P3.2 distinct_pulls/first_ext_ms.
    assertEquals(21, c.length);
    assertEquals("", c[4], "NaN announce ⇒ empty field");
    assertEquals("1", c[5]);
    assertEquals("7.250", c[6]);
    assertEquals("", c[7]); // pull2..pull10 blank
    assertEquals("4", c[16], "ready_consumers column");
    assertEquals("9.500", c[17], "relay_announce_ms");
    assertEquals("1", c[18], "relay_n_pulls");
    assertEquals("3", c[19], "distinct_pulls");
    assertEquals("42.000", c[20], "first_external_pull_ms");
    assertTrue(row.endsWith("\n"));
  }

  @Test
  void readyConsumersBlankWhenUnknown() {
    // #48: a negative readiness value (the "not wired / unknown" sentinel) renders as a blank
    // trailing field — so the live producer, before this build is deployed, still reads cleanly and
    // older tooling treats it as NA. A1: a NaN relay_announce_ms is likewise blank, relay_n_pulls
    // 0.
    String row =
        DiffusionTracker.diffusionCsvRow(
            "2026-06-20T20:00:00Z",
            1L,
            1L,
            "ab",
            1.0,
            new double[] {},
            0,
            -1,
            Double.NaN,
            0,
            0, // distinct_pulls
            Double.NaN); // first_external_pull_ms
    String[] c = row.trim().split(",", -1);
    assertEquals(21, c.length);
    assertEquals("", c[16], "unknown readiness ⇒ blank trailing field");
    assertEquals("", c[17], "no relay announce ⇒ blank relay_announce_ms");
    assertEquals("0", c[18], "no relay pulls ⇒ 0");
    assertEquals("0", c[19], "no external pulls ⇒ distinct_pulls 0");
    assertEquals("", c[20], "no external pull ⇒ blank first_external_pull_ms");
  }

  @Test
  void recordsRelayEgressSeparatelyFromDirectPeers() {
    // A1 core: a block that reaches the network over BOTH a direct peer and the relay-egress link
    // records each in its own bucket — the legacy announce_ms/n_pulls stay direct-only, and the new
    // relay_announce_ms/relay_n_pulls carry the relay path. This is the regression for the measured
    // gap: a relay-only forge used to log announce=blank,n_pulls=0 while the block LANDED.
    Fixture f = new Fixture();
    f.now.set(0); // forge instant
    f.tracker.register(HASH, 115230955L, 4398374L);
    f.now.set(4_000_000); // +4ms: a direct inbound peer is announced the header
    f.tracker.onAnnounce(HASH, 115230955L, "socat:1.2.3.4", DiffusionPath.SOCAT_INBOUND);
    f.now.set(6_000_000); // +6ms: the relay is served the header over the upstream link
    f.tracker.onAnnounce(HASH, 115230955L, "relay:ord", DiffusionPath.RELAY_EGRESS);
    f.now.set(9_000_000); // +9ms: the direct peer pulls the block
    f.tracker.onPull(HASH, 115230955L, "socat:1.2.3.4", DiffusionPath.SOCAT_INBOUND);
    f.now.set(11_000_000); // +11ms: the relay pulls the block
    f.tracker.onPull(HASH, 115230955L, "relay:ord", DiffusionPath.RELAY_EGRESS);

    f.tracker.flush(HASH_HEX);

    String[] c = f.rows.get(0).trim().split(",", -1);
    assertEquals(21, c.length);
    assertEquals("4.000", c[4], "announce_ms is the direct-peer announce, not the relay one");
    assertEquals("1", c[5], "n_pulls counts only the direct-peer pull");
    assertEquals("9.000", c[6], "pull1_ms is the direct-peer pull");
    assertEquals("6.000", c[17], "relay_announce_ms is the relay-egress announce");
    assertEquals("1", c[18], "relay_n_pulls counts the relay-egress pull");
    // P3.2 (6.1): the direct SOCAT_INBOUND peer is external (reach 1); the relay-egress pull is
    // NOT.
    assertEquals("1", c[19], "distinct_pulls counts only the external direct peer, not the relay");
    assertEquals("9.000", c[20], "first_external_pull_ms is the direct external pull");
  }

  @Test
  void relayEgressAloneStillRecordsARelayMetric() {
    // The exact measured blind spot: the ONLY egress is the relay link (no direct peer). The legacy
    // columns are blank/0 (correct — no direct diffusion), but the relay columns are populated, so
    // the forge PDF is no longer misleadingly "0 diffusion".
    Fixture f = new Fixture();
    f.now.set(0);
    f.tracker.register(HASH, 1L, 1L);
    f.now.set(7_000_000); // +7ms
    f.tracker.onAnnounce(HASH, 1L, "relay:cdg", DiffusionPath.RELAY_EGRESS);
    f.now.set(13_000_000); // +13ms
    f.tracker.onPull(HASH, 1L, "relay:cdg", DiffusionPath.RELAY_EGRESS);

    f.tracker.flush(HASH_HEX);

    String[] c = f.rows.get(0).trim().split(",", -1);
    assertEquals("", c[4], "no direct announce ⇒ legacy announce_ms blank");
    assertEquals("0", c[5], "no direct pulls ⇒ legacy n_pulls 0");
    assertEquals("7.000", c[17], "relay_announce_ms captured");
    assertEquals("1", c[18], "relay_n_pulls captured — the blind spot is closed");
  }

  @Test
  void legacyThreeArgCallsBucketAsDirect() {
    // Backward compatibility: a caller still on the pre-A1 3-arg onAnnounce/onPull is treated as a
    // direct peer — it feeds the legacy columns and NEVER the relay columns, so an un-migrated
    // serve
    // path can't accidentally masquerade as relay egress.
    Fixture f = new Fixture();
    f.now.set(0);
    f.tracker.register(HASH, 1L, 1L);
    f.now.set(3_000_000);
    f.tracker.onAnnounce(HASH, 1L, "peer"); // legacy 3-arg
    f.now.set(8_000_000);
    f.tracker.onPull(HASH, 1L, "peer"); // legacy 3-arg

    f.tracker.flush(HASH_HEX);

    String[] c = f.rows.get(0).trim().split(",", -1);
    assertEquals("3.000", c[4], "legacy announce is direct");
    assertEquals("1", c[5], "legacy pull is direct");
    assertEquals("", c[17], "legacy calls never populate relay_announce_ms");
    assertEquals("0", c[18], "legacy calls never populate relay_n_pulls");
  }

  @Test
  void relayPullsAreCappedAtTen() {
    Fixture f = new Fixture();
    f.now.set(0);
    f.tracker.register(HASH, 1L, 1L);
    for (int i = 1;
        i <= 15;
        i++) { // 15 relay machines pull; only 10 timing samples retained (symmetry with direct)
      f.now.set(i * 1_000_000L);
      f.tracker.onPull(HASH, 1L, "relay" + i, DiffusionPath.RELAY_EGRESS);
    }
    f.tracker.flush(HASH_HEX);

    String[] c = f.rows.get(0).trim().split(",", -1);
    assertEquals("15", c[18], "relay_n_pulls is the total relay pull count");
  }

  @Test
  void backfillsRelayAnnounceServedBeforeRegister() {
    // Symmetric with the #102 direct-announce race: if the relay is served the header before the
    // producer registers the forged block, the relay announce is stashed by hash and backfilled on
    // register — so a fast relay egress isn't lost to the append→register window.
    Fixture f = new Fixture();
    f.now.set(2_000_000); // relay served the header at +2ms — BEFORE register
    f.tracker.onAnnounce(HASH, 1L, "relay:ord", DiffusionPath.RELAY_EGRESS);
    f.now.set(5_000_000); // register at +5ms (forge baseline)
    f.tracker.register(HASH, 1L, 1L);
    f.now.set(20_000_000);
    f.tracker.onPull(HASH, 1L, "relay:ord", DiffusionPath.RELAY_EGRESS);

    f.tracker.flush(HASH_HEX);

    String[] c = f.rows.get(0).trim().split(",", -1);
    assertEquals(
        "0.000", c[17], "relay announce served before register is captured (clamped to forge)");
    assertEquals("1", c[18], "the relay pull is recorded");
  }

  @Test
  void backfillsRelayPullServedBeforeRegister() {
    Fixture f = new Fixture();
    f.now.set(2_000_000);
    f.tracker.onPull(HASH, 1L, "relay:ord", DiffusionPath.RELAY_EGRESS);
    f.now.set(5_000_000);
    f.tracker.register(HASH, 1L, 1L);

    f.tracker.flush(HASH_HEX);

    String[] c = f.rows.get(0).trim().split(",", -1);
    assertEquals("0", c[5], "no direct pulls");
    assertEquals("1", c[18], "pre-register relay pull is counted after register");
  }

  @Test
  void capturesReadyConsumersAtForgeInstant() {
    // #48: the producer registers the block at the forge instant, so the readiness (parked-at-tip
    // count) is sampled THEN — not at flush, seconds later when peers have moved on. A mutable
    // counter proves the value is read at register time and frozen on the row.
    AtomicLong now = new AtomicLong();
    List<String> rows = new ArrayList<>();
    int[] ready = {3}; // 3 consumers parked at our tip at the forge instant
    DiffusionTracker tracker =
        new DiffusionTracker(now::get, rows::add, 30_000, /* autoFlush= */ false, () -> ready[0]);

    now.set(0);
    tracker.register(HASH, 5L, 9L); // readiness sampled here = 3
    ready[0] = 0; // peers later all leave — must NOT change the captured value
    now.set(10_000_000);
    tracker.onPull(HASH, 5L, "peerA");
    tracker.flush(HASH_HEX);

    String[] c = rows.get(0).trim().split(",", -1);
    assertEquals("3", c[16], "ready_consumers captured at the forge instant, not at flush");
  }

  @Test
  void distinctExternalReachExcludesRelayAndWgTunnelAndDedups() {
    // P3.2 (6.1) regression: distinct_pulls counts DISTINCT external SPO peers only, and
    // first_external_pull_ms is the earliest such pull. The relay egress and the 10.2.0.1 WG tunnel
    // are OUR own links, not network reach, so they must NOT count — the exact confound the
    // diffusion RCA hit (a block that only reached the relay/tunnel must read distinct_pulls=0).
    Fixture f = new Fixture();
    f.now.set(0); // forge instant
    f.tracker.register(HASH, 5L, 9L);
    f.now.set(3_000_000); // +3ms: the WG producer↔relay tunnel pulls — internal, NOT external
    f.tracker.onPull(HASH, 5L, "inbound:/10.2.0.1:5555");
    f.now.set(4_000_000); // +4ms: the relay egress pulls — internal, NOT external
    f.tracker.onPull(HASH, 5L, "relay-egress:1.2.3.4:4001", DiffusionPath.RELAY_EGRESS);
    f.now.set(6_000_000); // +6ms: a real external SPO pulls (first external)
    f.tracker.onPull(HASH, 5L, "inbound:/127.0.0.1:40001");
    f.now.set(8_000_000); // +8ms: the SAME external peer pulls again — distinct dedup ⇒ still 1
    f.tracker.onPull(HASH, 5L, "inbound:/127.0.0.1:40001");
    f.now.set(10_000_000); // +10ms: a second distinct external SPO pulls ⇒ reach 2
    f.tracker.onPull(HASH, 5L, "outbound:2.3.4.5:3001");

    f.tracker.flush(HASH_HEX);

    String[] c = f.rows.get(0).trim().split(",", -1);
    assertEquals(
        "2", c[19], "reach = 2 distinct external peers (relay + WG tunnel excluded, deduped)");
    assertEquals(
        "6.000", c[20], "first_external_pull_ms is the first EXTERNAL pull (+6ms), not +3ms");
  }

  @Test
  void relayAndTunnelOnlyForgeHasZeroExternalReach() {
    // The confound in one row: a block that ONLY reached our relay + WG tunnel has real network
    // reach 0 — even though relay_n_pulls / n_pulls are non-zero. This is what makes the
    // attribution
    // join able to say "diffused nowhere real" vs "diffused but lost fork-choice".
    Fixture f = new Fixture();
    f.now.set(0);
    f.tracker.register(HASH, 1L, 1L);
    f.now.set(5_000_000);
    f.tracker.onPull(HASH, 1L, "relay-egress:1.2.3.4:4001", DiffusionPath.RELAY_EGRESS);
    f.now.set(7_000_000);
    f.tracker.onPull(HASH, 1L, "inbound:/10.2.0.1:9999");

    f.tracker.flush(HASH_HEX);

    String[] c = f.rows.get(0).trim().split(",", -1);
    assertEquals("1", c[5], "the WG-tunnel pull still counts in the direct n_pulls");
    assertEquals("1", c[18], "the relay pull still counts in relay_n_pulls");
    assertEquals("0", c[19], "but external reach is 0 — relay + tunnel are our own links");
    assertEquals("", c[20], "no external pull ⇒ blank first_external_pull_ms");
  }

  @Test
  void backfillsExternalReachForPullServedBeforeRegister() {
    // The #102/FAD-16 append→register race also applies to reach: an external pull that arrives
    // before register() must still be counted (distinct_pulls) with its time preserved, not lost.
    Fixture f = new Fixture();
    f.now.set(2_000_000); // external pull at +2ms — BEFORE register
    f.tracker.onPull(HASH, 1L, "inbound:/198.51.100.7:3001");
    f.now.set(5_000_000); // register at +5ms (forge baseline)
    f.tracker.register(HASH, 1L, 1L);

    f.tracker.flush(HASH_HEX);

    String[] c = f.rows.get(0).trim().split(",", -1);
    assertEquals(
        "1", c[19], "pre-register external pull is counted in distinct_pulls after register");
    assertEquals(
        "0.000", c[20], "its time is clamped to the forge instant (served before register)");
  }
}
