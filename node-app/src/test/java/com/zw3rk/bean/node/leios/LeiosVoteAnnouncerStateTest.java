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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * The ENFORCE vote-time closure check judges against the ledger state AT the announcing RB, never
 * the parent state the selected handle still holds while the RB is stored but not yet folded.
 *
 * <p>Model: two distinct ledger handles. {@code PARENT} is what {@code selectedHandle()} returns
 * between "RB stored" and "RB folded"; {@code EXACT} is the state at the announcing RB, holding the
 * RB's own outputs (its body txs, or for a CertRB the certified parent EB's closure). A closure
 * that spends such an output is valid against {@code EXACT} and reports "input not found" against
 * {@code PARENT}, as in the 129 live refusals.
 */
final class LeiosVoteAnnouncerStateTest {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static final class EmptySettled implements SettledStore {
    @Override
    public UtxoLookup lookup(byte[] txId, long ix) {
      return UtxoLookup.ABSENT;
    }

    @Override
    public void put(byte[] txId, long ix, byte[] value, long slot) {}

    @Override
    public void delete(byte[] txId, long ix, long slot) {}

    @Override
    public UtxoRun flush(long slot) throws IOException {
      return null;
    }

    @Override
    public long highestFlushedSlot() {
      return 0;
    }
  }

  private static final LedgerHandle PARENT = LedgerHandle.base(new EmptySettled());
  private static final LedgerHandle EXACT = LedgerHandle.base(new EmptySettled());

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
   * The check under test: the exact state appears only once {@code folded} is set; {@code
   * announcerLedger()} (the old tip-gated pin) answers the PARENT state. The verdict depends on the
   * handle alone: EXACT is VALID unless {@code closureReallyInvalid}, PARENT is "input not found".
   */
  private static final class ModelCheck implements LeiosVoteClosureCheck {
    volatile boolean folded;
    volatile boolean closureReallyInvalid;
    final AtomicInteger checks = new AtomicInteger();
    final AtomicReference<LedgerHandle> lastHandle = new AtomicReference<>();

    @Override
    public Mode mode() {
      return Mode.ENFORCE;
    }

    @Override
    public LedgerHandle announcerLedger() {
      return PARENT;
    }

    @Override
    public LedgerHandle announcerLedgerAt(long announceSlot, byte[] rbHash) {
      return folded ? EXACT : null;
    }

    @Override
    public Outcome check(long announceSlot, byte[] ebHash, List<byte[]> closure) {
      return check(announceSlot, ebHash, closure, null);
    }

    @Override
    public Outcome check(
        long announceSlot, byte[] ebHash, List<byte[]> closure, LedgerHandle announcerLedger) {
      checks.incrementAndGet();
      lastHandle.set(announcerLedger);
      if (announcerLedger == EXACT && !closureReallyInvalid) {
        return Outcome.VALID_OUTCOME;
      }
      return Outcome.invalid("fails phase-1: input not found in UTxO: ab54#0", "never=1");
    }
  }

  private static final class Recorder implements LeiosVoteAccounting {
    final List<String> missReasons = new CopyOnWriteArrayList<>();

    @Override
    public void onMissClassified(byte[] rbHash, String serviceReason) {
      missReasons.add(serviceReason);
    }
  }

  private static final class Harness {
    final byte[] p0 = pool(0);
    final byte[] p1 = pool(40);
    final LeiosProducerService svc;
    final List<DemoLeiosNotify.Vote> diffused = new CopyOnWriteArrayList<>();
    final Recorder recorder = new Recorder();
    Optional<byte[]> tip = Optional.empty();

    Harness(LeiosVoteClosureCheck check) {
      List<PoolStake> dist = List.of(new PoolStake(p0, 100), new PoolStake(p1, 300));
      svc =
          LeiosProducerService.build(
                  0,
                  LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(dist),
                  LeiosTestStake.operators(List.of(p0)),
                  List.of(p0),
                  PARAMS,
                  new Mempool(new HashMap<>(), null, -1, 1 << 20),
                  new LeiosProducerStore())
              .orElseThrow();
      svc.setSelectedTipSupplier(() -> tip);
      svc.enableDemoWire().setVoteObserver(diffused::addAll);
      svc.setVoteAccounting(recorder);
      svc.setVoteClosureCheck(check);
    }

