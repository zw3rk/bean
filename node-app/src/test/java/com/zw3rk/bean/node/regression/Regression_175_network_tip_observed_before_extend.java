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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.node.MultiPeerFollower;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * #175 fix 1 (leios follow fork-convergence). The definitive live RCA found bean forging stale
 * siblings while its "📊 lat … network N" figure read {@code 0}: the producer's caught-up gate (fed
 * via {@code LiveEpochNonce#observeNetworkTip}) never saw a peer that was ahead. Root cause — the
 * follow published the peer's advertised tip only AFTER a successful {@code fragment.extend()}, so
 * a peer advertising a heavier/ahead tip whose CURRENT header bean could not yet link+validate (a
 * not-yet-parsed era, a transient non-link, or a header its per-peer validator holds under #77
 * fail-open) had its ahead tip DROPPED — the gate went blind to that frontier.
 *
 * <p>The fix reads the tip from the message itself (a peer's <em>advertised</em> tip, independent
 * of whether bean can adopt that peer's header) and observes it at the top of {@code handle()},
 * before any parse/extend gate. This pins the pure extraction {@link
 * MultiPeerFollower#advertisedTipSlot}: every {@code RollForward}/{@code RollBackward} yields its
 * advertised tip — even a message carrying an unparseable/garbage header that {@code
 * fragment.extend()} would reject — and control messages / origin tips yield nothing.
 */
final class Regression_175_network_tip_observed_before_extend {

  private static Tip tipAt(long slot, long blockNo) {
    return new Tip(Point.at(slot, new byte[] {1, 2, 3, 4}), blockNo);
  }

  @Test
  void rollForwardAdvertisesItsTipEvenWithAnUnparseableHeader() {
    // The load-bearing case: a header bean cannot decode/extend (garbage bytes) must NOT suppress
    // observation of the peer's ahead tip — that was exactly the dropped frontier ("network 0").
    ChainSyncMessage rf =
        new ChainSyncMessage.RollForward(new byte[] {(byte) 0xff}, tipAt(3_239_500L, 134_400L));
    assertEquals(
        OptionalLong.of(3_239_500L),
        MultiPeerFollower.advertisedTipSlot(rf),
        "a RollForward advertises its tip regardless of whether the header is adoptable");
  }

  @Test
  void rollBackwardAlsoAdvertisesItsTip() {
    // A RollBackward still reports the peer's best-known tip — a peer ahead of us that rolls back a
    // few blocks must keep feeding the frontier.
    ChainSyncMessage rb =
        new ChainSyncMessage.RollBackward(
            Point.at(3_200_000L, new byte[] {9}), tipAt(3_241_000L, 134_450L));
    assertEquals(
        OptionalLong.of(3_241_000L),
        MultiPeerFollower.advertisedTipSlot(rb),
        "a RollBackward advertises the peer's tip too");
  }

  @Test
  void controlMessagesAdvertiseNoTip() {
    assertTrue(
        MultiPeerFollower.advertisedTipSlot(new ChainSyncMessage.AwaitReply()).isEmpty(),
        "AwaitReply carries no tip");
    assertTrue(
        MultiPeerFollower.advertisedTipSlot(new ChainSyncMessage.Done()).isEmpty(),
        "Done carries no tip");
  }

  @Test
  void aTipPinnedAtOriginIsNotObserved() {
    ChainSyncMessage rf =
        new ChainSyncMessage.RollForward(new byte[] {1}, new Tip(Point.ORIGIN, 0L));
    assertFalse(
        MultiPeerFollower.advertisedTipSlot(rf).isPresent(),
        "an origin tip is not a frontier to observe (and must not lower the running max)");
  }
}
