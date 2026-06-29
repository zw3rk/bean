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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Stage F4 — the adversarial corpus, end-to-end through the real single-peer pipeline
 * (HeaderFirstFollow → ChainSelection → ChainDbReorgExecutor → ReorgCoordinator → ChainDb + sink).
 * This is the decisive local check on the plan's #1 risk: bean must never follow a peer onto a
 * minority/worse/invalid/too-deep fork. A positive control (a genuinely longer valid chain IS
 * adopted) proves the rejections are real, not a stuck always-reject.
 */
final class AdversarialFollowTest {

  private static final byte[] ISSUER_A = filled(32, 0xA0);
  private static final byte[] ISSUER_B = filled(32, 0xB0);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A bare Conway header with the salient fields set. */
  private static byte[] bare(long blockNo, long slot, byte[] prevHash, byte[] issuer, int vrf) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeBytes(prevHash)
        .writeBytes(issuer)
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

  /** ns8-wrapped Conway header (the ChainSync form). */
  private static byte[] hdr(long blockNo, long slot, byte[] prevHash, byte[] issuer, int vrf) {
    byte[] inner = bare(blockNo, slot, prevHash, issuer, vrf);
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockHeader.CONWAY_ERA)
        .writeEncoded(inner)
        .toByteArray();
  }

  private static byte[] hashOf(byte[] ns8) {
    return BlockHeader.decode(ns8).headerHash();
  }

  private static ChainDb.Block toBlock(byte[] ns8) {
    BlockHeader h = BlockHeader.decode(ns8);
    return new ChainDb.Block(
        h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), ns8, new byte[] {0x01});
  }

  private static final Tip ANY_TIP = new Tip(Point.ORIGIN, 0);

  private static ChainSyncMessage.RollForward rf(byte[] ns8) {
    return new ChainSyncMessage.RollForward(ns8, ANY_TIP);
  }

  /** A sink that records applied/rolled points, so we can assert our chain never moved. */
  private static final class RecordingSink implements BlockSink {
    final List<Long> applied = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point.slot());
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      applied.removeIf(s -> s > point.slot());
    }
  }

  /** Fixture: our chain h0..hN in the ChainDb + sink, and the wired single-peer pipeline. */
  private static final class Fixture {
    final ChainDb db;
    final RecordingSink sink = new RecordingSink();
    final ChainSelection selection;
    final List<byte[]> chain = new ArrayList<>(); // ns8 headers of our chain, by height

    Fixture(java.nio.file.Path dir, int k, int tipHeight) {
      db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), k);
      byte[] prev = new byte[0];
      for (int n = 0; n <= tipHeight; n++) {
        byte[] h = hdr(n, 100L * n, prev, ISSUER_A, 0x40);
        chain.add(h);
        db.addBlock(toBlock(h));
        sink.applyBlock(new LedgerPoint(100L * n, hashOf(h)), new byte[0]);
        prev = hashOf(h);
      }
      // No awaitSettled: the >k reorg refusal these fixtures exercise is DEPTH-based, so it holds
      // whether or not the async settler has drained the deep blocks to disk.
      // The branch builder turns headers into fork blocks (their "fetched" bodies are stubs).
      ChainDbReorgExecutor.BranchBuilder builder =
          headers -> {
            List<ReorgCoordinator.ForkBlock> out = new ArrayList<>();
            for (BlockHeader bh : headers) {
              ChainDb.Block stored =
                  new ChainDb.Block(
                      bh.blockNo(),
                      bh.slot(),
                      bh.headerHash(),
                      bh.prevHash(),
                      bh.rawHeader(),
                      new byte[] {0x02});
              out.add(
                  new ReorgCoordinator.ForkBlock(
                      stored, new LedgerPoint(bh.slot(), bh.headerHash()), new byte[] {0x03}));
            }
            return Optional.of(out);
          };
      selection =
          new ChainSelection(
              ChainOrder.conway(),
              new ChainDbReorgExecutor(db, new ReorgCoordinator(db, sink), builder));
    }

    byte[] tipHash() {
      return db.tip().orElseThrow().hash();
    }

    HeaderFirstFollow followAnchoredAt(
        byte[] anchorHash, CandidateFragment.HeaderVerifier verifier) {
      CandidateFragment fragment = new CandidateFragment(anchorHash, verifier, 2160);
      return new HeaderFirstFollow(
          fragment,
          selection,
          () -> db.tip().map(b -> SelectView.from(BlockHeader.decode(b.header()))));
    }
  }

  @Test
  void positiveControlAGenuinelyLongerValidChainIsAdopted(@TempDir java.nio.file.Path dir) {
    Fixture fx = new Fixture(dir, 2160, 3); // our tip is h3
    HeaderFirstFollow follow = fx.followAnchoredAt(hashOf(fx.chain.get(3)), h -> true);
    byte[] h4 = hdr(4, 400, hashOf(fx.chain.get(3)), ISSUER_A, 0x40);

    assertEquals(HeaderFirstFollow.Step.ADOPTED, follow.onMessage(rf(h4)));
    assertEquals(4, fx.db.tip().orElseThrow().blockNo(), "the longer valid chain was adopted");
    assertArrayEquals(hashOf(h4), fx.tipHash());
  }

  @Test
  void rejectsAnInvalidHeaderAndKeepsOurChain(@TempDir java.nio.file.Path dir) {
    Fixture fx = new Fixture(dir, 2160, 3);
    byte[] tipBefore = fx.tipHash();
    // A header that links but fails Praos validation (the verifier rejects it).
    HeaderFirstFollow follow = fx.followAnchoredAt(hashOf(fx.chain.get(3)), h -> false);
    byte[] bad = hdr(4, 400, hashOf(fx.chain.get(3)), ISSUER_B, 0x40);

    assertEquals(HeaderFirstFollow.Step.PEER_MISBEHAVED, follow.onMessage(rf(bad)));
    assertArrayEquals(tipBefore, fx.tipHash(), "an invalid header never advances our chain");
  }

  @Test
  void doesNotSwitchToAnEqualLengthWorseVrfFork(@TempDir java.nio.file.Path dir) {
    Fixture fx = new Fixture(dir, 2160, 3); // tip h3, vrf 0x40
    byte[] tipBefore = fx.tipHash();
    // The peer rolled back to h1 and offers a competing equal-length branch with a WORSE (higher)
    // VRF at the same slots — a minority fork bean must not follow.
    HeaderFirstFollow follow = fx.followAnchoredAt(hashOf(fx.chain.get(1)), h -> true);
    byte[] h2b = hdr(2, 200, hashOf(fx.chain.get(1)), ISSUER_B, 0x90);
    byte[] h3b = hdr(3, 300, hashOf(h2b), ISSUER_B, 0x90);

    assertEquals(HeaderFirstFollow.Step.KEPT, follow.onMessage(rf(h2b))); // shorter so far
    assertEquals(HeaderFirstFollow.Step.KEPT, follow.onMessage(rf(h3b))); // equal length, worse VRF
    assertArrayEquals(tipBefore, fx.tipHash(), "we keep our chain over an equal-length worse fork");
  }

  @Test
  void doesNotSwitchToAStrictlyShorterFork(@TempDir java.nio.file.Path dir) {
    Fixture fx = new Fixture(dir, 2160, 3);
    byte[] tipBefore = fx.tipHash();
    HeaderFirstFollow follow = fx.followAnchoredAt(hashOf(fx.chain.get(1)), h -> true);
    byte[] h2b = hdr(2, 200, hashOf(fx.chain.get(1)), ISSUER_B, 0x10); // even with a low VRF

    assertEquals(HeaderFirstFollow.Step.KEPT, follow.onMessage(rf(h2b)));
    assertArrayEquals(tipBefore, fx.tipHash(), "a shorter chain is never adopted");
  }

  @Test
  void flagsALongerForkThatRollsBackDeeperThanK(@TempDir java.nio.file.Path dir) {
    // k = 2: with our tip at h4, blocks h0,h1,h2 settle. A fork off h1 is a >k rollback — even
    // though the peer's branch is LONGER (so it is "preferred"), the switch is refused and the peer
    // flagged, never destabilising the settled chain.
    Fixture fx = new Fixture(dir, 2, 4); // tip h4; h0,h1,h2 settled
    byte[] tipBefore = fx.tipHash();
    HeaderFirstFollow follow = fx.followAnchoredAt(hashOf(fx.chain.get(1)), h -> true);

    byte[] prev = hashOf(fx.chain.get(1));
    HeaderFirstFollow.Step last = HeaderFirstFollow.Step.IDLE;
    for (int n = 2; n <= 6; n++) { // a longer branch (up to blockNo 6 > our 4)
      byte[] hb = hdr(n, 100L * n, prev, ISSUER_B, 0x10);
      last = follow.onMessage(rf(hb));
      prev = hashOf(hb);
    }
    assertEquals(
        HeaderFirstFollow.Step.PEER_MISBEHAVED, last, "a >k fork is refused + the peer flagged");
    assertArrayEquals(tipBefore, fx.tipHash(), "the settled chain is never rolled back past k");
  }
}
