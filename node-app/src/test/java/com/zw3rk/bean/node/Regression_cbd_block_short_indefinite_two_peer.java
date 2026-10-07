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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * CBD cluster {@code block-indef-outer-array-crash}, two-peer regression. An attacker peer serves
 * two blocks framed as {@code [7, [_ header]]} (an indefinite block record holding only the header)
 * whose headers commit Blake2b-256 of the empty string, the body hash of a block with no segments.
 * Before the arity fix the fetch gate accepted that body hash and the adopt path crashed with an
 * index error, so the longer attacker chain stopped selection and the honest block one shorter was
 * never adopted. Now {@code BlockView.decode} refuses the record at fetch ("undecodable block"),
 * and the honest peer's block is the tip. The Conway rule: cardano-ledger {@code a8202cd7f3},
 * {@code eras/conway/impl/src/Cardano/Ledger/Conway/BlockBody.hs:47-55} ({@code const 5}); it
 * mirrors dataset {@code conway:block/invalid-zap-0/00001-7827cd9ca87acb0a} without its bytes. The
 * variant whose body decodes at fetch but fails at adopt belongs to the chain-selection work.
 */
final class Regression_cbd_block_short_indefinite_two_peer {

  private static final List<byte[]> EMPTY_BODY =
      List.of(
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  private static final Tip PEER_TIP_AHEAD = new Tip(Point.at(1000, filled(32, 0x99)), 10);

  @Test
  @Timeout(240)
  void anAdoptFailingLongerCandidateDoesNotKeepTheHonestOneOut(@TempDir Path dir) throws Exception {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    try {
      byte[] prev = new byte[0];
      for (int n = 0; n <= 3; n++) {
        byte[] h = ns8(praosHeader(n, 100L * n, prev, 0x40, 4, merkle(EMPTY_BODY)));
        db.addBlock(toBlock(h));
        prev = BlockHeader.decode(h).headerHash();
      }
      byte[] tip3 = db.tip().orElseThrow().hash();

      // Honest: block 4 on the tip, a valid body.
      byte[] honestHdr = praosHeader(4, 400, tip3, 0x41, 4, merkle(EMPTY_BODY));
      byte[] honestBlock = definite(7, honestHdr, EMPTY_BODY);

      // Attacker: blocks 4' and 5', both with a body the adopt path refuses; longer than honest.
      byte[] bad4Hdr = praosHeader(4, 410, tip3, 0x42, 0, merkle(List.of()));
      byte[] bad4Hash = BlockHeader.decodeConway(bad4Hdr).headerHash();
      byte[] bad5Hdr = praosHeader(5, 420, bad4Hash, 0x43, 0, merkle(List.of()));
      byte[] bad4Block = indefiniteHeaderOnly(7, bad4Hdr);
      byte[] bad5Block = indefiniteHeaderOnly(7, bad5Hdr);

      CertStateTracker sink =
          new CertStateTracker(
              CertState.EMPTY, () -> new ProtocolParams(0, 0, 2_000_000, 500_000_000), 10);
      ScriptedPeer honest =
          new ScriptedPeer(Point.at(300, tip3), List.of(ns8(honestHdr)), List.of(honestBlock));
      ScriptedPeer attacker =
          new ScriptedPeer(
              Point.at(300, tip3),
              List.of(ns8(bad4Hdr), ns8(bad5Hdr)),
              List.of(bad4Block, bad5Block));
      Map<String, MultiPeerFollower.PeerSession> sessions =
          Map.of("honest-peer", honest, "attacker-peer", attacker);
      MultiPeerFollower follower =
          new MultiPeerFollower(
              db,
              new ReorgCoordinator(db, sink),
              new MultiPeerSelection(ChainOrder.conway()),
              validatorFactory(),
              8,
              sessions::get,
              Point.ORIGIN,
              0L,
              MultiPeerConfig.builder().activeSlotsPerSecond(0.05).build());

      Thread a =
          Thread.ofVirtual()
              .start(() -> follower.runPeer("attacker-peer", () -> !attacker.drained()));
      Thread h =
          Thread.ofVirtual().start(() -> follower.runPeer("honest-peer", () -> !honest.drained()));
      a.join(60_000);
      h.join(60_000);
      for (int i = 0; i < 12; i++) {
        follower.runSelectionTick(follower::selectAndMaybeSwitch);
      }

      byte[] honestHash = BlockHeader.decodeConway(honestHdr).headerHash();
      var tip = db.tip().orElseThrow();
      assertTrue(tip.blockNo() >= 4, "the chain must move past the old tip");
      assertArrayEquals(honestHash, tip.hash(), "the honest candidate must be the adopted tip");
      assertEquals(1, honest.connects.get(), "the honest peer must connect exactly once");
    } finally {
      db.close();
    }
  }

  // ---------------------------------------------------------------- fixtures

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] merkle(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  /** A 10-field Praos header {@code [header_body, body_signature]} committing {@code bodyHash}. */
  private static byte[] praosHeader(
      long blockNo, long slot, byte[] prevHash, int vrf, long bodySize, byte[] bodyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeBytes(prevHash)
        .writeBytes(filled(32, 0xA0))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, vrf))
        .writeBytes(filled(80, 0x44))
        .writeUInt(bodySize)
        .writeBytes(bodyHash)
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

