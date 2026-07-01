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
package com.zw3rk.bean.index.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.IndexPoint;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

final class InMemoryLeiosIndexTest {

  @Test
  void indexesEbsTxRefsVotesDecodeRatesAndStats() {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    byte[] eb1 = filled(32, 0x11);
    byte[] eb2 = filled(32, 0x12);
    byte[] tx1 = filled(32, 0x21);
    byte[] tx2 = filled(32, 0x22);

    index.putEb(new LeiosEb(eb2, 100, 100, 0, 0, new byte[] {0x02}));
    index.putEb(new LeiosEb(eb1, 100, 100, 2, 80, new byte[] {0x01}));
    index.putEbTxs(new LeiosEbTxRefs(eb1, List.of(tx1, tx2)));
    index.putVotes(
        List.of(
            new LeiosVote(eb1, new byte[] {0x02}, 101, new byte[] {0x20}, new byte[0]),
            new LeiosVote(eb1, new byte[] {0x01}, 101, new byte[] {0x10}, new byte[0]),
            new LeiosVote(eb2, new byte[] {0x01}, 102, new byte[] {0x11}, new byte[0])));
    index.putVotes(
        List.of(new LeiosVote(eb1, new byte[] {0x01}, 101, new byte[] {0x55}, new byte[0])));
    index.putDecodeRate(new LeiosDecodeRate(eb1, 1, 2));

    assertEquals(
        List.of(
            new LeiosEb(eb1, 100, 100, 2, 80, new byte[] {0x01}),
            new LeiosEb(eb2, 100, 100, 0, 0, new byte[] {0x02})),
        index.ebsAtSlot(100));
    assertEquals(2, index.votesByEb(eb1).size(), "duplicate voter for one EB is ignored");
    assertArrayEquals(
        new byte[] {0x01}, index.votesByEb(eb1).get(0).voter(), "votes sorted by voter");
    assertEquals(
        List.of(
            new VoterParticipation(new byte[] {0x01}, 2),
            new VoterParticipation(new byte[] {0x02}, 1)),
        index.voterParticipation(0, 200));
    assertEquals(new LeiosEbTxRefs(eb1, List.of(tx1, tx2)), index.ebTxRefs(eb1).orElseThrow());
    assertEquals(new LeiosDecodeRate(eb1, 1, 2), index.decodeRate(eb1).orElseThrow());

    LeiosStats stats = index.stats();
    assertEquals(2, stats.ebCount());
    assertEquals(3, stats.voteCount());
    assertEquals(2, stats.ebTxRefCount());
    assertEquals(1, stats.decodeRateCount());
    assertEquals(102, stats.highWaterSlot());
  }

  @Test
  void firstEbObservationWinsButMissingTxRefsCanBeFilledLater() {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    byte[] ebHash = filled(32, 0x31);
    byte[] txHash = filled(32, 0x32);

    index.putEb(new LeiosEb(ebHash, 10, 10, 0, 0, new byte[] {0x01}));
    index.putEb(new LeiosEb(ebHash, 20, 20, 1, 100, new byte[] {0x02}));
    index.putEbTxs(new LeiosEbTxRefs(ebHash, List.of(txHash)));

    assertEquals(10, index.ebByHash(ebHash).orElseThrow().slot(), "first EB record wins");
    assertEquals(
        List.of(new LeiosEb(ebHash, 10, 10, 0, 0, new byte[] {0x01})), index.ebsAtSlot(10));
    assertTrue(index.ebsAtSlot(20).isEmpty(), "duplicate EB is not reindexed at a later slot");
    assertEquals(new LeiosEbTxRefs(ebHash, List.of(txHash)), index.ebTxRefs(ebHash).orElseThrow());
  }

  @Test
  void prunesOffChainRowsButKeepsRbCertRows() {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    byte[] oldEb = filled(32, 0x41);
    byte[] keptEb = filled(32, 0x42);
    byte[] oldTx = filled(32, 0x51);
    LeiosRbCert rb =
        new LeiosRbCert(
            new IndexPoint(5, filled(32, 0x61)),
            1,
            Optional.of(new byte[] {0x01}),
            Optional.empty());

    index.putEb(new LeiosEb(oldEb, 10, 10, 1, 20, new byte[0]));
    index.putEb(new LeiosEb(keptEb, 20, 20, 0, 0, new byte[0]));
    index.putEbTxs(new LeiosEbTxRefs(oldEb, List.of(oldTx)));
    index.putVotes(List.of(new LeiosVote(oldEb, new byte[] {0x01}, 11, new byte[0], new byte[0])));
    index.putDecodeRate(new LeiosDecodeRate(oldEb, 0, 1));
    index.putRbCert(rb);

    index.pruneBeforeSlot(20);

    assertTrue(index.ebByHash(oldEb).isEmpty());
    assertTrue(index.votesByEb(oldEb).isEmpty());
    assertTrue(index.ebTxRefs(oldEb).isEmpty());
    assertTrue(index.decodeRate(oldEb).isEmpty());
    assertEquals(List.of(new LeiosEb(keptEb, 20, 20, 0, 0, new byte[0])), index.ebsAtSlot(20));
    assertEquals(
        List.of(rb), index.rbCertsInRange(0, 100), "canonical RB certs are not retention-pruned");
  }

