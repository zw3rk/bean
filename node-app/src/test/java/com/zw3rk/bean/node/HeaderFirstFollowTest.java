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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import java.util.Arrays;
import java.util.Optional;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;

/**
 * Stage C2: {@link HeaderFirstFollow} routes one peer's ChainSync events to the right {@link
 * HeaderFirstFollow.Step} — admit-then-select on RollForward (adopt only when bean's fork choice
 * prefers the candidate), truncate on RollBackward, flag a misbehaving peer, re-intersect on a deep
 * rollback. The fragment verifier and the selection executor are injected, so this is pure routing.
 */
final class HeaderFirstFollowTest {

  private static final byte[] ANCHOR = filled(32, 0x00);
  private static final Tip ANY_TIP = new Tip(Point.ORIGIN, 0);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A bare Conway header_body/header (10 fields), with prev_hash, blockNo, slot, vrf set. */
  private static byte[] conwayHeader(long blockNo, long slot, byte[] prevHash, int vrf) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeBytes(prevHash) // 2 prev_hash
        .writeBytes(filled(32, 0x11)) // 3 issuer
        .writeBytes(filled(32, 0x22)) // 4 vrf vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, vrf)) // 5 vrf output
        .writeBytes(filled(80, 0x44))
        .writeUInt(1) // 6 body size
        .writeBytes(filled(32, 0xEE)) // 7 body hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66)) // 8 opcert
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0) // 9 protocol_version
        .writeBytes(filled(448, 0x77)) // kes sig
        .toByteArray();
  }

  /** Wrap a bare header as the ns8 era-tagged ChainSync header [eraIndex, header]. */
  private static byte[] ns8(int era, byte[] header) {
    return new CborWriter().writeArrayHeader(2).writeUInt(era).writeEncoded(header).toByteArray();
  }

  private static byte[] conwayNs8(long blockNo, long slot, byte[] prevHash, int vrf) {
    return ns8(BlockHeader.CONWAY_ERA, conwayHeader(blockNo, slot, prevHash, vrf));
  }

  private static ChainSyncMessage.RollForward rollForward(byte[] ns8Header) {
    return new ChainSyncMessage.RollForward(ns8Header, ANY_TIP);
  }

  private static ChainSyncMessage.RollBackward rollBackward(Point point) {
    return new ChainSyncMessage.RollBackward(point, ANY_TIP);
  }

  /** The identity hash a decoded Conway header links by (its ChainSync point). */
  private static byte[] hashOf(byte[] ns8Header) {
    return BlockHeader.decode(ns8Header).headerHash();
  }

  /** A selection whose executor returns a fixed outcome; the ChainOrder gate still applies. */
  private static ChainSelection selectionReturning(ChainSelection.Outcome outcome) {
    return new ChainSelection(ChainOrder.conway(), (anchor, branch) -> outcome);
  }

  private static Supplier<Optional<SelectView>> tipAt(long blockNo) {
    return () ->
        Optional.of(new SelectView(blockNo, blockNo, filled(28, 0x01), 0, filled(64, 0x40)));
  }

  private static HeaderFirstFollow follow(
      CandidateFragment frag, ChainSelection sel, Supplier<Optional<SelectView>> tip) {
    return new HeaderFirstFollow(frag, sel, tip);
  }

  private static CandidateFragment freshFragment() {
    return new CandidateFragment(ANCHOR, h -> true, 100);
  }

  @Test
  void adoptsAPreferredCandidate() {
    HeaderFirstFollow f =
        follow(freshFragment(), selectionReturning(ChainSelection.Outcome.SWITCHED), tipAt(5));
    // A linking Conway header longer than our tip (blockNo 10 > 5).
    assertEquals(
        HeaderFirstFollow.Step.ADOPTED, f.onMessage(rollForward(conwayNs8(10, 100, ANCHOR, 0x20))));
  }

  @Test
  void keepsWhenOurChainIsPreferred() {
    HeaderFirstFollow f =
        follow(freshFragment(), selectionReturning(ChainSelection.Outcome.SWITCHED), tipAt(20));
    // Candidate blockNo 10 < our tip 20 ⇒ ChainOrder keeps ours; the executor is never reached.
    assertEquals(
        HeaderFirstFollow.Step.KEPT, f.onMessage(rollForward(conwayNs8(10, 100, ANCHOR, 0x20))));
  }

  @Test
  void flagsANonLinkingHeader() {
    HeaderFirstFollow f =
        follow(freshFragment(), selectionReturning(ChainSelection.Outcome.SWITCHED), tipAt(5));
    // prev_hash is not the anchor ⇒ does not extend the fragment.
    assertEquals(
        HeaderFirstFollow.Step.PEER_MISBEHAVED,
        f.onMessage(rollForward(conwayNs8(1, 10, filled(32, 0x99), 0x20))));
  }

  @Test
  void flagsAVerifierRejectedHeader() {
    CandidateFragment rejecting = new CandidateFragment(ANCHOR, h -> false, 100); // Praos-invalid
    HeaderFirstFollow f =
        follow(rejecting, selectionReturning(ChainSelection.Outcome.SWITCHED), tipAt(5));
    assertEquals(
        HeaderFirstFollow.Step.PEER_MISBEHAVED,
        f.onMessage(rollForward(conwayNs8(10, 100, ANCHOR, 0x20))));
  }

  @Test
  void skipsANonConwayHeader() {
    HeaderFirstFollow f =
        follow(freshFragment(), selectionReturning(ChainSelection.Outcome.SWITCHED), tipAt(5));
    byte[] byron = ns8(0, new CborWriter().writeUInt(0).toByteArray());
    assertEquals(HeaderFirstFollow.Step.IDLE, f.onMessage(rollForward(byron)));
  }

  @Test
  void truncatesOnRollBackwardToAFragmentHeader() {
    CandidateFragment frag = freshFragment();
    HeaderFirstFollow f = follow(frag, selectionReturning(ChainSelection.Outcome.KEPT), tipAt(99));
    byte[] h1 = conwayNs8(1, 10, ANCHOR, 0x20);
    byte[] h2 = conwayNs8(2, 11, hashOf(h1), 0x20);
    f.onMessage(rollForward(h1));
    f.onMessage(rollForward(h2));
    assertEquals(2, frag.size());

    assertEquals(HeaderFirstFollow.Step.IDLE, f.onMessage(rollBackward(Point.at(10, hashOf(h1)))));
    assertEquals(1, frag.size(), "the fragment truncated to h1");
  }

  @Test
  void needsReintersectOnRollBackwardBelowTheAnchor() {
    HeaderFirstFollow f =
        follow(freshFragment(), selectionReturning(ChainSelection.Outcome.KEPT), tipAt(5));
    assertEquals(
        HeaderFirstFollow.Step.NEEDS_REINTERSECT,
        f.onMessage(rollBackward(Point.at(7, filled(32, 0x77)))));
  }

  @Test
  void needsReintersectOnRollBackwardToOrigin() {
    HeaderFirstFollow f =
        follow(freshFragment(), selectionReturning(ChainSelection.Outcome.KEPT), tipAt(5));
    assertEquals(HeaderFirstFollow.Step.NEEDS_REINTERSECT, f.onMessage(rollBackward(Point.ORIGIN)));
  }

  @Test
  void awaitReplyIsAtTipAndDoneEndsFollow() {
    HeaderFirstFollow f =
        follow(freshFragment(), selectionReturning(ChainSelection.Outcome.KEPT), tipAt(5));
    assertEquals(HeaderFirstFollow.Step.AT_TIP, f.onMessage(new ChainSyncMessage.AwaitReply()));
    assertEquals(HeaderFirstFollow.Step.DONE, f.onMessage(new ChainSyncMessage.Done()));
  }

  @Test
  void bootstrapAdoptsWhenThereIsNoLocalTip() {
    // ourTip empty ⇒ compare against the genesis floor, which any real candidate beats.
    HeaderFirstFollow f =
        new HeaderFirstFollow(
            freshFragment(), selectionReturning(ChainSelection.Outcome.SWITCHED), Optional::empty);
    assertEquals(
        HeaderFirstFollow.Step.ADOPTED, f.onMessage(rollForward(conwayNs8(1, 10, ANCHOR, 0x20))));
  }

  @Test
  void aTooDeepForkFlagsThePeer() {
    HeaderFirstFollow f =
        follow(
            freshFragment(),
            selectionReturning(ChainSelection.Outcome.REJECTED_TOO_DEEP),
            tipAt(5));
    assertEquals(
        HeaderFirstFollow.Step.PEER_MISBEHAVED,
        f.onMessage(rollForward(conwayNs8(10, 100, ANCHOR, 0x20))));
  }

  @Test
  void unfetchableBodiesAreIdleForRetry() {
    HeaderFirstFollow f =
        follow(freshFragment(), selectionReturning(ChainSelection.Outcome.CANNOT_FETCH), tipAt(5));
    assertEquals(
        HeaderFirstFollow.Step.IDLE, f.onMessage(rollForward(conwayNs8(10, 100, ANCHOR, 0x20))));
  }
}
