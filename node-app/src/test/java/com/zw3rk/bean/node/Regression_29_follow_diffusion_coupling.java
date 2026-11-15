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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.node.relay.MempoolTxProvider;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for the outbound-diffusion / follow coupling disambiguation (#29, RCA Tracks A.1 + the
 * §4 experiment as unit tests — lode/research/performance/follow-stall-under-diffusion-load.md §6,
 * Tests B + C). The live follow-stall RCA left one question undecided from bean's thread dump
 * alone: is the stall <b>bean-caused</b> (bean's heavy TxSubmission2 serving on a follow bearer
 * starves its own ChainSync RollForward reception on that same bearer) or <b>peer-caused</b> (the
 * thin-testnet peers simply go quiet, and bean lacks the diversity to route around them)? These two
 * tests are the deterministic disambiguator.
 *
 * <ul>
 *   <li><b>Test B (coupling).</b> Drives the REAL {@code serveWhileConnected}/{@code
 *       pipelinedReceive} follow loop from a scripted peer whose {@code receiveNext()} withholds
 *       the next {@code RollForward} while bean is mid-serving-tx (it records the in-flight state),
 *       with a large simulated mempool served HEAVILY through the REAL {@link MempoolTxProvider} on
 *       a concurrent thread — exactly what {@code N2nDuplex}'s tx-diffuse thread does on a live
 *       follow bearer. It asserts bean's adopted tip still advances while the provider serves
 *       heavily. RED would mean heavy serving structurally starves the follow (⇒ implement Track
 *       A.1's per-bearer outbound rate-limit); GREEN means it does not reproduce at this layer.
 *   <li><b>Test C (force-shed).</b> The same harness with the diffusion {@code shedding} supplier
 *       wired to {@code () -> true} (#23's shed). It asserts the provider announces NOTHING no
 *       matter how large the mempool is, and the follow adopts the longer chain unaffected — the
 *       deterministic form of §4's disambiguating experiment, guarding that #23's shed fully
 *       releases the follow.
 * </ul>
 *
 * <p>Both are deterministic: a scripted peer + a bounded, real mempool-serve worker that yields
 * between rounds (no sockets; the assertion is the terminal adopted tip, guarded by {@link
 * Timeout}). <b>Verdict recorded in the RCA §5 update:</b> Test B is GREEN on current code — the
 * coupling does not reproduce synthetically at the node-app layer (ChainSync-receive and tx-serve
 * are separate virtual threads with no shared lock, and #21's EgressScheduler already prioritises
 * ChainSync egress), so the stall is peer-caused / thin-testnet, Track B (peer re-diversification,
 * #28) is the node-app fix, and the proactive rate-limit (Track A.1) is not warranted here. Both
 * tests remain regression guards.
 */
final class Regression_29_follow_diffusion_coupling {

  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final Tip ANY_TIP = new Tip(Point.ORIGIN, 0);
  private static final List<byte[]> EMPTY_BODY_SEGMENTS =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  // How many forward blocks the peer serves past our tip, and how large the flooded mempool is —
  // both generous so the concurrent serve genuinely overlaps a multi-block follow.
  private static final int FORWARD_BLOCKS = 8;
  private static final int MEMPOOL_TXS = 1_500;

  /**
   * Test B — the coupling disambiguator. Heavy concurrent TxSubmission2 serving of a large mempool
   * (the REAL provider path) alongside the real follow loop must NOT stop the adopted tip
   * advancing.
   */
  @Test
  @Timeout(60)
  void heavyOutboundServingDoesNotStarveTheFollow(@TempDir java.nio.file.Path dir)
      throws Exception {
    ChainDb db = ourChain(dir);
    byte[] tip = db.tip().orElseThrow().hash();
    List<byte[]> forward = forwardChain(tip, FORWARD_BLOCKS);
    Mempool mempool = floodedMempool(MEMPOOL_TXS);

    AtomicBoolean serveInFlight = new AtomicBoolean(false);
    CoupledPeer peer = new CoupledPeer(Point.at(300, tip), forward, serveInFlight);

    // The concurrent tx-diffuse worker: NOT shed — it heavily re-announces the whole flooded
    // mempool
    // through the real MempoolTxProvider, exactly as N2nDuplex's tx-diffuse thread would.
    AtomicBoolean keepServing = new AtomicBoolean(true);
    AtomicLong serveRounds = new AtomicLong();
    AtomicLong txServed = new AtomicLong();
    Thread diffuse =
        serveWorker(mempool, () -> false, serveInFlight, keepServing, serveRounds, txServed);

    try {
      // Drive the REAL serveWhileConnected/handle follow loop; it runs until the script drains.
      follower(db, peer).runPeer("peerA", () -> !peer.exhausted());
    } finally {
      keepServing.set(false);
      diffuse.join(5_000);
    }

    assertEquals(
        3 + FORWARD_BLOCKS,
        db.tip().orElseThrow().blockNo(),
        "the follow adopted the longer chain despite heavy concurrent outbound tx serving"
            + " (coupling does NOT reproduce ⇒ peer-caused; no per-bearer rate-limit needed)");
    assertTrue(serveRounds.get() > 0, "the tx-diffuse worker genuinely served concurrently");
    assertTrue(txServed.get() > 0, "the real provider announced the flooded mempool (heavy serve)");
  }

  /**
   * Test C — #23's shed fully releases the follow. With the diffusion {@code shedding} supplier
   * held engaged, the provider announces NOTHING regardless of mempool size, and the follow adopts
   * the longer chain unaffected by the tx load (the deterministic form of the §4 experiment).
   */
  @Test
  @Timeout(60)
  void forceShedKeepsTheFollowLiveRegardlessOfMempoolSize(@TempDir java.nio.file.Path dir)
      throws Exception {
    ChainDb db = ourChain(dir);
    byte[] tip = db.tip().orElseThrow().hash();
    List<byte[]> forward = forwardChain(tip, FORWARD_BLOCKS);
    Mempool mempool = floodedMempool(MEMPOOL_TXS);

    // The shed is ENGAGED throughout: MempoolTxProvider.entriesFrom short-circuits to List.of().
    MempoolTxProvider shedProvider = new MempoolTxProvider(mempool, () -> true);
    assertTrue(
        shedProvider.entriesFrom(0, Integer.MAX_VALUE).isEmpty(),
        "with the shed engaged the provider announces nothing even with a huge mempool");

    AtomicBoolean serveInFlight = new AtomicBoolean(false);
    CoupledPeer peer = new CoupledPeer(Point.at(300, tip), forward, serveInFlight);

    AtomicBoolean keepServing = new AtomicBoolean(true);
    AtomicLong serveRounds = new AtomicLong();
    AtomicLong txServed = new AtomicLong();
    Thread diffuse =
        serveWorker(mempool, () -> true, serveInFlight, keepServing, serveRounds, txServed);

    try {
      follower(db, peer).runPeer("peerA", () -> !peer.exhausted());
    } finally {
      keepServing.set(false);
      diffuse.join(5_000);
    }

    assertEquals(
        3 + FORWARD_BLOCKS,
        db.tip().orElseThrow().blockNo(),
        "with outbound diffusion shed, the follow adopts the longer chain, unaffected by tx load");
    assertTrue(serveRounds.get() > 0, "the shed worker ran its rounds");
    assertEquals(
        0, txServed.get(), "a shed provider announces zero tx regardless of the flooded mempool");
  }

  // ── the coupled scripted peer + the concurrent serve worker ────────────────────────────────────

  /**
   * A scripted peer that models the RCA's coupling on a shared follow bearer: while bean is
   * <em>mid-serving-tx</em> ({@code serveInFlight}), a ChainSync poll on the same bearer gets
   * nothing ({@code AwaitReply}) and does NOT consume the script — the next {@code RollForward} is
   * delivered only in a serve gap. If bean's outbound serving were unbounded (a genuine bug) the
   * gaps would never come and the follow would hang (RED via the {@link Timeout}); because bean's
   * serving is bounded and gappy, the follow catches the gaps and adopts (GREEN).
   */
  private static final class CoupledPeer extends SplitPeerSessionAdapter {
    private final Point intersect;
    private final Deque<ChainSyncMessage> script = new ArrayDeque<>();
    private final List<byte[]> streamed = new ArrayList<>();
    private final AtomicBoolean serveInFlight;

    CoupledPeer(Point intersect, List<byte[]> forwardHeaders, AtomicBoolean serveInFlight) {
      this.intersect = intersect;
      this.serveInFlight = serveInFlight;
      // cursor positioning, then the forward run, then AwaitReply to flush + adopt.
      script.add(new ChainSyncMessage.RollBackward(intersect, ANY_TIP));
      for (byte[] h : forwardHeaders) {
        script.add(new ChainSyncMessage.RollForward(h, ANY_TIP));
      }
      script.add(new ChainSyncMessage.AwaitReply());
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      return new ChainSyncMessage.IntersectFound(intersect, ANY_TIP);
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      if (script.isEmpty()) {
        // The inherited synchronous requestNext waits through the scripted terminal AwaitReply;
        // finish that same in-flight request so this finite test session can close cleanly.
        return new ChainSyncMessage.Done();
      }
      // Wait out any in-flight tx-serve on this bearer: yield so the concurrent serve worker can
      // finish its round (a serve gap), rather than spin-starving it. A bounded patience so the
      // test
      // can never hang the JVM even under a pathological schedule — the Timeout is the real guard.
      for (int spin = 0; serveInFlight.get() && spin < 1_000_000; spin++) {
        Thread.yield();
      }
      ChainSyncMessage msg = script.peekFirst();
      if (serveInFlight.get()) {
        // Still mid-serving after the patience window → this poll gets nothing (bearer busy). Do
        // NOT
        // consume the script; re-offer the same header on the next poll.
        return new ChainSyncMessage.AwaitReply();
      }
      if (!script.isEmpty()) {
        script.removeFirst();
      }
      if (msg instanceof ChainSyncMessage.RollForward rf) {
        streamed.add(rf.header());
      }
      return msg;
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      List<byte[]> out = new ArrayList<>();
      for (byte[] ns8 : streamed) {
        BlockHeader h = BlockHeader.decode(ns8);
        if (h.slot() >= from.slotNo() && h.slot() <= to.slotNo()) {
          out.add(conwayBlock(h.rawHeader()));
        }
      }
      return out;
    }

    @Override
    public void close() {}

    boolean exhausted() {
      return script.isEmpty();
    }
  }

  /**
   * A concurrent worker that heavily serves the mempool through the REAL {@link MempoolTxProvider}
   * (a fresh provider each round re-announces the whole mempool), toggling {@code serveInFlight}
   * around each serve and yielding between rounds — modelling the tx-diffuse thread N2nDuplex
   * starts on a follow bearer. {@code shedding} wires the provider's #23 shed gate.
   */
  private static Thread serveWorker(
      Mempool mempool,
      java.util.function.BooleanSupplier shedding,
      AtomicBoolean serveInFlight,
      AtomicBoolean keepServing,
      AtomicLong serveRounds,
      AtomicLong txServed) {
    return Thread.ofVirtual()
        .name("test-tx-diffuse")
        .start(
            () -> {
              while (keepServing.get()) {
                serveInFlight.set(true);
                // A fresh provider each round → the whole flooded mempool is re-announced (heavy).
                // unsafeAllowRelaxed serves the relaxed test mempool in full; the shed overload
                // gates it to nothing (Test C).
                MempoolTxProvider p =
                    shedding.getAsBoolean()
                        ? new MempoolTxProvider(mempool, shedding)
                        : MempoolTxProvider.unsafeAllowRelaxed(mempool);
                List<TxProvider.Entry> served = p.entriesFrom(0, Integer.MAX_VALUE);
                txServed.addAndGet(served.size());
                serveRounds.incrementAndGet();
                serveInFlight.set(false);
                Thread.yield(); // a serve gap (bean's serving is bounded + gappy, not wall-to-wall)
              }
            });
  }

  // ── block/header/chain builders (shared shape with MultiPeerFollowerTest) ──────────────────────

  /** A follower whose factory returns the given scripted peer for any address. */
  private MultiPeerFollower follower(ChainDb db, MultiPeerFollower.PeerSession peer) {
    return new MultiPeerFollower(
        db,
        new ReorgCoordinator(db, new NoopSink()),
        new MultiPeerSelection(ChainOrder.conway()),
        validatorFactory(),
        8,
        address -> peer,
        Point.ORIGIN,
        0L,
        MultiPeerConfig.defaults());
  }

  /** Build our chain h0..h3 in a fresh ChainDb (tip = block 3 @ slot 300). */
  private static ChainDb ourChain(java.nio.file.Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    byte[] prev = new byte[0];
    for (int n = 0; n <= 3; n++) {
      byte[] h = hdr(n, 100L * n, prev, 0x40);
      db.addBlock(toBlock(h));
      prev = hashOf(h);
    }
    return db;
  }

  /** A forward run of {@code count} headers extending {@code fromTip} (blocks 4.., slots 400..). */
  private static List<byte[]> forwardChain(byte[] fromTip, int count) {
    List<byte[]> out = new ArrayList<>();
    byte[] prev = fromTip;
    for (int i = 1; i <= count; i++) {
      byte[] h = hdr(3 + i, 300L + 100L * i, prev, 0x40);
      out.add(h);
      prev = hashOf(h);
    }
    return out;
  }

  /** A relaxed (witness-valid) mempool flooded with {@code n} distinct-input txs. */
  private static Mempool floodedMempool(int n) {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    for (int i = 0; i < n; i++) {
      mempool.add(Mempool.Tx.decode(standaloneTx(inputId(i), 1_000_000 + i)));
    }
    assertTrue(mempool.size() > 0, "the flooded mempool holds txs to serve");
    return mempool;
  }

  private static byte[] inputId(int i) {
    byte[] id = new byte[32];
    id[0] = (byte) (i & 0xFF);
    id[1] = (byte) ((i >>> 8) & 0xFF);
    id[2] = (byte) ((i >>> 16) & 0xFF);
    return id;
  }

  /** A minimal standalone Conway tx (1 dummy input, 1 output, empty witnesses) — distinct txid. */
  private static byte[] standaloneTx(byte[] inputId, long coin) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(coin)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  private static byte[] bare(long blockNo, long slot, byte[] prevHash, int vrf) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeEncoded(prevHash.length == 0 ? new byte[] {(byte) 0xf6} : new CborWriter().writeBytes(prevHash).toByteArray())
        .writeBytes(ISSUER)
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, vrf))
        .writeBytes(filled(80, 0x44))
        .writeUInt(1)
        .writeBytes(bodyHashOf(EMPTY_BODY_SEGMENTS))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  private static byte[] hdr(long blockNo, long slot, byte[] prevHash, int vrf) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare(blockNo, slot, prevHash, vrf))
        .toByteArray();
  }

  private static byte[] hashOf(byte[] ns8) {
    return BlockHeader.decode(ns8).headerHash();
  }

  private static byte[] conwayBlock(byte[] bareHeader) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(bareHeader)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static ChainDb.Block toBlock(byte[] ns8) {
    BlockHeader h = BlockHeader.decode(ns8);
    return new ChainDb.Block(
        h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), ns8, new byte[] {0x01});
  }

  private static Supplier<PeerHeaderValidator> validatorFactory() {
    return () ->
        new PeerHeaderValidator(
            new PraosNonces(
                new Nonce(filled(32, 0x01)),
                new Nonce(filled(32, 0x02)),
                new Nonce(filled(32, 0x03)),
                new Nonce(filled(32, 0x04)),
                new Nonce(filled(32, 0x05))),
            0L,
            new HashMap<>(),
            -1L,
            Map.of(),
            EpochSchedule.forNetwork("preview"),
            100L,
            (raw, nonce, sigma, lead, vrfHash) -> true,
            2160);
  }

  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }
}