    void announceWithClosure(byte[] rbHash, long slot) {
      EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
      svc.onRbAnnouncement(rbHash, slot, eb.id());
      svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
      svc.sink().ebFetched(eb, List.of(new byte[48]));
    }
  }

  @Test
  void rbStoredButNotFoldedAtFirstPulseWaitsThenVotesOnTheExactState() {
    // The closure spends an output of the announcing RB's own body.
    ModelCheck check = new ModelCheck();
    Harness h = new Harness(check);
    byte[] rbHash = rb(1);
    h.announceWithClosure(rbHash, 1000);
    h.tip = Optional.of(rbHash); // tip moved (stored); the fold has not run

    h.svc.onVoteTick(1003);
    assertEquals(0, check.checks.get(), "no exact state yet: nothing is checked");
    assertEquals(0, h.diffused.size(), "no vote before the exact state exists");
    h.svc.onVoteTick(1004);
    assertEquals(0, check.checks.get(), "still waiting, still nothing cached");

    check.folded = true; // the fold finished
    h.svc.onVoteTick(1005);
    assertEquals(1, check.checks.get(), "checked once, on the exact state");
    assertSame(EXACT, check.lastHandle.get(), "the exact announcer handle, not the parent");
    assertEquals(1, h.diffused.size(), "VALID against the exact state: the vote is cast");
    String status = h.svc.status();
    assertTrue(status.contains("invalid=0"), status);
    assertTrue(status.contains("notReadyRbs=1"), status);
    assertTrue(status.contains("readyAfterWait=1"), status);
  }

  @Test
  void aSecondAnnouncementKeepsItsOwnWaitStateAndVotes() {
    // The CertRB-specific case (outputs of the certified parent EB) runs through the real sink in
    // MultiForkUtxoSinkTest; this one only pins that wait state is per announcement.
    ModelCheck check = new ModelCheck();
    Harness h = new Harness(check);
    byte[] rbHash = rb(2);
    h.announceWithClosure(rbHash, 2000);
    h.tip = Optional.of(rbHash);
    h.svc.onVoteTick(2003);
    h.svc.onVoteTick(2004);
    assertEquals(0, check.checks.get());
    check.folded = true;
    h.svc.onVoteTick(2005);
    assertEquals(1, h.diffused.size());
    assertSame(EXACT, check.lastHandle.get());
  }

  @Test
  void oneBlockRollbackThenReapplyDoesNotRefuseWhileTheNewBlockIsUnfolded() {
    ModelCheck check = new ModelCheck();
    Harness h = new Harness(check);
    byte[] ancestor = rb(3);
    byte[] reapplied = rb(4);
    h.announceWithClosure(reapplied, 3000);
    h.tip = Optional.of(ancestor); // rolled back: the tip is the ancestor, no announcer
    h.svc.onVoteTick(3003);
    h.tip = Optional.of(reapplied); // re-stored; fold pending, the ledger sits at the ancestor
    h.svc.onVoteTick(3004);
    assertEquals(0, check.checks.get(), "ancestor state is never judged");
    check.folded = true;
    h.svc.onVoteTick(3005);
    assertEquals(1, h.diffused.size());
    assertSame(EXACT, check.lastHandle.get());
  }

