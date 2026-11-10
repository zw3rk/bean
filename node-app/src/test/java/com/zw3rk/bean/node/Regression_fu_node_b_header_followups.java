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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.HeaderSlotBound;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.forge.BlockProducer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ChainExtension;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Follow-ups (node-b): (1) the single-peer follow must refuse a header at an implausible slot
 * BEFORE adopting its block ({@link HeaderMonitor#check} skips it with a discarded {@code false},
 * which left the block adopted and η unevolved); (2) the single-peer η sources serve the frozen η
 * of the immediate next epoch (ZD56 sibling, mirroring {@link LiveEpochNonce}).
 */
final class Regression_fu_node_b_header_followups {

  private static final byte[] ISSUER = filled(28, 0xA1);
  private static final byte[] SNAPSHOT_HASH = filled(32, 0x44);
  private static final long SNAPSHOT_BLOCK_NO = 40;
  private static final long SNAPSHOT_SLOT = 400;
  private static final long WINDOW = HeaderMonitor.randomnessStabilisationWindow(432);

  // ---- implausible slot -------------------------------------------------------------------

  /** (-) An implausible-slot header is refused before adoption: nothing adopted, η unchanged. */
  @Test
  void anImplausibleSlotHeaderIsRefusedBeforeAdoption(@TempDir Path dir) {
    BlockHeader first = header(SNAPSHOT_BLOCK_NO + 1, 450, SNAPSHOT_HASH, 0x22);
    long farSlot = 450 + HeaderSlotBound.MAX_SLOT_ADVANCE + 1;
    BlockHeader far = header(SNAPSHOT_BLOCK_NO + 2, farSlot, first.headerHash(), 0x23);
    HeaderMonitor live = monitor();
    AtomicInteger adopted = new AtomicInteger();
    try (ChainDb db = chain(dir)) {
      follow(db, live, first, adopted);
      assertEquals(1, adopted.get(), "precondition: the plausible header is adopted");
      PraosNonces before = live.nonces();

      assertThrows(
          ProtocolException.class,
          () -> follow(db, live, far, adopted));

      assertEquals(1, adopted.get(), "the implausible header's block was never adopted");
      assertEquals(before, live.nonces(), "η was not evolved to the implausible slot");
      assertFalse(live.slotPlausible(farSlot));
    }
  }

  /** (-) The refusal is counted like the headers HeaderMonitor#check skips; (+) not otherwise. */
  @Test
  void theRefusalCountsAsAnImplausibleSlot(@TempDir Path dir) {
    BlockHeader first = header(SNAPSHOT_BLOCK_NO + 1, 450, SNAPSHOT_HASH, 0x22);
    long farSlot = 450 + HeaderSlotBound.MAX_SLOT_ADVANCE + 1;
    BlockHeader far = header(SNAPSHOT_BLOCK_NO + 2, farSlot, first.headerHash(), 0x23);
    HeaderMonitor live = monitor();
    AtomicInteger adopted = new AtomicInteger();
    try (ChainDb db = chain(dir)) {
      follow(db, live, first, adopted);
      assertEquals(0, live.implausibleSlots(), "a plausible header is not counted");

      assertThrows(ProtocolException.class, () -> follow(db, live, far, adopted));

      assertEquals(1, live.implausibleSlots());
    }
  }

  /** (+) A plausible header still goes through, so the refusal is not a blanket one. */
  @Test
  void aPlausibleHeaderIsStillAdopted(@TempDir Path dir) {
    BlockHeader first = header(SNAPSHOT_BLOCK_NO + 1, 450, SNAPSHOT_HASH, 0x22);
    BlockHeader next = header(SNAPSHOT_BLOCK_NO + 2, 460, first.headerHash(), 0x23);
    HeaderMonitor live = monitor();
    AtomicInteger adopted = new AtomicInteger();
    try (ChainDb db = chain(dir)) {
      follow(db, live, first, adopted);
      follow(db, live, next, adopted);
      assertEquals(2, adopted.get());
      assertTrue(live.slotPlausible(470));
    }
  }

  // ---- ZD56 sibling -----------------------------------------------------------------------

  /** The next epoch's η is served once frozen and not before; two epochs ahead never. */
  @Test
  void theNextEpochNonceIsServedOnceFrozen() {
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    long firstNext = epochs.firstSlotOf(1);
    HeaderMonitor m = monitor();
    HeaderMonitorEpochNonceView view = new HeaderMonitorEpochNonceView(m, () -> 0L);
    BlockProducer.FollowEpochNonce producer = ProducerWiring.resolveFollowEpochNonce(null, m, false);

    m.check(header(SNAPSHOT_BLOCK_NO + 1, 450, SNAPSHOT_HASH, 0x22));
    assertFalse(m.nextEpochNonceFrozen(), "precondition: the candidate is still moving");
    assertNull(view.forEpoch(1), "(-) before the freeze the next epoch is no η");
    assertNull(producer.forEpoch(1));

    long freezeSlot = firstNext - WINDOW; // slot + window >= firstNext freezes the candidate
    m.check(header(SNAPSHOT_BLOCK_NO + 2, freezeSlot, filled(32, 0x01), 0x24));
    assertTrue(m.nextEpochNonceFrozen());
    assertNotNull(view.forEpoch(1), "(+) frozen: the first slots of E+1 are not forfeited");
    assertArrayEquals(m.nextEpochNonce(), view.forEpoch(1));
    assertArrayEquals(m.nextEpochNonce(), producer.forEpoch(1));
    assertArrayEquals(m.liveEpochNonce(), view.forEpoch(0), "the current epoch is unchanged");
    assertNull(view.forEpoch(2), "two epochs ahead is not knowable");
    assertNull(producer.forEpoch(2));
  }

  // ---- ZD56 torn read ---------------------------------------------------------------------

  /** (+) A snapshot at rest agrees with the individual getters. */
  @Test
  void theSnapshotAgreesWithTheGettersAtRest() {
    HeaderMonitor m = monitor();
    m.check(header(SNAPSHOT_BLOCK_NO + 1, 450, SNAPSHOT_HASH, 0x22));
    HeaderMonitor.EpochSnapshot snap = m.epochSnapshot();
    assertEquals(m.currentEpoch(), snap.epoch());
    assertArrayEquals(m.liveEpochNonce(), snap.live());
    assertArrayEquals(m.nextEpochNonce(), snap.next());
    assertEquals(m.nextEpochNonceFrozen(), snap.nextFrozen());
  }

  /**
   * (-) While the follow ticks across an epoch boundary, every snapshot pairs an epoch with ITS
   * own η: never the new η with the old epoch (check writes nonces before the epoch).
   */
  @Test
  void aReaderNeverSeesTheNewNonceWithTheOldEpoch() throws Exception {
    EpochSchedule epochs = EpochSchedule.forNetwork("preview");
    HeaderMonitor m = monitor();
    m.setEnforce(false); // monitor posture: the boundary tick is kept (no live distribution wired)
    long e0 = m.currentEpoch();
    byte[] eta0 = m.liveEpochNonce();
    m.check(header(SNAPSHOT_BLOCK_NO + 1, 450, SNAPSHOT_HASH, 0x22));
    AtomicBoolean stop = new AtomicBoolean();
    AtomicInteger torn = new AtomicInteger();
    Thread reader =
        new Thread(
            () -> {
              while (!stop.get()) {
                HeaderMonitor.EpochSnapshot s = m.epochSnapshot();
                if (s.epoch() == e0 && !Arrays.equals(s.live(), eta0)) {
                  torn.incrementAndGet();
                }
              }
            });
    reader.start();
    long slot = epochs.firstSlotOf(e0 + 1) + 5;
    m.check(header(SNAPSHOT_BLOCK_NO + 2, slot, filled(32, 0x01), 0x24));
    Thread.sleep(50);
    stop.set(true);
    reader.join();
    assertEquals(e0 + 1, m.epochSnapshot().epoch(), "precondition: the boundary was crossed");
    assertEquals(0, torn.get(), "the old epoch is never paired with the new η");
    assertArrayEquals(m.liveEpochNonce(), m.epochSnapshot().live());
  }

  // ---- fixtures ---------------------------------------------------------------------------

  /** One follow step: check the header, then store the block (counting the adoption). */
  private static void follow(ChainDb db, HeaderMonitor m, BlockHeader h, AtomicInteger adopted) {
    byte[] body = new byte[] {0x01};
    ChainDb.Block block =
        new ChainDb.Block(h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), h.rawHeader(), body);
    NodeFollower.checkHeaderThenAdopt(
        db,
        h,
        m,
        () -> {
          adopted.incrementAndGet();
          NodeFollower.persistFollowedBlock(
              db, null, new LedgerPoint(h.slot(), h.headerHash()), block, body);
        });
  }

  private static ChainDb chain(Path dir) {
    return new ChainDb(
        new ImmutableDb(dir.resolve("immutable")),
        2160,
        new ChainExtension.Parent(SNAPSHOT_BLOCK_NO, SNAPSHOT_SLOT, SNAPSHOT_HASH),
        false);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  private static HeaderMonitor monitor() {
    HeaderMonitor monitor =
        new HeaderMonitor(
            seed(),
            0L,
            EpochSchedule.forNetwork("preview"),
            new PoolDistribution(List.of(), 0L),
            Map.of(),
            Ratio.of(1, 20),
            WINDOW,
            129_600,
            62,
            (raw, nonce, sigma, f, kesPeriod, kesEvolutions, leadership, vrfHash) -> true);
    monitor.setEnforce(true);
    return monitor;
  }

  private static BlockHeader header(long blockNo, long slot, byte[] prevHash, int vrf) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        blockNo,
        slot,
        prevHash,
        ISSUER,
        filled(64, vrf),
        1L,
        filled(32, 0x44),
        0L,
        9L,
        0L,
        new byte[] {(byte) vrf, (byte) (slot >> 8), (byte) slot, (byte) blockNo});
  }
}
