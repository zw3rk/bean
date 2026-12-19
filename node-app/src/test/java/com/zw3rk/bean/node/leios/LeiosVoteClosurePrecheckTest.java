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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.VotePathTimers;
import com.zw3rk.bean.storage.LedgerHandle;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The ENFORCE vote-time closure check runs before the vote window opens once the tip is the
 * announcer, the closure is held and the exact announcer ledger is captured. The vote at window
 * open reads the cached verdict; the verdict, its inputs, the W42 parity re-check and the refusal
 * are unchanged. {@value LeiosProducerService#VOTE_CLOSURE_PRECHECK_PROPERTY}{@code =false}
 * restores the inline check at window time.
 *
 * <p>Window: announce slot 1000, open at 1003 (slot-onset judging, no wall clock wired).
 */
final class LeiosVoteClosurePrecheckTest {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  @BeforeEach
  void reset() {
    LeiosPrototype.resetForTesting();
    System.clearProperty(LeiosProducerService.VOTE_CLOSURE_PRECHECK_PROPERTY);
  }

  @AfterEach
  void cleanup() {
    LeiosPrototype.resetForTesting();
    System.clearProperty(LeiosProducerService.VOTE_CLOSURE_PRECHECK_PROPERTY);
    VotePathTimers.install(null);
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

  /**
   * An ENFORCE check whose outcome the test sets, which records each call's thread and ledger, and
   * which offers the exact announcer ledger only once {@code folded}. An optional gate holds a call
   * until the test releases it.
   */
  private static final class CountingCheck implements LeiosVoteClosureCheck {
    final AtomicReference<Outcome> outcome = new AtomicReference<>(Outcome.VALID_OUTCOME);
    final AtomicInteger calls = new AtomicInteger();
    final List<String> threads = new CopyOnWriteArrayList<>();
    final List<LedgerHandle> ledgers = new CopyOnWriteArrayList<>();
    volatile boolean folded = true;
    volatile CountDownLatch gate;
    final CountDownLatch entered = new CountDownLatch(1);

    @Override
    public Mode mode() {
      return Mode.ENFORCE;
    }

    @Override
    public LedgerHandle announcerLedgerAt(long announceSlot, byte[] rbHash) {
      return folded ? LeiosTestLedgers.MARKER : null;
    }

    @Override
    public Outcome check(long announceSlot, byte[] ebHash, List<byte[]> closure) {
      return check(announceSlot, ebHash, closure, null);
    }

    @Override
    public Outcome check(
        long announceSlot, byte[] ebHash, List<byte[]> closure, LedgerHandle announcerLedger) {
      calls.incrementAndGet();
      threads.add(Thread.currentThread().getName());
      ledgers.add(announcerLedger);
      entered.countDown();
      CountDownLatch g = gate;
      if (g != null) {
        try {
          g.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
      return outcome.get();
    }
  }

  /** Counts the accounting's closure-check records and collects miss classifications. */
  private static final class Recorder implements LeiosVoteAccounting {
    final AtomicInteger closureChecks = new AtomicInteger();
    final List<String> missReasons = new CopyOnWriteArrayList<>();

    @Override
    public void onClosureCheck(
        byte[] rbHash,
        LeiosVoteClosureCheck.Status status,
        boolean enforced,
        String reason,
        long micros) {
      closureChecks.incrementAndGet();
    }

    @Override
    public void onMissClassified(byte[] rbHash, String serviceReason) {
      missReasons.add(serviceReason);
    }
  }

  private static final class Harness {
    final byte[] p0 = pool(0);
    final Mempool mempool = Mempool.witnessesValid(1 << 20);
    final LeiosProducerService svc;
    final List<DemoLeiosNotify.Vote> diffused = new CopyOnWriteArrayList<>();
    final Recorder recorder = new Recorder();
    final List<String> lines = new CopyOnWriteArrayList<>();
    Optional<byte[]> tip = Optional.empty();

    Harness(LeiosVoteClosureCheck check) {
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
      svc.setVoteAccounting(recorder);
      svc.setVotePathTimers(new VotePathTimers(lines::add, System::currentTimeMillis, 300_000L));
      svc.setVoteClosureCheck(check);
    }

    void announceWithClosure(byte[] rbHash, long slot) {
      EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
      svc.onRbAnnouncement(rbHash, slot, eb.id());
      svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
      svc.sink().ebFetched(eb, List.of(new byte[48]));
    }

    void awaitPrechecks() {
      assertTrue(svc.awaitVoteClosurePrechecks(5_000), "pre-checks finish");
    }
  }

  @Test
  void aClosureHeldBeforeTheWindowIsValidatedBeforeItAndTheVoteReadsTheCache() {
    CountingCheck check = new CountingCheck();
    Harness h = new Harness(check);
    byte[] rbHash = rb(1);
    h.announceWithClosure(rbHash, 1000);
    h.tip = Optional.of(rbHash);

    h.svc.onVoteTick(1001); // before the window: tip, ledger, closure all in hand
    h.awaitPrechecks();
    assertEquals(1, check.calls.get(), "the check ran before the window");
    assertEquals("leios-vote-closure-precheck", check.threads.get(0), "off the pulse thread");
    assertSame(LeiosTestLedgers.MARKER, check.ledgers.get(0), "judged against ctx.voteLedger");
    assertTrue(h.diffused.isEmpty(), "no vote before the window");
    h.svc.onVoteTick(1002);
    h.awaitPrechecks();
    assertEquals(1, check.calls.get(), "at most once per context");
    assertEquals(1, h.svc.voteClosurePrechecksSubmitted());

    h.svc.onVoteTick(1003); // window open
    assertEquals(1, h.diffused.size(), "the vote leaves at window open");
    assertEquals(1, check.calls.get(), "the vote read the cached verdict, no second check");
    assertEquals(1, h.recorder.closureChecks.get(), "accounting fires once");
    h.svc.onVoteTick(1009);
    assertEquals(1, h.lines.size(), "one vote-path line per RB: " + h.lines);
    String line = h.lines.get(0);
    assertTrue(line.contains("validateOnPath=no(pre-window)"), line);
    assertTrue(line.contains(" validate="), line);
    assertTrue(line.contains("outcome=voted"), line);
  }

  @Test
  void aPrecheckStillInFlightAtWindowOpenIsAwaitedInTheSameTick() throws Exception {
    CountingCheck check = new CountingCheck();
    check.gate = new CountDownLatch(1);
    Harness h = new Harness(check);
    byte[] rbHash = rb(2);
    h.announceWithClosure(rbHash, 1000);
    h.tip = Optional.of(rbHash);

    h.svc.onVoteTick(1002);
    assertTrue(check.entered.await(5, TimeUnit.SECONDS), "the pre-check started");
    CountDownLatch release = check.gate;
    Thread releaser =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    Thread.sleep(100);
                  } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                  }
                  release.countDown();
                });
    h.svc.onVoteTick(1003); // window open while the pre-check is still running
    releaser.join();
    assertEquals(1, h.diffused.size(), "the same tick waited for the verdict and voted");
    assertEquals(1, check.calls.get(), "no second check");
  }

  @Test
  void anInvalidPrecheckStillRefusesAtWindowTime() {
    CountingCheck check = new CountingCheck();
    check.outcome.set(LeiosVoteClosureCheck.Outcome.invalid("input not found"));
    Harness h = new Harness(check);
    byte[] rbHash = rb(3);
    h.announceWithClosure(rbHash, 1000);
    h.tip = Optional.of(rbHash);

    h.svc.onVoteTick(1001);
    h.awaitPrechecks();
    assertEquals(1, check.calls.get());
    assertFalse(
        h.svc.contextFor(rbHash).closureInvalidObserved,
        "the pre-check only caches; the refusal is the window's decision");

    h.svc.onVoteTick(1003);
    h.svc.onVoteTick(1005);
    assertTrue(h.diffused.isEmpty(), "the cached INVALID refuses the vote");
    assertTrue(h.svc.contextFor(rbHash).closureInvalidObserved);
    assertEquals(1, check.calls.get());
    h.svc.onVoteTick(1009);
    assertEquals(List.of("closure-invalid"), h.recorder.missReasons);
    assertEquals(1, h.lines.size(), h.lines.toString());
    assertTrue(h.lines.get(0).contains("outcome=declined:closure-invalid"), h.lines.get(0));
  }

  @Test
  void anUnavailablePrecheckStillRefusesAtWindowTime() {
    CountingCheck check = new CountingCheck();
    check.outcome.set(LeiosVoteClosureCheck.Outcome.unavailable("checker down"));
    Harness h = new Harness(check);
    byte[] rbHash = rb(4);
    h.announceWithClosure(rbHash, 1000);
    h.tip = Optional.of(rbHash);

    h.svc.onVoteTick(1001);
    h.awaitPrechecks();
    h.svc.onVoteTick(1003);
    assertTrue(h.diffused.isEmpty(), "UNAVAILABLE fails closed at window time");
    assertEquals(1, check.calls.get());
  }

  @Test
  void aNullVoteLedgerIsNeverPrechecked() {
    CountingCheck check = new CountingCheck();
    check.folded = false; // the exact announcer state is not folded yet
    Harness h = new Harness(check);
    byte[] rbHash = rb(5);
    h.announceWithClosure(rbHash, 1000);
    h.tip = Optional.of(rbHash);

    h.svc.onVoteTick(1001);
    h.svc.onVoteTick(1002);
    h.awaitPrechecks();
    assertEquals(0, check.calls.get(), "no announcer ledger: nothing is judged");
    assertEquals(0, h.svc.voteClosurePrechecksSubmitted());
    assertNull(h.svc.contextFor(rbHash).voteLedger);
    assertEquals(
        0,
        h.svc.contextFor(rbHash).announcerWaitStartMillis,
        "a pre-window miss is not counted as an in-window announcer wait");

    check.folded = true;
    h.svc.onVoteTick(1003);
    assertEquals(1, check.calls.get(), "the window checks inline, as before");
    assertFalse(check.threads.get(0).equals("leios-vote-closure-precheck"), "on the path");
    assertEquals(1, h.diffused.size());
  }

  @Test
  void theKillSwitchRestoresTheInlineCheck() {
    System.setProperty(LeiosProducerService.VOTE_CLOSURE_PRECHECK_PROPERTY, "false");
    CountingCheck check = new CountingCheck();
    Harness h = new Harness(check);
    byte[] rbHash = rb(6);
    h.announceWithClosure(rbHash, 1000);
    h.tip = Optional.of(rbHash);

    h.svc.onVoteTick(1001);
    h.svc.onVoteTick(1002);
    h.awaitPrechecks();
    assertEquals(0, check.calls.get(), "switched off: nothing runs before the window");
    assertNull(h.svc.contextFor(rbHash).voteLedger, "nor is the ledger captured early");

    h.svc.onVoteTick(1003);
    assertEquals(1, check.calls.get());
    assertFalse(check.threads.get(0).equals("leios-vote-closure-precheck"), "on the path");
    assertEquals(1, h.diffused.size());
    assertEquals(1, h.lines.size(), h.lines.toString());
    assertTrue(h.lines.get(0).contains("validateOnPath=yes"), h.lines.get(0));
  }

  @Test
  void aParityChangeBetweenThePrecheckAndTheWindowRechecks() {
    CountingCheck check = new CountingCheck();
    check.outcome.set(LeiosVoteClosureCheck.Outcome.invalid("stale"));
    Harness h = new Harness(check);
    LeiosPrototype.arm(LeiosPrototype.W42); // armed after the build, as W42VoteClosureParityTest
    h.mempool.setProtocolMajor(10);
    byte[] rbHash = rb(7);
    h.announceWithClosure(rbHash, 1000);
    h.tip = Optional.of(rbHash);

    h.svc.onVoteTick(1001);
    h.awaitPrechecks();
    assertEquals(1, check.calls.get());
    assertEquals(10, h.svc.contextFor(rbHash).closureCheckMajor);

    h.mempool.setProtocolMajor(11); // other parity before the window opens
    check.outcome.set(LeiosVoteClosureCheck.Outcome.VALID_OUTCOME);
    h.svc.onVoteTick(1003);
    assertEquals(2, check.calls.get(), "the other parity re-checks at window time");
    assertSame(LeiosTestLedgers.MARKER, check.ledgers.get(1), "against ctx.voteLedger again");
    assertEquals(11, h.svc.contextFor(rbHash).closureCheckMajor);
    assertEquals(1, h.diffused.size(), "the VALID re-check casts the vote");
  }
}
