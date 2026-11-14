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

import static com.zw3rk.bean.node.AdoptFailureSupport.awaitTrue;
import static com.zw3rk.bean.node.AdoptFailureSupport.branch;
import static com.zw3rk.bean.node.AdoptFailureSupport.follower;
import static com.zw3rk.bean.node.AdoptFailureSupport.openDb;
import static com.zw3rk.bean.node.AdoptFailureSupport.register;
import static com.zw3rk.bean.node.AdoptFailureSupport.seedChain;
import static com.zw3rk.bean.node.AdoptFailureSupport.start;
import static com.zw3rk.bean.node.FollowRegressionSupport.hashOf;
import static com.zw3rk.bean.node.FollowRegressionSupport.toBlock;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A block that fails when it is applied to the ledger sinks ends only its own candidate: selection
 * goes on with the other candidates in the same pass, the failing candidate is dropped and the
 * connection that supplied it is ended, and the block is remembered so the candidate is not fetched
 * and applied again. Upstream: an invalid block ends its candidate, goes into the invalid set, and
 * chain selection continues ({@code ouroboros-consensus release-ouroboros-consensus-4.2.0.0,
 * Storage/ChainDB/Impl/ChainSel.hs:1160-1183, :1313-1344}); the sender is disconnected ({@code
 * MiniProtocol/BlockFetch/ClientInterface.hs:192-228}).
 *
 * <p>Before the fix the exception left the selection loop: the honest candidate was never
 * considered while the failing, longer one was connected, every tick threw, and a peer whose thread
 * ran the selection was disconnected. The decoder case is hand-built: a block body the block-body
 * decoder refuses (one transaction body against zero witness sets; cardano-ledger {@code
 * a8202cd7f3}, {@code Alonzo/BlockBody/Internal.hs:220-244}) under a header that commits to its
 * segments.
 */
final class Regression_cbd_block_adopt_failure_does_not_starve_honest_peer {

  /** One body, no witness set: b != w, so the block body decoder refuses it at adoption. */
  private static final List<byte[]> BAD_BODY =
      List.of(
          new byte[] {(byte) 0x81, (byte) 0xA0},
          new byte[] {(byte) 0x80},
          new byte[] {(byte) 0xA0},
          new byte[] {(byte) 0x80});

  /** Arms a recording halter for the test and restores the previous one on close. */
  private static final class Halts implements AutoCloseable {
    final List<Integer> halts = new CopyOnWriteArrayList<>();
    private final NodeFatal.Halter previous = NodeFatal.arm(halts::add);

    @Override
    public void close() {
      NodeFatal.arm(previous);
    }
  }

  private static long branchAdoptFailures() {
    return PeerThreadFailures.shared().failures(MultiPeerFollower.BRANCH_ADOPT_ROLE);
  }

  // -------------------------------------------------------------- ticker entry

  @Test
  // SAME_THREAD: the closer assertion below names the JUnit "Test worker" thread that runs the
  // selection tick; node-app's default thread mode (junit-platform.properties) is SEPARATE_THREAD.
  @Timeout(value = 120, threadMode = Timeout.ThreadMode.SAME_THREAD)
  void aDecoderRefusalAtAdoptDoesNotKeepTheHonestCandidateOut(@TempDir Path dir) {
    try (Halts halts = new Halts();
        ChainDb db = openDb(dir, 2160)) {
      List<byte[]> ours = seedChain(db, 3);
      byte[] tip3 = hashOf(ours.get(3));
      byte[] honest4 = FollowRegressionSupport.hdr(4, 400, tip3, 0x41);
      byte[] bad4 = badHeader(4, 410, tip3, 0x42);
      byte[] bad5 = badHeader(5, 420, hashOf(bad4), 0x43);

      CertStateTracker sink =
          new CertStateTracker(
              CertState.EMPTY, () -> new ProtocolParams(0, 0, 2_000_000, 500_000_000), 10);
      AdoptFailureSupport.FetchSession honest =
          new AdoptFailureSupport.FetchSession(List.of(honest4));
      AdoptFailureSupport.FetchSession failing =
          new AdoptFailureSupport.FetchSession(
              List.of(bad4, bad5), h -> definite(7, h.rawHeader(), BAD_BODY));
      MultiPeerFollower f =
          follower(db, sink, Map.of("honest", honest, "failing", failing), 5_000L);
      register(f, "honest", tip3, List.of(honest4), honest);
      register(f, "failing", tip3, List.of(bad4, bad5), failing);
      long failuresBefore = branchAdoptFailures();

      boolean threw = f.runSelectionTick(f::selectAndMaybeSwitch);

      assertFalse(threw, "no exception leaves the selection pass for this cause");
      assertEquals(0, f.selectionTickErrors());
      assertArrayEquals(
          hashOf(honest4), db.tip().orElseThrow().hash(), "the honest block is the tip");
      assertFalse(
          f.registry().candidateTips().containsKey("failing"), "the failing candidate is gone");
      assertEquals(List.of("Test worker"), failing.closers.stream().distinct().toList());
      assertTrue(honest.closers.isEmpty(), "the honest connection is not ended");
      assertEquals(failuresBefore + 1, branchAdoptFailures());
      assertTrue(halts.halts.isEmpty());
      assertEquals(1, f.refusedAtAdoptCount());
    }
  }