  /** {@code [era, [header, seg…]]} with a DEFINITE block record of {@code 1 + segs} elements. */
  private static byte[] definite(int era, byte[] header, List<byte[]> segs) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(era)
            .writeArrayHeader(1 + segs.size())
            .writeEncoded(header);
    for (byte[] s : segs) {
      w.writeEncoded(s);
    }
    return w.toByteArray();
  }

  /** {@code [era, [_ header]]}: an indefinite-length block record holding only the header. */
  private static byte[] indefiniteHeaderOnly(int era, byte[] header) {
    java.io.ByteArrayOutputStream o = new java.io.ByteArrayOutputStream();
    o.write(0x82);
    o.write(era);
    o.write(0x9f);
    o.writeBytes(header);
    o.write(0xff);
    return o.toByteArray();
  }

  private static long slotOf(byte[] block) {
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(block));
    r.readArrayHeader();
    r.readUInt();
    r.readArrayHeader();
    byte[] hdr = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    return BlockHeader.decodeConway(hdr).slot();
  }

  private static byte[] ns8(byte[] praosHeader) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(praosHeader)
        .toByteArray();
  }

  private static ChainDb.Block toBlock(byte[] ns8) {
    BlockHeader h = BlockHeader.decode(ns8);
    return new ChainDb.Block(
        h.blockNo(),
        h.slot(),
        h.headerHash(),
        h.prevHash(),
        ns8,
        definite(7, h.rawHeader(), EMPTY_BODY));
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

  /** Announces its headers, then AwaitReply, then Done; serves the blocks within a fetch range. */
  private static final class ScriptedPeer extends SplitPeerSessionAdapter {
    private final Point intersect;
    private final ArrayDeque<ChainSyncMessage> queue = new ArrayDeque<>();
    private final List<byte[]> blocks;
    final java.util.concurrent.atomic.AtomicInteger connects =
        new java.util.concurrent.atomic.AtomicInteger();

    ScriptedPeer(Point intersect, List<byte[]> ns8Headers, List<byte[]> blocks) {
      this.intersect = intersect;
      this.blocks = blocks;
      queue.add(new ChainSyncMessage.RollBackward(intersect, PEER_TIP_AHEAD));
      for (byte[] hdr : ns8Headers) {
        queue.add(new ChainSyncMessage.RollForward(hdr, PEER_TIP_AHEAD));
      }
      queue.add(new ChainSyncMessage.AwaitReply());
    }

    synchronized boolean drained() {
      return queue.isEmpty();
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      connects.incrementAndGet();
      return new ChainSyncMessage.IntersectFound(intersect, PEER_TIP_AHEAD);
    }

    @Override
    protected synchronized ChainSyncMessage receiveSentRequest() {
      if (queue.isEmpty()) {
        return new ChainSyncMessage.Done();
      }
      return queue.removeFirst();
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      List<byte[]> out = new ArrayList<>();
      for (byte[] b : blocks) {
        long slot = slotOf(b);
        if (slot >= from.slotNo() && slot <= to.slotNo()) {
          out.add(b);
        }
      }
      return out;
    }

    @Override
    public void close() {}
  }
}
