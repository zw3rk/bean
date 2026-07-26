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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for #177 (Fix 3): a follow-stall {@link MultiPeerFollower#forceReconnectAll()} must
 * NEVER tear down the producer's outbound {@code --relay} EGRESS (the diffusion dial-in to the
 * relay's upstream-listen port, e.g. 149.248.207.219:4003). During the wedge the fast watchdog
 * reconnect-thrashed while the leios egress was observed DOWN 840 s; a follow recovery that also
 * killed the egress would double the damage (no blocks pulled AND no blocks diffused).
 *
 * <p><b>The guarantee is structural.</b> {@code forceReconnectAll} closes ONLY the entries in the
 * follower's {@code sessions} map — the inbound follow-peer ChainSync/BlockFetch sessions. The
 * relay egress is a separate {@code RelayUpstreamClient} connection started in {@code
 * FullNodeMain.startRelayClients} on its own virtual thread; the follower never holds a reference
 * to it, so it cannot be in {@code sessions}. This test pins that scope: the follow-peer sessions
 * are closed (reconnected), while a session that is NOT registered in the follower — standing in
 * for the egress connection the follower doesn't own — is left untouched.
 */
final class Regression_177_force_reconnect_preserves_egress {

  /**
   * A minimal {@link MultiPeerFollower.PeerSession} double that only records whether it was closed.
   */
  private static final class CountingSession extends SplitPeerSessionAdapter {
    private volatile boolean closed = false;

    @Override
    public ChainSyncMessage findIntersect(List<Point> points) {
      throw new UnsupportedOperationException("not exercised");
    }

    @Override
    protected ChainSyncMessage receiveSentRequest() {
      throw new UnsupportedOperationException("not exercised");
    }

    @Override
    public List<byte[]> fetchRange(Point from, Point to) {
      throw new UnsupportedOperationException("not exercised");
    }

    @Override
    public void close() {
      closed = true;
    }
  }

  /**
   * The follower needs no live collaborators for forceReconnectAll (it touches only `sessions`).
   */
  private static MultiPeerFollower newFollower() {
    return new MultiPeerFollower(
        /* chainDb= */ null,
        /* coordinator= */ null,
        /* selection= */ null,
        /* validatorFactory= */ null,
        /* maxPeers= */ 4,
        /* factory= */ null,
        /* fallbackStart= */ null,
        /* reconnectBackoffMillis= */ 0L);
  }

  @Test
  void forceReconnectClosesFollowPeersButNotTheEgress() {
    MultiPeerFollower follower = newFollower();

    CountingSession followA = new CountingSession();
    CountingSession followB = new CountingSession();
    // The relay egress lives in RelayUpstreamClient — NOT in the follower's sessions map. Model
    // that
    // by a session the follower never registers; forceReconnectAll must not reach it.
    CountingSession egress = new CountingSession();

    follower.putSessionForTest("peerA:3001", followA);
    follower.putSessionForTest("peerB:3001", followB);

    follower.forceReconnectAll();

    assertTrue(followA.closed, "follow-peer session A is reconnected (closed) by a follow-stall");
    assertTrue(followB.closed, "follow-peer session B is reconnected (closed) by a follow-stall");
    assertFalse(
        egress.closed,
        "the --relay egress is not held by the follower, so a follow-stall reconnect never closes"
            + " it — outbound diffusion is preserved");
  }
}
