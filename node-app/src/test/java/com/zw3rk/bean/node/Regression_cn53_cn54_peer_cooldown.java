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

import com.zw3rk.bean.consensus.CandidateFragment;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * CN53 / CN54: a peer whose chain shares none of our points (IntersectNotFound), or that rolls
 * back deeper than k (RolledBackPastIntersection), is not banned for the process lifetime. The
 * reference ends only that peer's ChainSync client and leaves it eligible for retry
 * (ouroboros-consensus {@code ChainSync/Client.hs:1076, 1574}). {@link CandidateRegistry#cooldown}
 * is the bounded hold-off the follower now applies instead of {@link CandidateRegistry#ban}.
 */
final class Regression_cn53_cn54_peer_cooldown {

  private static final long SECOND = 1_000_000_000L;

  /** CN53/CN54 (-): a cooled-down peer is refused while the cooldown runs. */
  @Test
  void cn53_cooledPeerIsRefusedDuringTheCooldown() {
    AtomicLong now = new AtomicLong(1_000);
    CandidateRegistry registry = new CandidateRegistry(4);
    registry.setNanoClock(now::get);
    assertTrue(registry.cooldown("peerA", 600 * SECOND));
    assertTrue(registry.isBanned("peerA"), "refused for the follow loop and reconcile");
    assertEquals(1, registry.bannedCount());
    assertFalse(registry.register("peerA", new CandidateFragment(new byte[32], h -> true, 100)));
  }

  /** CN53/CN54 (+): the peer is eligible again after the cooldown — not banned for the process. */
  @Test
  void cn54_cooledPeerIsEligibleAgainAfterTheCooldown() {
    AtomicLong now = new AtomicLong(1_000);
    CandidateRegistry registry = new CandidateRegistry(4);
    registry.setNanoClock(now::get);
    registry.cooldown("peerA", 600 * SECOND);
    now.addAndGet(599 * SECOND);
    assertTrue(registry.isBanned("peerA"), "still inside the cooldown");
    now.addAndGet(2 * SECOND);
    assertFalse(registry.isBanned("peerA"), "the cooldown has lapsed");
    assertEquals(0, registry.bannedCount());
    assertTrue(registry.register("peerA", new CandidateFragment(new byte[32], h -> true, 100)));
  }

  /** CN53/CN54 regression: a real ban stays permanent, and a trusted seed is never held off. */
  @Test
  void cn53_banStaysPermanentAndTrustedSeedsAreNeverHeldOff() {
    AtomicLong now = new AtomicLong(1_000);
    CandidateRegistry registry = new CandidateRegistry(4);
    registry.setNanoClock(now::get);
    registry.setTrustedPeers(Set.of("seed"));
    assertFalse(registry.cooldown("seed", 600 * SECOND));
    assertFalse(registry.isBanned("seed"));
    assertTrue(registry.ban("evil"));
    now.addAndGet(10_000 * SECOND);
    assertTrue(registry.isBanned("evil"), "a ban does not lapse");
    assertFalse(registry.cooldown("evil", SECOND), "a banned peer is not downgraded");
  }
}
