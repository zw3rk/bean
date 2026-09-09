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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The gate that makes multi-peer offer intake affordable. Thirteen notify links carry the SAME
 * network votes, and {@link LeiosRelayStore#putVotes} re-broadcasts every batch to every downstream
 * subscriber — so an ungated deposit would republish each vote once per link, on exactly the wire
 * budget the participation fix is trying to buy back.
 */
final class LeiosVoteDedupGateTest {

  private static DemoLeiosNotify.Vote vote(int seat, int rbSeed) {
    byte[] rbHash = new byte[32];
    java.util.Arrays.fill(rbHash, (byte) rbSeed);
    byte[] sig = new byte[48];
    java.util.Arrays.fill(sig, (byte) seat);
    return new DemoLeiosNotify.Vote(rbHash, seat, sig);
  }

  @Test
  @DisplayName("(-) the hazard: the DISABLED gate lets a duplicate straight through, unchanged")
  void disabledGateIsAPassThrough() {
    List<DemoLeiosNotify.Vote> batch = List.of(vote(1, 7));

    assertFalse(LeiosVoteDedupGate.DISABLED.enabled());
    assertSame(batch, LeiosVoteDedupGate.DISABLED.admit(batch), "the caller's own list, untouched");
    assertSame(
        batch,
        LeiosVoteDedupGate.DISABLED.admit(batch),
        "and again — with no gate, N links deposit the same vote N times");
    assertEquals(0, LeiosVoteDedupGate.DISABLED.duplicates());
  }

  @Test
  @DisplayName("(+) THE FIX: an armed gate admits a vote once and refuses every later copy")
  void armedGateAdmitsAVoteOnce() {
    LeiosVoteDedupGate gate = new LeiosVoteDedupGate(64);
    List<DemoLeiosNotify.Vote> batch = List.of(vote(1, 7));

    assertSame(batch, gate.admit(batch), "the first arrival is entirely new");
    assertEquals(List.of(), gate.admit(batch), "the second link's copy is dropped whole");
    assertEquals(List.of(), gate.admit(batch));
    assertEquals(2, gate.duplicates());
    assertEquals(3, gate.received());
  }

  @Test
  @DisplayName("(+) a partly-seen batch keeps its NEW votes, in order")
  void mixedBatchKeepsItsNewVotesInOrder() {
    LeiosVoteDedupGate gate = new LeiosVoteDedupGate(64);
    gate.admit(List.of(vote(2, 7))); // seat 2 already seen on another link

    List<DemoLeiosNotify.Vote> admitted =
        gate.admit(List.of(vote(1, 7), vote(2, 7), vote(3, 7), vote(4, 7)));

    assertEquals(List.of(vote(1, 7), vote(3, 7), vote(4, 7)), admitted);
    assertEquals(1, gate.duplicates());
  }

  @Test
  @DisplayName("(+) identity is (rbHash, voterId, signature) — the same key the vote ring uses")
  void identityIsRbHashSeatAndSignature() {
    LeiosVoteDedupGate gate = new LeiosVoteDedupGate(64);
    gate.admit(List.of(vote(1, 7)));

    assertEquals(
        List.of(vote(1, 8)),
        gate.admit(List.of(vote(1, 8))),
        "the same seat on a DIFFERENT announcing RB is a different vote");
    assertEquals(
        List.of(vote(2, 7)),
        gate.admit(List.of(vote(2, 7))),
        "a different seat on the same RB is a different vote");
  }

  @Test
  @DisplayName("(+) nothing filtered ⇒ the caller's OWN list comes back (no copy on the hot path)")
  void nothingFilteredReturnsTheSameList() {
    LeiosVoteDedupGate gate = new LeiosVoteDedupGate(64);
    List<DemoLeiosNotify.Vote> batch = List.of(vote(1, 7), vote(2, 7));

    assertSame(batch, gate.admit(batch));
  }

  @Test
  @DisplayName("(+) the seen-set is BOUNDED: the oldest key ages out and its vote is admitted again")
  void seenSetIsBounded() {
    LeiosVoteDedupGate gate = new LeiosVoteDedupGate(2);
    gate.admit(List.of(vote(1, 7)));
    gate.admit(List.of(vote(2, 7)));
    gate.admit(List.of(vote(3, 7))); // evicts seat 1's key

    assertEquals(
        List.of(vote(1, 7)),
        gate.admit(List.of(vote(1, 7))),
        "a key that aged out of the window can no longer gate a vote — bounded, not perfect");
    assertEquals(
        List.of(), gate.admit(List.of(vote(3, 7))), "the newest keys still gate their duplicates");
  }

  @Test
  @DisplayName("(-) a null or empty batch is handed back untouched")
  void emptyBatchIsUntouched() {
    LeiosVoteDedupGate gate = new LeiosVoteDedupGate(64);
    List<DemoLeiosNotify.Vote> empty = List.of();

    assertSame(empty, gate.admit(empty));
    assertTrue(gate.status().contains("dropped=0"), gate.status());
  }
}
