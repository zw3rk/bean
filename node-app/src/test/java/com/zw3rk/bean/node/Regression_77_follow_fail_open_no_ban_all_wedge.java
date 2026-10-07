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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for #77 — the follow-path fail-open durability fix (a real multi-hour production
 * outage: the preview producer wedged HARD, twice).
 *
 * <p><b>The outage.</b> A single follow-path header-validation false-reject bans the peer that
 * served that header ({@link MultiPeerFollower}, {@code fragment.extend()==false} → {@code
 * registry.ban}). When the rejected header is CANONICAL, every peer — <em>including the configured
 * bootstrap seed</em> — serves it, so bean bans them ALL, is left with no peer ahead of its tip,
 * and freezes. Two distinct bean bugs (a σ leadership under-count and a resume-time nonce
 * fast-forward) each produced the false-reject; the FATAL amplifier was the ban-all-and-wedge
 * behaviour itself.
 *
 * <p><b>The fix.</b> When a quorum of distinct peers — or a configured seed — all reject the SAME
 * header, treat it as a likely bean bug: do NOT ban them, do NOT wedge, alert loudly, and hold
 * (never adopting the unvalidated header). A single / sub-quorum adversary is still banned.
 *
 * <p>These tests fail against the old ban-all code: {@link #seedAndPeersRejectingCanonicalHeader}
 * asserts the seed is NOT banned (old code banned it on the first failed extend), and {@link
 * #quorumOfPeersRejecting} asserts not ALL rejectors are banned. The adversary-preserved invariant
 * is pinned by {@link #loneAdversaryStillBanned}. In-package (like {@link MultiPeerFollowerTest}
 * and {@link Regression_130_wrong_network_peer_banned}) to drive {@code runPeer}/{@code registry()}
 * and the stubbed {@link PeerHeaderValidator} directly.
 */
final class Regression_77_follow_fail_open_no_ban_all_wedge {

  private static final byte[] ISSUER = filled(32, 0xA0);
  private static final Tip ANY_TIP = new Tip(Point.ORIGIN, 0);

  // ---------------------------------------------------------------------------------------------
  // The outage: the seed + other peers all serve the canonical header bean false-rejects.
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(15)
  void seedAndPeersRejectingCanonicalHeader(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir); // our tip is block 3 at slot 300
    byte[] tip = db.tip().orElseThrow().hash();
    // A canonical successor that LINKS cleanly to our tip (prevHash == tip) — the reject is a
    // VALIDATION false-reject (the σ/nonce bug class), not a link failure.
    byte[] h4 = hdr(4, 400, tip, 0x40);

    Map<String, ScriptedPeer> peers = new HashMap<>();
    // "seed" is the configured bootstrap peer; "relayB"/"relayC" are discovered ledger-peers — all
    // honestly serving the same canonical block bean's (buggy) validator rejects.
    for (String id : List.of("seed", "relayB", "relayC")) {
      peers.put(id, rejectingPeer(tip, h4));
    }

    // The validator REJECTS every header (cryptoAccept=false) — stands in for the σ/nonce bug that
    // false-rejects a canonical header.
    MultiPeerFollower follower = follower(db, /* cryptoAccept= */ false, peers, Set.of("seed"));

    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    PrintStream savedErr = System.err;
    try {
      System.setErr(new PrintStream(errBuf, true));
      for (String id : List.of("seed", "relayB", "relayC")) {
        ScriptedPeer p = peers.get(id);
        follower.runPeer(id, () -> !p.exhausted());
      }
    } finally {
      System.setErr(savedErr);
    }

    // The crux: NONE of the peers are banned — the seed especially must stay in service (banning it
    // is what removed the last peer ahead and wedged the node). The old ban-all code fails here.
    assertFalse(follower.registry().isBanned("seed"), "the configured seed must NOT be banned");
    assertFalse(follower.registry().isBanned("relayB"), "an honest relay must NOT be banned");
    assertFalse(follower.registry().isBanned("relayC"), "an honest relay must NOT be banned");

    // No wedge + validation not weakened: we held at our tip, never adopting the unvalidated
    // header.
    assertEquals(
        3, db.tip().orElseThrow().blockNo(), "held at our tip — the bad header not adopted");

    // The loud alert fired, naming the fail-open and the seed involvement.
    String log = errBuf.toString();
    assertTrue(log.contains("[follow-fail-open]"), "a loud fail-open alert was emitted:\n" + log);
    assertTrue(log.contains("incl. configured seed"), "the alert flags seed involvement:\n" + log);
    assertFalse(log.contains("BANNED"), "no BANNED line was emitted:\n" + log);
  }

  // ---------------------------------------------------------------------------------------------
  // Seedless quorum path: with no seed among them, a QUORUM of distinct peers rejecting the same
  // header still fails open — so bean never bans them ALL (the amplifier is broken even seedless).
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(15)
  void quorumOfPeersRejecting(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] tip = db.tip().orElseThrow().hash();
    byte[] h4 = hdr(4, 400, tip, 0x40);

    // Six distinct discovered peers, NO seed configured. The default quorum is 3, so the amplifier
    // must break: not all six are banned.
    List<String> ids = List.of("p1", "p2", "p3", "p4", "p5", "p6");
    Map<String, ScriptedPeer> peers = new HashMap<>();
    for (String id : ids) {
      peers.put(id, rejectingPeer(tip, h4));
    }
    MultiPeerFollower follower = follower(db, false, peers, Set.of() /* no seeds */);

    for (String id : ids) {
      ScriptedPeer p = peers.get(id);
      follower.runPeer(id, () -> !p.exhausted());
    }

    long banned = ids.stream().filter(id -> follower.registry().isBanned(id)).count();
    // At most quorum-1 sub-quorum peers can be banned before the fail-open latches; the rest are
    // spared. The whole point of the fix: bean does NOT ban EVERY rejector and wedge.
    assertTrue(banned < ids.size(), "not all rejectors are banned (fail-open latched): " + banned);
    assertEquals(3, db.tip().orElseThrow().blockNo(), "our chain is untouched (nothing adopted)");
  }

  // ---------------------------------------------------------------------------------------------
  // Safety invariant preserved: a lone (sub-quorum, non-seed) adversary is still rejected + banned.
  // ---------------------------------------------------------------------------------------------

  @Test
  @Timeout(15)
  void loneAdversaryStillBanned(@TempDir java.nio.file.Path dir) {
    ChainDb db = ourChain(dir);
    byte[] tip = db.tip().orElseThrow().hash();
    byte[] h4 = hdr(4, 400, tip, 0x40);
    Map<String, ScriptedPeer> peers = Map.of("adv", rejectingPeer(tip, h4));

    MultiPeerFollower follower = follower(db, false, peers, Set.of("seed") /* adv is not a seed */);
    follower.runPeer("adv", () -> true); // returns once the peer is banned

    assertTrue(follower.registry().isBanned("adv"), "a lone non-seed adversary is still banned");
    assertEquals(3, db.tip().orElseThrow().blockNo(), "our chain is untouched");
  }

  // ================================ scaffolding ================================

  private static MultiPeerFollower follower(
      ChainDb db, boolean cryptoAccept, Map<String, ScriptedPeer> peers, Set<String> seeds) {
    MultiPeerFollower f =
        new MultiPeerFollower(
            db,
            new ReorgCoordinator(db, new NoopSink()),
            new MultiPeerSelection(ChainOrder.conway()),
            validatorFactory(cryptoAccept),
            16,
            peers::get, // address → its scripted peer
            Point.ORIGIN,
            0L,
            MultiPeerConfig.builder().seedPeers(seeds).build());
    return f;
  }

  /** A scripted peer that positions its cursor at our tip and then rolls forward {@code h4}. */
  private static ScriptedPeer rejectingPeer(byte[] tip, byte[] h4) {
    return new ScriptedPeer(
        Point.at(300, tip),
        List.of(
            new ChainSyncMessage.RollBackward(Point.at(300, tip), ANY_TIP), // cursor positioning
            new ChainSyncMessage.RollForward(h4, ANY_TIP)));
  }

  private static Supplier<PeerHeaderValidator> validatorFactory(boolean cryptoAccept) {
    return () ->
        new PeerHeaderValidator(
            seedNonces(),
            0L,
            new HashMap<>(),
            -1L,
            Map.of(),
            EpochSchedule.forNetwork("preview"),
            100L,
            (raw, nonce, sigma, lead, vrfHash) -> cryptoAccept,
            2160);
  }

  private static PraosNonces seedNonces() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  /** Build our chain h0..h3 in a fresh ChainDb. */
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

  private static ChainDb.Block toBlock(byte[] ns8) {
    BlockHeader h = BlockHeader.decode(ns8);
    return new ChainDb.Block(
        h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), ns8, new byte[] {0x01});
  }

  private static byte[] hdr(long blockNo, long slot, byte[] prevHash, int vrf) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare(blockNo, slot, prevHash, vrf))
        .toByteArray();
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
        .writeBytes(filled(32, 0xEE))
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

  private static byte[] hashOf(byte[] ns8) {
    return BlockHeader.decode(ns8).headerHash();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A scripted peer: a fixed findIntersect reply and a queue of requestNext messages. */
  private static final class ScriptedPeer extends SplitPeerSessionAdapter {
    private final Point intersect;
    private final Deque<ChainSyncMessage> script = new ArrayDeque<>();

    ScriptedPeer(Point intersect, List<ChainSyncMessage> messages) {
      this.intersect = intersect;
      this.script.addAll(messages);
    }

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      return new ChainSyncMessage.IntersectFound(intersect, ANY_TIP);
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      return script.isEmpty() ? new ChainSyncMessage.Done() : script.removeFirst();
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      return new ArrayList<>();
    }

    @Override
    public void close() {}

    boolean exhausted() {
      return script.isEmpty();
    }
  }

  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }
}
