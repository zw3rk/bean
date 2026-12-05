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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotifyServer;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosVoteMalformedException;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * rc-2026w47 (ouroboros-consensus #2534) as ProductionStage wires it: the demo store relays a
 * peer's vote only while its announcing RB is among the newest 8 blocks of the ChainDb's current
 * chain, once, and only when its signature decodes as a G1 point in the subgroup; the tally
 * observer still receives every vote. Before the fix the store relayed every deposit, whatever the
 * point or the signature.
 */
final class Regression_w47_production_relays_votes_only_in_window {

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[0] = 0x5A;
    h[31] = (byte) n;
    return h;
  }

  private static ChainDb.Block block(int n) {
    return new ChainDb.Block(
        n,
        20L * n,
        hash(n),
        n == 0 ? new byte[0] : hash(n - 1),
        new byte[] {(byte) n},
        new byte[] {(byte) n});
  }

  /** A real demo-wire vote: the seat's pool key signs the announcing RB, as a voter does. */
  private static DemoLeiosNotify.Vote vote(int block, int seat) {
    byte[] pool = new byte[28];
    pool[0] = (byte) seat;
    pool[27] = 0x42;
    byte[] sig =
        BlsVote.signDemoVote(
            BlsVote.demoVoteSecretKeyFromPoolId(pool),
            com.zw3rk.bean.consensus.leios.LeiosVoteTally.preimage(hash(block)));
    return new DemoLeiosNotify.Vote(hash(block), seat, sig);
  }

  /** A flag-set 48-byte value off the curve: {@code x^3 + 4} is not a square mod p. */
  static byte[] offCurveSignature() {
    BigInteger p =
        new BigInteger(
            "1a0111ea397fe69a4b1ba7b6434bacd764774b84f38512bf6730d2a0"
                + "f6b0f6241eabfffeb153ffffb9feffffffffaaab",
            16);
    BigInteger half = p.subtract(BigInteger.ONE).shiftRight(1);
    BigInteger x = BigInteger.ONE;
    while (x.pow(3).add(BigInteger.valueOf(4)).mod(p).modPow(half, p).equals(BigInteger.ONE)) {
      x = x.add(BigInteger.ONE);
    }
    byte[] raw = x.toByteArray();
    byte[] sig = new byte[48];
    System.arraycopy(raw, 0, sig, 48 - raw.length, raw.length);
    sig[0] |= (byte) 0x80;
    return sig;
  }

  private static List<DemoLeiosNotify.Vote> drain(
      LeiosRelayStore store, DemoLeiosNotifyServer.Source sub, DemoLeiosNotify.Vote end)
      throws InterruptedException {
    store.putVotes(List.of(end));
    List<DemoLeiosNotify.Vote> served = new ArrayList<>();
    while (!served.contains(end)) {
      if (sub.next() instanceof DemoLeiosNotify.Votes vs) {
        served.addAll(vs.votes());
      }
    }
    return served;
  }

  @Test
  @Timeout(30)
  void onlyVotesForTheNewestEightBlocksAreRelayed(@TempDir Path dir) throws Exception {
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      for (int i = 0; i <= 11; i++) {
        chainDb.addBlock(block(i)); // newest eight: heights 4..11
      }
      LeiosRelayStore store = new LeiosRelayStore();
      ProductionStage.relayVotesInWindow(store, chainDb);
      List<DemoLeiosNotify.Vote> observed = new CopyOnWriteArrayList<>();
      store.setVoteObserver(observed::addAll);
      DemoLeiosNotifyServer.Source sub = store.notificationSource();

      DemoLeiosNotify.Vote old = vote(3, 0);
      DemoLeiosNotify.Vote oldest = vote(4, 0);
      DemoLeiosNotify.Vote tip = vote(11, 0);
      store.putVotes(List.of(old, oldest, tip));
      store.putVotes(List.of(tip)); // a repeat while votable
      chainDb.addBlock(block(12)); // height 4 leaves the window
      store.putVotes(List.of(vote(4, 1)));
      DemoLeiosNotify.Vote end = vote(12, 0);

      assertEquals(List.of(oldest, tip, end), drain(store, sub, end));
      assertEquals(6, observed.size(), "the tally observer sees every deposited vote");
      assertEquals(2, store.votesNotVotable(), "height 3, then height 4 after it aged out");
      assertEquals(1, store.votesRelayDuplicates());
    }
  }

  /**
   * A flag-set 48-byte value ON the curve but outside the order-r subgroup: the smallest x with
   * {@code x^3 + 4} a square. A curve point lies in the subgroup with probability 1/h (h ~ 2^126),
   * and the crypto regression pins that this one does not.
   */
  static byte[] onCurveOutsideTheSubgroup() {
    BigInteger p =
        new BigInteger(
            "1a0111ea397fe69a4b1ba7b6434bacd764774b84f38512bf6730d2a0"
                + "f6b0f6241eabfffeb153ffffb9feffffffffaaab",
            16);
    BigInteger half = p.subtract(BigInteger.ONE).shiftRight(1);
    BigInteger x = BigInteger.ONE;
    while (!x.pow(3).add(BigInteger.valueOf(4)).mod(p).modPow(half, p).equals(BigInteger.ONE)) {
      x = x.add(BigInteger.ONE);
    }
    byte[] raw = x.toByteArray();
    byte[] sig = new byte[48];
    System.arraycopy(raw, 0, sig, 48 - raw.length, raw.length);
    sig[0] |= (byte) 0x80;
    return sig;
  }

  @Test
  @Timeout(30)
  void anOffCurveSignatureOnTheTipEndsTheSessionAfterTheVotesBeforeIt(@TempDir Path dir)
      throws Exception {
    // w47 answers a flagged non-point on an in-window RB with MalformedSignature and disconnects
    // the sender (LeiosVoteState.hs:78-79, NodeToNode.hs:745-751 at d91b35575); w46 fails its
    // decode. Round 4 (owner, 2026-11-22): bean ends the session the same way.
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      for (int i = 0; i <= 3; i++) {
        chainDb.addBlock(block(i));
      }
      LeiosRelayStore store = new LeiosRelayStore();
      ProductionStage.relayVotesInWindow(store, chainDb);
      List<DemoLeiosNotify.Vote> observed = new CopyOnWriteArrayList<>();
      store.setVoteObserver(observed::addAll);
      DemoLeiosNotifyServer.Source sub = store.notificationSource();

      byte[] offCurve = offCurveSignature();
      assertTrue((offCurve[0] & 0x80) != 0, "the compression flag is set: it passes the decoder");
      DemoLeiosNotify.Vote good = vote(3, 1);
      DemoLeiosNotify.Vote bad = new DemoLeiosNotify.Vote(hash(3), 0, offCurve);
      DemoLeiosNotify.Vote after = vote(3, 2);
      assertThrows(
          LeiosVoteMalformedException.class, () -> store.putVotes(List.of(good, bad, after)));
      assertEquals(List.of(good), observed, "the votes before it were taken, none after it");
      assertEquals(1, store.votesMalformedInWindow());

      // On the curve but outside the subgroup: upstream's blsUncompress refuses it too.
      DemoLeiosNotify.Vote notInGroup =
          new DemoLeiosNotify.Vote(hash(3), 4, onCurveOutsideTheSubgroup());
      assertThrows(LeiosVoteMalformedException.class, () -> store.putVotes(List.of(notInGroup)));

      // A real G1 point that is not this seat's vote (another key signed it): relayed, no
      // disconnect; the tally rejects it later (w47: InvalidSignature, peer kept).
      DemoLeiosNotify.Vote wrongKey = new DemoLeiosNotify.Vote(hash(3), 5, vote(3, 9).signature());
      // An off-curve value for an RB outside the window never reaches the check.
      DemoLeiosNotify.Vote oldJunk = new DemoLeiosNotify.Vote(hash(0), 6, offCurve);
      chainDb.addBlock(block(4));
      chainDb.addBlock(block(5));
      chainDb.addBlock(block(6));
      chainDb.addBlock(block(7));
      chainDb.addBlock(block(8)); // newest eight: heights 1..8
      store.putVotes(List.of(wrongKey, oldJunk));

      assertEquals(List.of(good, wrongKey, vote(3, 7)), drain(store, sub, vote(3, 7)));
      assertEquals(2, store.votesMalformedInWindow());
    }
  }
}
