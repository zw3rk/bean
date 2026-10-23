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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Protocol-version parity of the vote-time closure check (PLAN C5, {@code
 * prop_otherProtVerRevalidates}).
 *
 * <p>Bean has no per-transaction validation cache. The cached result is the one closure-check
 * outcome. Below W42 it stays once per ranking block. Under W42 it is reused only while the enacted
 * protocol major has the same parity; a different parity runs the check again before the vote. The
 * enacted major is the raw field, not {@link Mempool#protocolMajor()}, which a Dijkstra tip pins at
 * 12.
 */
final class W42VoteClosureParityTest {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  @BeforeEach
  void unarmed() {
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
  }

  @AfterEach
  void disarm() {
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
  }

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n + i);
    }
    return b;
  }

  private static byte[] rb(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 3 + i);
    }
    return b;
  }

  /** One local pool. The mempool is retained so the test can move the enacted major. */
  private static final class Harness {
    final byte[] p0 = pool(0);
    final Mempool mempool = Mempool.witnessesValid(1 << 20);
    final LeiosProducerService svc;
    final List<DemoLeiosNotify.Vote> diffused = new CopyOnWriteArrayList<>();
    Optional<byte[]> tip = Optional.empty();

    Harness() {
      List<PoolStake> dist = List.of(new PoolStake(p0, 100), new PoolStake(pool(40), 300));
      svc =
          LeiosProducerService.build(
                  0,
                  LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(dist),
                  LeiosTestStake.operators(List.of(p0)),
                  List.of(p0),
                  PARAMS,
                  mempool,
                  new LeiosProducerStore())
              .orElseThrow();
      svc.setSelectedTipSupplier(() -> tip);
      svc.enableDemoWire().setVoteObserver(diffused::addAll);
    }

    void announceWithClosure(byte[] rbHash, long slot) {
      EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
      svc.onRbAnnouncement(rbHash, slot, eb.id());
      svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
      svc.sink().ebFetched(eb, List.of(new byte[48]));
    }
  }

  /** A closure check whose outcome the test can replace between ticks. Every call is counted. */
  private static final class SwitchingCheck implements LeiosVoteClosureCheck {
    private final Mode mode;
    private final AtomicReference<Outcome> outcome;
    final AtomicInteger calls = new AtomicInteger();

    SwitchingCheck(Mode mode, Outcome outcome) {
      this.mode = mode;
      this.outcome = new AtomicReference<>(outcome);
    }

    void setOutcome(Outcome outcome) {
      this.outcome.set(outcome);
    }

    @Override
    public Mode mode() {
      return mode;
    }

    @Override
    public Outcome check(long announceSlot, byte[] ebHash, List<byte[]> closure) {
      calls.incrementAndGet();
      return outcome.get();
    }
  }

  private static void armW42() {
    System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "true");
    LeiosPrototype.arm(LeiosPrototype.W42);
  }

  @Test
  void belowW42AProtocolMajorFlipDoesNotRevalidate() {
    Harness h = new Harness();
    SwitchingCheck check =
        new SwitchingCheck(
            LeiosVoteClosureCheck.Mode.ENFORCE, LeiosVoteClosureCheck.Outcome.invalid("stale"));
    h.svc.setVoteClosureCheck(check);
    byte[] rbHash = rb(1);
    h.announceWithClosure(rbHash, 1000);
    h.tip = Optional.of(rbHash);
    h.mempool.setProtocolMajor(10);

    h.svc.onVoteTick(1003);
    assertEquals(1, check.calls.get());
    assertEquals(0, h.diffused.size());

    h.mempool.setProtocolMajor(11);
    check.setOutcome(LeiosVoteClosureCheck.Outcome.VALID_OUTCOME);
    h.svc.onVoteTick(1005);

    assertEquals(1, check.calls.get(), "below W42 the check stays once per ranking block");
    assertEquals(0, h.diffused.size(), "the cached refusal still withholds the vote");
    assertTrue(h.svc.contextFor(rbHash).closureInvalidObserved);
  }

  @Test
  void underW42TheSameParityDoesNotRevalidate() {
    Harness h = new Harness();
    armW42();
    SwitchingCheck check =
        new SwitchingCheck(
            LeiosVoteClosureCheck.Mode.ENFORCE, LeiosVoteClosureCheck.Outcome.invalid("stale"));
    h.svc.setVoteClosureCheck(check);
    byte[] rbHash = rb(2);
    h.announceWithClosure(rbHash, 2000);
    h.tip = Optional.of(rbHash);
    h.mempool.setProtocolMajor(10);

    h.svc.onVoteTick(2003);
    assertEquals(1, check.calls.get());
    assertEquals(0, h.diffused.size());
    assertEquals(10, h.svc.contextFor(rbHash).closureCheckMajor);

    h.mempool.setProtocolMajor(12);
    check.setOutcome(LeiosVoteClosureCheck.Outcome.VALID_OUTCOME);
    h.svc.onVoteTick(2005);

    assertEquals(1, check.calls.get(), "majors 10 and 12 have the same parity");
    assertEquals(0, h.diffused.size());
    assertEquals(10, h.svc.contextFor(rbHash).closureCheckMajor);
    assertTrue(h.svc.contextFor(rbHash).closureInvalidObserved);
  }

  @Test
  void underW42ADifferentParityRevalidatesBeforeTheVote() {
    Harness h = new Harness();
    armW42();
    // A Dijkstra tip pins protocolMajor() at 12. The vote path must read the enacted field, or
    // this 10 → 11 bump is invisible and the second tick does not re-check.
    h.mempool.setDijkstraTip(() -> true);
    SwitchingCheck check =
        new SwitchingCheck(
            LeiosVoteClosureCheck.Mode.ENFORCE, LeiosVoteClosureCheck.Outcome.invalid("stale"));
    h.svc.setVoteClosureCheck(check);
    byte[] rbHash = rb(3);
    h.announceWithClosure(rbHash, 9000);
    h.tip = Optional.of(rbHash);
    h.mempool.setProtocolMajor(10);
    assertEquals(12, h.mempool.protocolMajor());
    assertEquals(10, h.mempool.enactedProtocolMajor());

    h.svc.onVoteTick(9003);
    assertEquals(1, check.calls.get());
    assertEquals(0, h.diffused.size(), "the first parity refuses the vote");
    assertTrue(h.svc.contextFor(rbHash).closureInvalidObserved);

    h.mempool.setProtocolMajor(11);
    assertEquals(12, h.mempool.protocolMajor(), "the Dijkstra pin stays 12 across the bump");
    assertEquals(11, h.mempool.enactedProtocolMajor());
    check.setOutcome(LeiosVoteClosureCheck.Outcome.VALID_OUTCOME);
    h.svc.onVoteTick(9005);

    assertEquals(2, check.calls.get(), "the other parity runs the check again");
    assertEquals(1, h.diffused.size(), "a VALID re-check casts the vote");
    assertEquals(11, h.svc.contextFor(rbHash).closureCheckMajor);
    assertFalse(
        h.svc.contextFor(rbHash).closureInvalidObserved,
        "the VALID re-check clears the closure-invalid flag");

    h.svc.onVoteTick(9006);
    assertEquals(2, check.calls.get(), "the new parity is reused");
    assertEquals(1, h.diffused.size());
  }
}