  @Test
  @Timeout(120)
  void anyExceptionAtAdoptIsHandledNotOnlyADecoderRefusal(@TempDir Path dir) {
    try (Halts halts = new Halts();
        ChainDb db = openDb(dir, 2160)) {
      List<byte[]> ours = seedChain(db, 3);
      byte[] tip3 = hashOf(ours.get(3));
      byte[] honest4 = FollowRegressionSupport.hdr(4, 400, tip3, 0x41);
      List<byte[]> bad = branch(tip3, 4, 410, 2, 0x42);
      AdoptFailureSupport.Sink sink =
          new AdoptFailureSupport.Sink()
              .failing(bad.get(0), () -> new IllegalStateException("synthetic adopt failure"));
      AdoptFailureSupport.FetchSession honest =
          new AdoptFailureSupport.FetchSession(List.of(honest4));
      AdoptFailureSupport.FetchSession failing = new AdoptFailureSupport.FetchSession(bad);
      MultiPeerFollower f =
          follower(db, sink, Map.of("honest", honest, "failing", failing), 5_000L);
      register(f, "honest", tip3, List.of(honest4), honest);
      register(f, "failing", tip3, bad, failing);
      long failuresBefore = branchAdoptFailures();

      assertFalse(f.runSelectionTick(f::selectAndMaybeSwitch));

      assertArrayEquals(hashOf(honest4), db.tip().orElseThrow().hash());
      assertFalse(f.registry().candidateTips().containsKey("failing"));
      assertEquals(failuresBefore + 1, branchAdoptFailures());
      assertTrue(halts.halts.isEmpty());
    }
  }

  // ------------------------------------------------------------ memory and expiry

  @Test
  @Timeout(120)
  void aRefusedBlockIsNotFetchedOrAppliedAgainWithinItsLifetime(@TempDir Path dir) {
    try (Halts halts = new Halts();
        ChainDb db = openDb(dir, 2160)) {
      List<byte[]> ours = seedChain(db, 3);
      byte[] tip3 = hashOf(ours.get(3));
      List<byte[]> bad = branch(tip3, 4, 410, 2, 0x42);
      AdoptFailureSupport.Sink sink =
          new AdoptFailureSupport.Sink()
              .failing(bad.get(0), () -> new IllegalStateException("synthetic adopt failure"));
      AdoptFailureSupport.FetchSession failing = new AdoptFailureSupport.FetchSession(bad);
      MultiPeerFollower f = follower(db, sink, Map.of("failing", failing), 5_000L);
      register(f, "failing", tip3, bad, failing);
      f.runSelectionTick(f::selectAndMaybeSwitch);
      assertEquals(1, failing.fetches.get());
      long appliesAfterFirst = sink.applies();
      long failuresAfterFirst = branchAdoptFailures();

      // The peer reconnects and offers the same chain again.
      register(f, "failing", tip3, bad, failing);
      assertFalse(f.runSelectionTick(f::selectAndMaybeSwitch));

      assertEquals(1, failing.fetches.get(), "not fetched again");
      assertEquals(appliesAfterFirst, sink.applies(), "not applied again");
      assertFalse(f.registry().candidateTips().containsKey("failing"), "dropped again");
      assertEquals(2, failing.closers.size(), "its connection is ended again");
      assertEquals(failuresAfterFirst + 1, branchAdoptFailures());
    }
  }

  @Test
  @Timeout(120)
  void aRefusedBlockPastItsLifetimeIsFetchedAndAppliedOnceMore(@TempDir Path dir) {
    try (Halts halts = new Halts();
        ChainDb db = openDb(dir, 2160)) {
      List<byte[]> ours = seedChain(db, 3);
      byte[] tip3 = hashOf(ours.get(3));
      List<byte[]> bad = branch(tip3, 4, 410, 2, 0x42);
      AdoptFailureSupport.Sink sink =
          new AdoptFailureSupport.Sink()
              .failing(bad.get(0), () -> new IllegalStateException("synthetic adopt failure"));
      AdoptFailureSupport.FetchSession failing = new AdoptFailureSupport.FetchSession(bad);
      MultiPeerFollower f = follower(db, sink, Map.of("failing", failing), 5_000L);
      AtomicLong now = new AtomicLong(1_000_000L);
      f.refusedAtAdoptClock = now::get;
      register(f, "failing", tip3, bad, failing);
      f.runSelectionTick(f::selectAndMaybeSwitch);
      long appliesAfterFirst = sink.applies();

      now.addAndGet(MultiPeerFollower.REFUSED_AT_ADOPT_TTL_MILLIS + 1);
      register(f, "failing", tip3, bad, failing);
      f.runSelectionTick(f::selectAndMaybeSwitch);

      assertEquals(2, failing.fetches.get(), "fetched once more after the entry expired");
      assertTrue(sink.applies() > appliesAfterFirst, "applied once more");
      assertFalse(f.registry().candidateTips().containsKey("failing"), "and refused again");
      assertEquals(1, f.refusedAtAdoptCount(), "the block is remembered afresh");
    }
  }