  @Test
  void pruneBeforeSlotDeletesOldVoteRowsEvenWhenEbIsKept() {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    byte[] keptEb = filled(32, 0x43);

    index.putEb(new LeiosEb(keptEb, 20, 20, 1, 20, new byte[0]));
    index.putVotes(List.of(new LeiosVote(keptEb, new byte[] {0x01}, 9, new byte[0], new byte[0])));

    index.pruneBeforeSlot(10);

    assertEquals(List.of(new LeiosEb(keptEb, 20, 20, 1, 20, new byte[0])), index.ebsAtSlot(20));
    assertTrue(index.votesByEb(keptEb).isEmpty());
    assertEquals(0, index.stats().voteCount());
  }

  @Test
  void duplicateVoteAdvancesHighWaterWithoutIncrementingCount() {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    byte[] eb = filled(32, 0x44);
    LeiosVote first = new LeiosVote(eb, new byte[] {0x01}, 11, new byte[0], new byte[0]);
    LeiosVote duplicateAtLaterSlot =
        new LeiosVote(eb, new byte[] {0x01}, 99, new byte[] {0x02}, new byte[0]);

    index.putVotes(List.of(first));
    index.putVotes(List.of(duplicateAtLaterSlot));

    assertEquals(List.of(first), index.votesByEb(eb));
    assertEquals(1, index.stats().voteCount());
    assertEquals(99, index.stats().highWaterSlot());
  }

  @Test
  void voterParticipationUsesVoteSlotAndDoesNotRequireEbInRange() {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    byte[] ebOutsideRange = filled(32, 0x45);
    byte[] ebMissing = filled(32, 0x46);
    byte[] ebInsideRange = filled(32, 0x47);
    byte[] voter1 = new byte[] {0x01};
    byte[] voter2 = new byte[] {0x02};
    byte[] voter3 = new byte[] {0x03};

    index.putEb(new LeiosEb(ebOutsideRange, 5, 5, 0, 0, new byte[0]));
    index.putEb(new LeiosEb(ebInsideRange, 55, 55, 0, 0, new byte[0]));
    index.putVotes(
        List.of(
            new LeiosVote(ebOutsideRange, voter1, 50, new byte[0], new byte[0]),
            new LeiosVote(ebMissing, voter2, 60, new byte[0], new byte[0]),
            new LeiosVote(ebInsideRange, voter3, 70, new byte[0], new byte[0])));

    assertEquals(
        List.of(new VoterParticipation(voter1, 1), new VoterParticipation(voter2, 1)),
        index.voterParticipation(50, 60));
    assertTrue(index.voterParticipation(5, 5).isEmpty(), "EB slot alone does not count");
  }

  @Test
  void rollbackRemovesRbCertRowsStrictlyAfterTarget() {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    IndexPoint p1 = new IndexPoint(10, filled(32, 0x71));
    IndexPoint p2 = new IndexPoint(20, filled(32, 0x72));
    IndexPoint p3 = new IndexPoint(20, filled(32, 0x73));
    LeiosRbCert c1 = new LeiosRbCert(p1, 1, Optional.of(new byte[] {0x01}), Optional.empty());
    LeiosRbCert c2 = new LeiosRbCert(p2, 2, Optional.of(new byte[] {0x02}), Optional.empty());
    LeiosRbCert c3 = new LeiosRbCert(p3, 3, Optional.empty(), Optional.of(new byte[] {0x03}));

    index.putRbCert(c1);
    index.putRbCert(c2);
    index.putRbCert(c3);
    index.rollbackTo(p2);

    assertEquals(List.of(c1, c2), index.rbCertsInRange(0, 100));
    assertEquals(c2, index.rbCertByBlockHash(p2.hash()).orElseThrow());
    assertTrue(index.rbCertByBlockHash(p3.hash()).isEmpty());
  }

  @Test
  void rollbackRemovesSameSlotRbCertRowsWhoseHashSortsBeforeTarget() {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    IndexPoint before = new IndexPoint(10, filled(32, 0x70));
    IndexPoint staleLower = new IndexPoint(20, filled(32, 0x71));
    IndexPoint target = new IndexPoint(20, filled(32, 0x72));
    IndexPoint future = new IndexPoint(21, filled(32, 0x74));
    LeiosRbCert cBefore =
        new LeiosRbCert(before, 1, Optional.of(new byte[] {0x01}), Optional.empty());
    LeiosRbCert cStaleLower =
        new LeiosRbCert(staleLower, 2, Optional.of(new byte[] {0x02}), Optional.empty());
    LeiosRbCert cTarget =
        new LeiosRbCert(target, 3, Optional.empty(), Optional.of(new byte[] {0x03}));
    LeiosRbCert cFuture =
        new LeiosRbCert(future, 4, Optional.empty(), Optional.of(new byte[] {0x04}));

    index.putRbCert(cBefore);
    index.putRbCert(cStaleLower);
    index.putRbCert(cTarget);
    index.putRbCert(cFuture);
    index.rollbackTo(target);

    assertEquals(List.of(cBefore, cTarget), index.rbCertsInRange(0, 100));
    assertTrue(index.rbCertByBlockHash(staleLower.hash()).isEmpty());
    assertTrue(index.rbCertByBlockHash(future.hash()).isEmpty());
    assertEquals(2, index.stats().rbCertCount());
  }

  @Test
  void statusIsStoredSeparately() {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    assertEquals(LeiosFollowerStatus.DISABLED, index.followerStatus());

    LeiosFollowerStatus status =
        new LeiosFollowerStatus(true, "connected", 77, 1234, Optional.of("last reconnect"));
    index.updateFollowerStatus(status);

    assertEquals(status, index.followerStatus());
    assertEquals(77, index.stats().highWaterSlot());
  }

  private static byte[] filled(int len, int value) {
    byte[] out = new byte[len];
    java.util.Arrays.fill(out, (byte) value);
    return out;
  }
}