  @Test
  void genuinelyInvalidClosureOnTheExactStateIsStillRefused() {
    ModelCheck check = new ModelCheck();
    check.folded = true;
    check.closureReallyInvalid = true;
    Harness h = new Harness(check);
    byte[] rbHash = rb(5);
    h.announceWithClosure(rbHash, 4000);
    h.tip = Optional.of(rbHash);

    h.svc.onVoteTick(4003);
    assertEquals(1, check.checks.get());
    assertSame(EXACT, check.lastHandle.get());
    assertEquals(0, h.diffused.size(), "ENFORCE refuses a genuinely invalid closure");
    h.svc.onVoteTick(4005);
    assertEquals(1, check.checks.get(), "the exact-handle verdict is cached");
    h.svc.onVoteTick(4008);
    assertTrue(h.recorder.missReasons.contains("closure-invalid"), "" + h.recorder.missReasons);
  }

  @Test
  void exactStateNeverArrivingMeansNoVoteAndNoInvalidIsCached() {
    ModelCheck check = new ModelCheck();
    Harness h = new Harness(check);
    byte[] rbHash = rb(6);
    h.announceWithClosure(rbHash, 5000);
    h.tip = Optional.of(rbHash);

    h.svc.onVoteTick(5003);
    h.svc.onVoteTick(5006);
    h.svc.onVoteTick(5008); // the window closed (deadline 5007)
    assertEquals(0, check.checks.get(), "never judged against any other state");
    assertEquals(0, h.diffused.size());
    assertTrue(h.recorder.missReasons.contains("no-announcer-state"), "" + h.recorder.missReasons);
    String status = h.svc.status();
    assertTrue(status.contains("invalid=0"), status);
    assertTrue(status.contains("neverReady=1"), status);
  }

  @Test
  void tipMovedPastBeforeTheAnnouncerFoldedIsChainMovedPastNotNoAnnouncerState() {
    ModelCheck check = new ModelCheck();
    Harness h = new Harness(check);
    byte[] rbHash = rb(8);
    h.announceWithClosure(rbHash, 7000);
    h.tip = Optional.of(rbHash);
    h.svc.onVoteTick(7003); // waits: nothing folded
    h.tip = Optional.of(rb(9)); // the chain moved past the announcer, inside the window
    h.svc.onVoteTick(7005);
    h.svc.onVoteTick(7008);
    assertEquals(0, h.diffused.size());
    assertTrue(
        h.recorder.missReasons.contains("window-missed-tip-moved"), "" + h.recorder.missReasons);
    assertEquals(
        false, h.recorder.missReasons.contains("no-announcer-state"), "" + h.recorder.missReasons);
  }

  @Test
  void aTipMoveAfterTheWindowClosedDoesNotRelabelAStateThatNeverArrived() {
    ModelCheck check = new ModelCheck();
    Harness h = new Harness(check);
    byte[] rbHash = rb(10);
    h.announceWithClosure(rbHash, 8000);
    h.tip = Optional.of(rbHash);
    h.svc.onVoteTick(8003);
    h.svc.onVoteTick(8006); // still the tip through the whole wait
    h.tip = Optional.of(rb(11)); // moves only after the deadline (8007)
    h.svc.onVoteTick(8008);
    assertTrue(h.recorder.missReasons.contains("no-announcer-state"), "" + h.recorder.missReasons);
  }

  @Test
  void nullHandleInEnforceCastsNoVoteAndNeverFallsThroughToTheLiveTip() {
    // A check that can pin nothing (old-style: announcerLedger() is null).
    final AtomicInteger checks = new AtomicInteger();
    LeiosVoteClosureCheck blind =
        new LeiosVoteClosureCheck() {
          @Override
          public Mode mode() {
            return Mode.ENFORCE;
          }

          @Override
          public Outcome check(long announceSlot, byte[] ebHash, List<byte[]> closure) {
            checks.incrementAndGet(); // the live-tip fall-through
            return Outcome.VALID_OUTCOME;
          }
        };
    Harness h = new Harness(blind);
    byte[] rbHash = rb(7);
    h.announceWithClosure(rbHash, 6000);
    h.tip = Optional.of(rbHash);
    h.svc.onVoteTick(6003);
    h.svc.onVoteTick(6005);
    assertEquals(0, checks.get(), "no handle: the live tip is never consulted");
    assertEquals(0, h.diffused.size(), "fail closed: no vote");
  }
}