  // ------------------------------------------------- no refresh, and a block on our chain

  @Test
  @Timeout(120)
  void aRefusalIsNeverRefreshedByARepeatedOffer(@TempDir Path dir) {
    try (Halts halts = new Halts();
        ChainDb db = openDb(dir, 2160)) {
      List<byte[]> ours = seedChain(db, 3);
      byte[] tip3 = hashOf(ours.get(3));
      List<byte[]> bad = branch(tip3, 4, 410, 2, 0x42);
      AdoptFailureSupport.Sink sink =
          new AdoptFailureSupport.Sink()
              .failing(bad.get(0), () -> new IllegalStateException("synthetic adopt failure"));
      AdoptFailureSupport.FetchSession failing = new AdoptFailureSupport.FetchSession(bad);
      MultiPeerFollower f = follower(db, sink, Map.of("failing", failing), 5_000L);
      AtomicLong now = new AtomicLong(1_000_000L);
      f.refusedAtAdoptClock = now::get;
      register(f, "failing", tip3, bad, failing);
      f.runSelectionTick(f::selectAndMaybeSwitch);
      assertEquals(1, failing.fetches.get());

      now.addAndGet(MultiPeerFollower.REFUSED_AT_ADOPT_TTL_MILLIS / 2);
      register(f, "failing", tip3, bad, failing);
      f.runSelectionTick(f::selectAndMaybeSwitch);
      assertEquals(1, failing.fetches.get(), "half a lifetime: dropped, not fetched");
      assertFalse(f.registry().candidateTips().containsKey("failing"));

      now.addAndGet(MultiPeerFollower.REFUSED_AT_ADOPT_TTL_MILLIS / 2);
      register(f, "failing", tip3, bad, failing);
      f.runSelectionTick(f::selectAndMaybeSwitch);
      assertEquals(
          2,
          failing.fetches.get(),
          "a full lifetime after the FIRST refusal: fetched again (the dropped offer did not"
              + " refresh the entry)");
    }
  }

  @Test
  @Timeout(120)
  void aRememberedBlockThatIsOnOurChainIsForgottenAndDropsNoCandidate(@TempDir Path dir) {
    try (Halts halts = new Halts();
        ChainDb db = openDb(dir, 2160)) {
      List<byte[]> ours = seedChain(db, 3);
      byte[] tip3 = hashOf(ours.get(3));
      // B is refused once, by a candidate that extends our tip with B and a second block.
      List<byte[]> withB = branch(tip3, 4, 410, 2, 0x42);
      byte[] b = withB.get(0);
      AdoptFailureSupport.Sink sink =
          new AdoptFailureSupport.Sink()
              .failing(b, () -> new IllegalStateException("synthetic adopt failure"));
      AdoptFailureSupport.FetchSession first = new AdoptFailureSupport.FetchSession(withB);
      MultiPeerFollower f = follower(db, sink, Map.of("first", first), 5_000L);
      register(f, "first", tip3, withB, first);
      f.runSelectionTick(f::selectAndMaybeSwitch);
      assertEquals(1, f.refusedAtAdoptCount());
      assertFalse(f.registry().candidateTips().containsKey("first"));

      // B is then on our chain (the stale-own-fork re-anchor does this in production; the test
      // seeds the store, because the main-loop scan would drop a candidate and so no tick is
      // used for it).
      db.addBlock(toBlock(b));
      sink.failApply.clear(); // B was applied with success by whatever put it on our chain
      assertTrue(db.get(hashOf(b)).isPresent());

      // An honest candidate carries B plus one valid block.
      byte[] next = FollowRegressionSupport.hdr(5, 520, hashOf(b), 0x43);
      AdoptFailureSupport.FetchSession honest = new AdoptFailureSupport.FetchSession(List.of(next));
      register(f, "honest", tip3, List.of(b, next), honest);
      long failuresBefore = branchAdoptFailures();

      assertFalse(f.runSelectionTick(f::selectAndMaybeSwitch));

      assertTrue(f.registry().candidateTips().containsKey("honest"), "the candidate is kept");
      assertTrue(honest.closers.isEmpty(), "its session is not closed");
      assertEquals(failuresBefore, branchAdoptFailures(), "no branch-adopt failure counted");
      assertArrayEquals(hashOf(next), db.tip().orElseThrow().hash(), "the extension is adopted");
      assertEquals(0, f.refusedAtAdoptCount(), "the entry is gone");
    }
  }

