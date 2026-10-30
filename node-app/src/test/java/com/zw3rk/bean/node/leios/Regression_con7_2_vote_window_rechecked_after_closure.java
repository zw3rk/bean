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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;

/**
 * CON7-2: the vote window is rechecked after the vote-time closure check. The check is slow I/O run
 * against the pre-check clock, so a vote admitted in-window could be reserved (and cast) after the
 * deadline passed. Pre-fix the reservation used the stale timestamp; now the freshly-read clock
 * re-judges the window and an elapsed window withholds the vote.
 */
final class Regression_con7_2_vote_window_rechecked_after_closure {

  // lHdr=2 ⇒ the window opens at announce+6; lVote=20 ⇒ it closes at announce+26.
  private static final LeiosParams PARAMS =
      new LeiosParams(2, 20, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static final long ANNOUNCE = 100;
  private static final long NOW = ANNOUNCE + 6; // window open, on its first slot
  private static final long DEADLINE = ANNOUNCE + 26;

  private static byte[] bytes(int n, int fill) {
    byte[] b = new byte[n];
    java.util.Arrays.fill(b, (byte) fill);
    return b;
  }

  /** An ENFORCE check that is always VALID but first jumps {@code clock} to {@code jumpTo}. */
  private static final class JumpingCheck implements LeiosVoteClosureCheck {
    final AtomicLong clock;
    final long jumpTo;

    JumpingCheck(AtomicLong clock, long jumpTo) {
      this.clock = clock;
      this.jumpTo = jumpTo;
    }

    @Override
    public Mode mode() {
      return Mode.ENFORCE;
    }

    @Override
    public com.zw3rk.bean.storage.LedgerHandle announcerLedger() {
      return LeiosTestLedgers.MARKER;
    }

    @Override
    public Outcome check(long announceSlot, byte[] ebHash, java.util.List<byte[]> closure) {
      clock.set(jumpTo); // the slow check: the clock moves while it runs
      return Outcome.VALID_OUTCOME;
    }
  }

  private static LeiosProducerService votingService(byte[] pool) {
    List<byte[]> locals = List.of(pool);
    return LeiosProducerService.build(
            0,
            LeiosTestStake.DEVNET_EPOCHS,
            LeiosTestStake.keyed(List.of(new PoolStake(pool, 100))),
            LeiosTestStake.operators(locals),
            locals,
            PARAMS,
            new Mempool(new HashMap<>(), null, -1, 1 << 20),
            new LeiosProducerStore())
        .orElseThrow(() -> new IllegalStateException("producer must build from a 1-pool stake"));
  }

  private static byte[] announcedEb(LeiosProducerService svc, byte[] rbHash) {
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(bytes(32, 0x11), 3)));
    svc.onRbAnnouncement(rbHash, ANNOUNCE, eb.id());
    svc.sink().ebFetched(eb, List.of());
    svc.setSelectedTipSupplier(() -> Optional.of(rbHash.clone()));
    return eb.id();
  }

  /**
   * Pin the recheck clock. Reflective so this one file compiles (and behaviourally contrasts)
   * against the pre-fix service too, which has neither the setter nor the recheck: then the pin is
   * a no-op and the stale timestamp path runs as it did before the fix.
   */
  private static void pinClock(LeiosProducerService svc, AtomicLong clock) {
    try {
      var setter =
          LeiosProducerService.class.getDeclaredMethod(
              "setVoteClock", java.util.function.LongSupplier.class);
      setter.setAccessible(true);
      setter.invoke(svc, (java.util.function.LongSupplier) clock::get);
    } catch (NoSuchMethodException missing) {
      // Pre-fix: no injectable clock and no recheck — the vote path below runs unmodified.
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * (−) The closure check runs past the deadline: the vote must be withheld. Pre-fix the stale
   * pre-check timestamp reserved the vote, so it was cast.
   */
  @Test
  void aVoteIsWithheldWhenTheWindowElapsedDuringTheClosureCheck() {
    byte[] pool = bytes(28, 0x21);
    byte[] rbHash = bytes(32, 0x22);
    LeiosProducerService svc = votingService(pool);
    announcedEb(svc, rbHash);
    AtomicLong clock = new AtomicLong(NOW);
    pinClock(svc, clock);
    svc.setVoteClosureCheck(new JumpingCheck(clock, DEADLINE + 1));

    svc.onVoteTick(NOW);

    assertTrue(
        svc.status().contains("votes cast=0"),
        "no vote may be cast once the window elapsed during the check: " + svc.status());
  }

  /** (+) When the clock is still in-window after the check, the vote is cast. */
  @Test
  void aVoteIsCastWhenTheWindowStillHoldsAfterTheClosureCheck() {
    byte[] pool = bytes(28, 0x31);
    byte[] rbHash = bytes(32, 0x32);
    LeiosProducerService svc = votingService(pool);
    announcedEb(svc, rbHash);
    AtomicLong clock = new AtomicLong(NOW);
    pinClock(svc, clock);
    svc.setVoteClosureCheck(new JumpingCheck(clock, NOW)); // the check takes no time

    svc.onVoteTick(NOW);

    assertTrue(
        svc.status().contains("votes cast=1"),
        "an in-window check must still let the vote through: " + svc.status());
  }
}
