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
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Stage E1/E4: {@link CandidateRegistry} tracks each peer's candidate fragment and enforces the
 * peer lifecycle — bound the peer count, ban a misbehaving peer (dropping its candidate and
 * refusing re-registration), and surface every peer's current candidate tip for cross-peer
 * selection.
 */
final class CandidateRegistryTest {

  private static final byte[] ANCHOR = filled(32, 0x00);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static CandidateFragment fragmentWithTip(long blockNo) {
    CandidateFragment frag = new CandidateFragment(ANCHOR, h -> true, 100);
    byte[] raw = new byte[] {(byte) blockNo, 0x5A};
    frag.extend(
        new BlockHeader(
            BlockHeader.CONWAY_ERA,
            blockNo,
            blockNo,
            ANCHOR,
            filled(28, 0x11),
            filled(64, 0x33),
            1L,
            filled(32, 0x44),
            0L,
            9L,
            0L,
            raw));
    return frag;
  }

  @Test
  void registersAndExposesCandidateTips() {
    CandidateRegistry registry = new CandidateRegistry(8);
    assertTrue(registry.register("peerA", fragmentWithTip(10)));
    assertTrue(registry.register("peerB", fragmentWithTip(11)));
    assertEquals(2, registry.peerCount());
    assertEquals(10L, registry.candidateTips().get("peerA").blockNo());
    assertEquals(11L, registry.candidateTips().get("peerB").blockNo());
  }

  @Test
  void omitsPeersWithNoTipYet() {
    CandidateRegistry registry = new CandidateRegistry(8);
    registry.register("peerA", new CandidateFragment(ANCHOR, h -> true, 100)); // empty fragment
    assertFalse(
        registry.candidateTips().containsKey("peerA"),
        "a peer with no headers has no tip to compare");
  }

  @Test
  void banDropsTheCandidateAndRefusesReregistration() {
    CandidateRegistry registry = new CandidateRegistry(8);
    registry.register("bad", fragmentWithTip(10));
    assertTrue(registry.ban("bad"), "an untrusted peer is banned");
    assertTrue(registry.isBanned("bad"));
    assertFalse(
        registry.candidateTips().containsKey("bad"), "the banned peer's candidate is dropped");
    assertFalse(registry.register("bad", fragmentWithTip(20)), "a banned peer cannot re-register");
    assertEquals(0, registry.peerCount());
  }

  // FOLLOW-7: a ban must be reversible — the #77 follow-path fail-open bans each sub-quorum rejector
  // before the quorum trips, then must lift those bans when the header flips to FAIL_OPEN (a likely
  // bean bug, not adversaries). unban() is the counterpart the ban set previously lacked.
  @Test
  void unbanLiftsTheBanAndAllowsReregistration() {
    CandidateRegistry registry = new CandidateRegistry(8);
    registry.register("honest", fragmentWithTip(10));
    assertTrue(registry.ban("honest"));
    assertTrue(registry.isBanned("honest"));

    assertTrue(registry.unban("honest"), "unban reports it actually lifted a ban");
    assertFalse(registry.isBanned("honest"), "the peer is no longer banned");
    assertTrue(
        registry.register("honest", fragmentWithTip(20)),
        "an un-banned peer is followable again — it can re-register");
    assertFalse(registry.unban("honest"), "unban is a no-op (false) when the peer was not banned");
  }

  // #183 (LF-2), test (c): an operator-trusted anchor is NEVER added to the ban set, even when
  // ban() is called on it — so a >k deep-fork can never strand bean by banning the seed. Its
  // candidate is left intact so the follow can re-anchor onto the trusted canonical chain.
  @Test
  void aTrustedPeerIsNeverBanned() {
    CandidateRegistry registry = new CandidateRegistry(8);
    registry.setTrustedPeers(java.util.Set.of("seed:3001"));
    registry.register("seed:3001", fragmentWithTip(10));

    assertFalse(registry.ban("seed:3001"), "ban() is a no-op for a trusted anchor");
    assertFalse(registry.isBanned("seed:3001"), "the trusted seed is NOT in the ban set (#183)");
    assertTrue(registry.isTrusted("seed:3001"), "the seed is recognised as a trust anchor");
    assertTrue(
        registry.candidateTips().containsKey("seed:3001"),
        "the trusted seed's candidate is retained so bean can re-anchor to it");
    assertTrue(
        registry.register("seed:3001", fragmentWithTip(20)),
        "the trusted seed can always (re-)register — it is never refused");
  }

  // The trusted exemption is scoped: an untrusted peer is still banned when a trusted set is set.
  @Test
  void untrustedPeersStillBannableAlongsideTrustedAnchors() {
    CandidateRegistry registry = new CandidateRegistry(8);
    registry.setTrustedPeers(java.util.Set.of("seed:3001"));
    registry.register("adversary:3001", fragmentWithTip(9));

    assertTrue(
        registry.ban("adversary:3001"), "an untrusted peer is still banned (attack defense)");
    assertTrue(registry.isBanned("adversary:3001"));
    assertFalse(registry.isTrusted("adversary:3001"));
  }

  @Test
  void enforcesTheBoundOnConcurrentPeers() {
    CandidateRegistry registry = new CandidateRegistry(2);
    assertTrue(registry.register("p1", fragmentWithTip(1)));
    assertTrue(registry.register("p2", fragmentWithTip(2)));
    assertFalse(registry.register("p3", fragmentWithTip(3)), "the peer bound is enforced");
    // Re-registering an existing peer (e.g. a reconnect) is allowed and does not exceed the bound.
    assertTrue(registry.register("p1", fragmentWithTip(5)));
    assertEquals(2, registry.peerCount());
  }

  @Test
  void removeFreesASlot() {
    CandidateRegistry registry = new CandidateRegistry(1);
    registry.register("p1", fragmentWithTip(1));
    assertFalse(registry.register("p2", fragmentWithTip(2)));
    registry.remove("p1");
    assertTrue(registry.register("p2", fragmentWithTip(2)), "a removed peer frees its slot");
  }
}