  // ------------------------------------------------------------- peer-thread entry

  @Test
  @Timeout(120)
  void aPeerThatFlushesDoesNotLoseItsConnectionToAnotherCandidatesFailure(@TempDir Path dir)
      throws Exception {
    try (Halts halts = new Halts();
        ChainDb db = openDb(dir, 2160)) {
      List<byte[]> ours = seedChain(db, 3);
      byte[] tip3 = hashOf(ours.get(3));
      List<byte[]> honestChain = branch(tip3, 4, 400, 2, 0x41);
      List<byte[]> bad = branch(tip3, 4, 410, 3, 0x42);
      AdoptFailureSupport.Sink sink =
          new AdoptFailureSupport.Sink()
              .failing(bad.get(0), () -> new IllegalStateException("synthetic adopt failure"));
      // Each peer parks after its headers; the honest peer's last header is held back and, when
      // released with the advertised tip at that header, makes the follower select on ITS thread.
      AdoptFailureSupport.ParkedPeer honest =
          new AdoptFailureSupport.ParkedPeer(
              Point.at(300, tip3), List.of(honestChain.get(0)), honestChain.get(1));
      AdoptFailureSupport.ParkedPeer failing =
          new AdoptFailureSupport.ParkedPeer(Point.at(300, tip3), bad, null);
      MultiPeerFollower f = follower(db, sink, Map.of("honest", honest, "failing", failing), 300L);
      AtomicBoolean stop = new AtomicBoolean();
      Thread a = start(f, "failing", stop);
      Thread h = start(f, "honest", stop);
      try {
        awaitTrue(() -> honest.parks.get() >= 1 && failing.parks.get() >= 1, 20_000);
        awaitTrue(() -> f.registry().candidateTips().size() == 2, 20_000);

        honest.releaseTipHeader();
        awaitTrue(() -> db.tip().orElseThrow().blockNo() >= 5, 20_000);

        assertArrayEquals(hashOf(honestChain.get(1)), db.tip().orElseThrow().hash());
        assertEquals(1, honest.connects.get(), "the honest peer connected once");
        assertTrue(honest.closers.isEmpty(), "its session is open");
        assertEquals(
            "peer-thread-honest",
            failing.closers.get(0),
            "the failing candidate's session was first closed by the thread that ran the"
                + " selection");
        assertTrue(halts.halts.isEmpty());
      } finally {
        stop.set(true);
        a.join(10_000);
        h.join(10_000);
      }
    }
  }

  // ------------------------------------------------------------------------ plus

  @Test
  @Timeout(120)
  void twoValidCandidatesStillAdoptTheLongerWithoutEndingAConnection(@TempDir Path dir) {
    try (Halts halts = new Halts();
        ChainDb db = openDb(dir, 2160)) {
      List<byte[]> ours = seedChain(db, 3);
      byte[] tip3 = hashOf(ours.get(3));
      List<byte[]> shorter = branch(tip3, 4, 400, 1, 0x41);
      List<byte[]> longer = branch(tip3, 4, 410, 2, 0x42);
      AdoptFailureSupport.Sink sink = new AdoptFailureSupport.Sink();
      AdoptFailureSupport.FetchSession s1 = new AdoptFailureSupport.FetchSession(shorter);
      AdoptFailureSupport.FetchSession s2 = new AdoptFailureSupport.FetchSession(longer);
      MultiPeerFollower f = follower(db, sink, Map.of("p1", s1, "p2", s2), 5_000L);
      register(f, "p1", tip3, shorter, s1);
      register(f, "p2", tip3, longer, s2);
      long failuresBefore = branchAdoptFailures();

      assertFalse(f.runSelectionTick(f::selectAndMaybeSwitch));

      assertArrayEquals(hashOf(longer.get(1)), db.tip().orElseThrow().hash());
      assertTrue(s1.closers.isEmpty() && s2.closers.isEmpty());
      assertEquals(failuresBefore, branchAdoptFailures());
      assertEquals(0, f.refusedAtAdoptCount());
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

  /** An ns8 Praos header committing the merkle hash and size of {@link #BAD_BODY}. */
  private static byte[] badHeader(long blockNo, long slot, byte[] prevHash, int vrf) {
    byte[] bare =
        new CborWriter()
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
            .writeUInt(5)
            .writeBytes(merkle(BAD_BODY))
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
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(bare)
        .toByteArray();
  }

  /** {@code [era, [header, seg...]]} with a DEFINITE block record. */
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
}
