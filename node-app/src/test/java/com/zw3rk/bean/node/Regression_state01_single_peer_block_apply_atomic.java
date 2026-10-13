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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for STATE-01 / finding A1 (2026-07-15 code+security review): on the <b>single-peer
 * fallback</b> follow path ({@code --target} without {@code --peers}), a followed block's
 * application across the chain store and the ledger sinks must be <b>atomic</b> — a decode/mutation
 * throw after partial application must leave <em>no</em> partial state, and a clean retry must
 * reproduce exactly the no-fault state.
 *
 * <p>Three containment fixes, exercised here by fault injection at every boundary:
 *
 * <ol>
 *   <li>{@link CompositeBlockSink#applyBlock} fans out atomically — a later sink throwing rewinds
 *       the sinks that already committed this block (the multi-peer {@code ReorgCoordinator} path
 *       already did this; the single-peer composite did not).
 *   <li>{@link LedgerStateTracker#applyBlock} self-rolls-back its open undo frame when a
 *       decode/mutation throws after {@code beginBlock} (previously it left the frame open — and
 *       {@code recordBlock}'s mutation orphaned — for the next {@code beginBlock} to clobber).
 *   <li>{@link NodeFollower#persistFollowedBlock} rolls the ledger sink back to the parent
 *       <em>alongside</em> the chain store, so the two never desync.
 * </ol>
 */
final class Regression_state01_single_peer_block_apply_atomic {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static LedgerPoint pt(long slot, int b) {
    return new LedgerPoint(slot, filled(32, b));
  }

  /**
   * A minimal stateful {@link BlockSink} that records its applied points as a stack and, like the
   * real UTxO sink, exposes an {@link #appliedPoint()} and rewinds on {@link #rollbackTo}. Its
   * fault is toggleable so a single instance models both the failing apply and the clean retry.
   */
  private static final class RecordingSink implements BlockSink {
    private final Deque<LedgerPoint> points = new ArrayDeque<>();
    boolean faulted;

    RecordingSink(LedgerPoint seed) {
      if (seed != null) {
        points.addLast(seed);
      }
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      if (faulted) {
        throw new RuntimeException("injected sink fault");
      }
      points.addLast(point);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      while (!points.isEmpty() && points.peekLast().slot() > point.slot()) {
        points.removeLast();
      }
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.ofNullable(points.peekLast());
    }

    LedgerPoint tip() {
      return points.peekLast();
    }
  }

  // ---- (1) CompositeBlockSink: atomic fan-out ------------------------------------------------

  @Test
  void compositeFanOutIsAtomicWhenAnyLaterSinkThrows() {
    // Inject the throw at EACH position in a 3-sink composite: every sink that already committed
    // the
    // block must be rewound to the parent, so after the failure ALL sinks read the parent point; a
    // clean retry then advances all of them to the block point (identical to a no-fault apply).
    for (int faultAt = 0; faultAt < 3; faultAt++) {
      LedgerPoint parent = pt(10, 0x10);
      LedgerPoint block = pt(20, 0x20);
      RecordingSink s0 = new RecordingSink(parent);
      RecordingSink s1 = new RecordingSink(parent);
      RecordingSink s2 = new RecordingSink(parent);
      List<RecordingSink> sinks = List.of(s0, s1, s2);
      sinks.get(faultAt).faulted = true;
      CompositeBlockSink composite = new CompositeBlockSink(List.of(s0, s1, s2));

      assertThrows(
          RuntimeException.class,
          () -> composite.applyBlock(block, filled(4, 0xAB)),
          "the throwing sink propagates the fault out of the composite");
      for (RecordingSink s : sinks) {
        assertEquals(
            parent.slot(),
            s.tip().slot(),
            "fault@" + faultAt + ": every sink is left at the parent — no partial fan-out");
      }

      // Clean retry: the same composite (fault cleared) advances every sink to the block point.
      sinks.get(faultAt).faulted = false;
      assertDoesNotThrow(() -> composite.applyBlock(block, filled(4, 0xAB)));
      for (RecordingSink s : sinks) {
        assertEquals(
            block.slot(), s.tip().slot(), "fault@" + faultAt + ": clean retry advances every sink");
      }
    }
  }

  // ---- (2) NodeFollower.persistFollowedBlock: chain store + ledger roll back together --------

  @Test
  void persistFollowedBlockRollsLedgerAndChainStoreBackTogether(@TempDir Path dir) {
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] h1 = filled(32, 0x11);
    byte[] h2 = filled(32, 0x22);
    assertTrue(
        chainDb.addBlock(
            new ChainDb.Block(1, 10, h1, new byte[0], filled(4, 0x01), filled(8, 0xAA))),
        "seed the parent block h1");

    // A composite whose FIRST sink applies cleanly and whose SECOND sink throws: the classic
    // partial-fan-out. Both are seeded at the parent (slot 10) — as the live sinks are.
    RecordingSink good = new RecordingSink(new LedgerPoint(10, h1));
    RecordingSink failing = new RecordingSink(new LedgerPoint(10, h1));
    failing.faulted = true;
    CompositeBlockSink ledger = new CompositeBlockSink(List.of(good, failing));

    ChainDb.Block b2 = new ChainDb.Block(2, 20, h2, h1, filled(4, 0x02), filled(8, 0xBB));
    assertThrows(
        RuntimeException.class,
        () ->
            NodeFollower.persistFollowedBlock(
                chainDb, ledger, new LedgerPoint(20, h2), b2, filled(8, 0xBB)));

    assertArrayEquals(
        h1, chainDb.tip().orElseThrow().hash(), "chain store rewound to the parent h1");
    assertEquals(
        10, good.tip().slot(), "the already-applied ledger sink is rewound to the parent too");
    assertArrayEquals(
        h1, good.tip().hash(), "…at the parent's exact point (chain store + ledger in lockstep)");

    // Clean retry (fault cleared): the block advances both the chain store and every ledger sink.
    failing.faulted = false;
    NodeFollower.persistFollowedBlock(
        chainDb, ledger, new LedgerPoint(20, h2), b2, filled(8, 0xBB));
    assertArrayEquals(
        h2, chainDb.tip().orElseThrow().hash(), "retry advances the chain store to h2");
    assertEquals(20, good.tip().slot(), "retry advances the ledger sink to h2");
    assertEquals(20, failing.tip().slot(), "…and the previously-failing sink too");
    chainDb.close();
  }

  // ---- (3) LedgerStateTracker.applyBlock: atomic across the decode/mutation boundary ----------

  /**
   * Build a Dijkstra (arm-8) ranking block with a valid 10-field Praos header (so {@code
   * issuerPoolId} / {@code recordBlock} succeed) wrapping the given raw transaction bodies.
   * Mirrors {@code LedgerStateTrackerTest.dijkstraBlock}.
   *
   * <p><b>Note on fault injection.</b> A bogus transaction <em>body</em> is no longer a usable
   * fault here: {@code ConwayBlockBody} contains a transaction it cannot decode to that one
   * transaction, so the block decodes and adopts (the magic-164 wedge fix of 2026-09-16 — see
   * {@code Regression_undecodable_tx_body_contained_not_wedging}). A malformed {@code
   * transaction_bodies} SEGMENT still fails the block outright, which is the right fault for this
   * test: it is a block bean cannot read at all, not one poisoned transaction. Use {@link
   * #dijkstraBlockWithRawBodySegment}.
   */
  private static byte[] dijkstraBlock(long slot, byte[] issuerVkey, byte[]... txBodies) {
    byte[] header = praosHeader(slot, issuerVkey);
    CborWriter txSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (byte[] b : txBodies) {
      txSeg.writeEncoded(b);
    }
    // transaction_witness_sets: one empty witness set per body (b == w, D-BVEC).
    CborWriter witSeg = new CborWriter().writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      witSeg.writeMapHeader(0);
    }
    return dijkstraBlockWithHeaderAndBodySegment(
        header, txSeg.toByteArray(), witSeg.toByteArray());
  }

  /** The valid 10-field Praos header these blocks share. */
  private static byte[] praosHeader(long slot, byte[] issuerVkey) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1) // 0 block_number
        .writeUInt(slot) // 1 slot
        .writeNull() // 2 prev_hash
        .writeBytes(issuerVkey) // 3 issuer_vkey
        .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33)) // 5 vrf_cert = [output, proof]
        .writeBytes(filled(80, 0x44))
        .writeUInt(0) // 6 block_body_size
        .writeBytes(filled(32, 0x00)) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0) // 8 operational_cert
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0) // 9 protocol_version
        .writeBytes(filled(448, 0x77)) // body_signature (kes)
        .toByteArray();
  }

  /**
   * As {@link #dijkstraBlock}, but with an arbitrary raw {@code transaction_bodies} segment — the
   * block-level shape fault this test needs. A bare CBOR uint there makes {@code
   * ConwayShapedBody.of} throw <em>after</em> {@code beginBlock}+{@code advanceEpochTo}+{@code
   * recordBlock} have already mutated: the exact mid-apply boundary A1 must unwind.
   */
  private static byte[] dijkstraBlockWithRawBodySegment(
      long slot, byte[] issuerVkey, byte[] bodiesSegment) {
    byte[] header = praosHeader(slot, issuerVkey);
    byte[] noWitnesses = new CborWriter().writeArrayHeader(0).toByteArray();
    return dijkstraBlockWithHeaderAndBodySegment(header, bodiesSegment, noWitnesses);
  }

  private static byte[] dijkstraBlockWithHeaderAndBodySegment(
      byte[] header, byte[] bodiesSegment, byte[] witnessesSegment) {
    byte[] emptyArray = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // Dijkstra cardanoBlock union arm
        .writeArrayHeader(7)
        .writeEncoded(header)
        .writeEncoded(bodiesSegment) // 0 transaction_bodies
        .writeEncoded(witnessesSegment) // 1 transaction_witness_sets
        .writeEncoded(emptyMap) // 2 auxiliary_data_set
        .writeEncoded(emptyArray) // 3 invalid_transactions
        .writeNull() // 4 leios_cert
        .writeNull() // 5 peras_cert
        .toByteArray();
  }

  /** transaction_body { 0: inputs=[], 1: outputs=[], 2: fee=0 } — a minimal valid body. */
  private static byte[] plainBody() {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  private static LedgerStateTracker seededTracker() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L); // currentEpoch 0 (so advanceEpochTo is well-formed)
    // The schedule constructor enables the per-block undo journal — the machinery A1 hardens.
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  @Test
  void trackerBlockApplyIsAtomicOnAMidApplyThrow() {
    byte[] issuerVkey = filled(32, 0xC0);
    String issuerPool = HexFormat.of().formatHex(Blake2b.hash224(issuerVkey));

    // A block whose header parses (recordBlock runs, counting a block for the issuer) but whose
    // transaction_bodies SEGMENT is a bare uint where an array of bodies is expected —
    // ConwayShapedBody.of throws AFTER the recordBlock mutation, inside the open undo frame.
    // (A single bogus transaction body is deliberately NOT a fault any more: ConwayBlockBody
    // contains it to that one transaction so chain adoption cannot wedge — the magic-164 fix.)
    byte[] faultBlock = dijkstraBlockWithRawBodySegment(100L, issuerVkey, new byte[] {0x00});
    LedgerStateTracker t = seededTracker();

    assertThrows(
        RuntimeException.class,
        () -> t.applyBlock(new LedgerPoint(100L, filled(32, 0xD0)), faultBlock),
        "a mid-apply body decode failure propagates");

    // No partial state: the recordBlock mutation is unwound and the tracker point never advanced.
    assertEquals(
        0L,
        t.ledgerState().blocksThisEpochOf(issuerPool),
        "recordBlock's per-pool block count is rolled back — no orphaned mutation in an open"
            + " frame");
    assertTrue(
        t.trackerPoint().isEmpty(), "the tracker point did not advance past the failed block");

    // Clean retry with a valid block at the same point: it applies (proving the open frame was
    // cleaned up — a stale frame would have made beginBlock reject the retry) and yields exactly
    // the
    // no-fault state.
    byte[] validBlock = dijkstraBlock(100L, issuerVkey, plainBody());
    assertDoesNotThrow(() -> t.applyBlock(new LedgerPoint(100L, filled(32, 0xD0)), validBlock));

    LedgerStateTracker noFault = seededTracker();
    noFault.applyBlock(new LedgerPoint(100L, filled(32, 0xD0)), validBlock);

    assertEquals(
        noFault.ledgerState().blocksThisEpochOf(issuerPool),
        t.ledgerState().blocksThisEpochOf(issuerPool),
        "faulted-then-retried block count == the no-fault apply's count");
    assertEquals(
        1L,
        t.ledgerState().blocksThisEpochOf(issuerPool),
        "exactly one block counted after the clean retry (the failed attempt left nothing behind)");
    assertEquals(
        noFault.trackerPoint().map(LedgerPoint::slot),
        t.trackerPoint().map(LedgerPoint::slot),
        "faulted-then-retried tracker point == the no-fault apply's point");
  }
}
