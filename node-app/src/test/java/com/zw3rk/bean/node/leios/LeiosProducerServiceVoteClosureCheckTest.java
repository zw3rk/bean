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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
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
import org.junit.jupiter.api.Test;

/**
 * {@link LeiosVoteClosureCheck} wired into {@link LeiosProducerService}'s vote path, in {@link
 * LeiosVoteClosureCheck.Mode#MONITOR}.
 *
 * <p><b>The property under test, throughout: MONITOR runs strictly AFTER a vote has already
 * left</b> — at the sweep's window-close classification, once per RB — so it can never delay or
 * suppress a vote. If any test here needed to observe the check running BEFORE the cast, MONITOR
 * would be wired wrong. ENFORCE (the owner-gated mode that actually withholds a vote) is exercised
 * separately.
 */
final class LeiosProducerServiceVoteClosureCheckTest {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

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

  private static Mempool emptyMempool() {
    return new Mempool(new HashMap<>(), null, -1, 1 << 20);
  }

  /** A harness: one local pool p0 (stake 100) + a remote p1 (stake 300); votes collected. */
  private static final class Harness {
    final byte[] p0 = pool(0);
    final byte[] p1 = pool(40);
    final LeiosProducerService svc;
    final List<DemoLeiosNotify.Vote> diffused = new CopyOnWriteArrayList<>();
    Optional<byte[]> tip = Optional.empty();

    Harness() {
      List<PoolStake> dist = List.of(new PoolStake(p0, 100), new PoolStake(p1, 300));
      svc =
          LeiosProducerService.build(
                  0,
                  LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(dist),
                  LeiosTestStake.operators(List.of(p0)),
                  List.of(p0),
                  PARAMS,
                  emptyMempool(),
                  new LeiosProducerStore())
              .orElseThrow();
      svc.setSelectedTipSupplier(() -> tip);
      svc.enableDemoWire().setVoteObserver(diffused::addAll);
    }

    /** Announce {@code rbHash} at {@code slot} and hold its EB closure (the sink retention). */
    void announceWithClosure(byte[] rbHash, long slot) {
      EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
      svc.onRbAnnouncement(rbHash, slot, eb.id());
      svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
      svc.sink().ebFetched(eb, List.of(new byte[48]));
    }
  }

  /**
   * A settled backing with no entries. The marker handle only has to be non-null so capture stores
   * it; the fixed check never reads it.
   */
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

  private static final LedgerHandle MARKER_LEDGER = LedgerHandle.base(new EmptySettled());

  /**
   * A closure check whose outcome and mode are fixed by the test; every call is counted. By default
   * it offers {@link #MARKER_LEDGER}, so a MONITOR sweep still has an announcer snapshot and runs
   * the check. {@code captureLedger=false} is the missed-capture case.
   */
  private static final class FixedCheck implements LeiosVoteClosureCheck {
    private final Mode mode;
    private final Outcome outcome;
    private final boolean captureLedger;
    final AtomicInteger calls = new AtomicInteger();

    FixedCheck(Mode mode, Outcome outcome) {
      this(mode, outcome, true);
    }

    FixedCheck(Mode mode, Outcome outcome, boolean captureLedger) {
      this.mode = mode;
      this.outcome = outcome;
      this.captureLedger = captureLedger;
    }

    @Override
    public Mode mode() {
      return mode;
    }

    @Override
    public LedgerHandle announcerLedger() {
      return captureLedger ? MARKER_LEDGER : null;
    }

    @Override
    public Outcome check(long announceSlot, byte[] ebHash, List<byte[]> closure) {
      calls.incrementAndGet();
      return outcome;
    }
  }

  /** Records closure-check reasons, so the not-judged path is observable without the log. */
  private static final class ReasonAccounting implements LeiosVoteAccounting {
    final List<LeiosVoteClosureCheck.Status> statuses = new CopyOnWriteArrayList<>();
    final List<String> reasons = new CopyOnWriteArrayList<>();

    @Override
    public void onClosureCheck(
        byte[] rbHash,
        LeiosVoteClosureCheck.Status status,
        boolean enforced,
        String reason,
        long micros) {
      statuses.add(status);
      reasons.add(reason);
    }
  }

  @Test
  void monitorInvalidStillCastsTheVoteAndHasNotRunAtCastTime() {
    Harness h = new Harness();
    FixedCheck check =
        new FixedCheck(
            LeiosVoteClosureCheck.Mode.MONITOR, LeiosVoteClosureCheck.Outcome.invalid("boom"));
    h.svc.setVoteClosureCheck(check);
    byte[] rbHash = rb(1);
    h.announceWithClosure(rbHash, 1000);
    h.tip = Optional.of(rbHash);

    h.svc.onForgeTick(1003); // inside the window — casts

    assertEquals(
        1, h.diffused.size(), "MONITOR never withholds a vote, even for an INVALID outcome");
    assertEquals(
        0,
        check.calls.get(),
        "MONITOR checks AFTER the vote has already left, at window close — never at cast time");
    assertTrue(
        h.svc.status().contains("checked=0"), "nothing has been checked yet: " + h.svc.status());
  }

  @Test
  void theCheckRunsExactlyOnceAtWindowCloseAndRecordsTheOutcome() {
    Harness h = new Harness();
    FixedCheck check =
        new FixedCheck(
            LeiosVoteClosureCheck.Mode.MONITOR,
            LeiosVoteClosureCheck.Outcome.invalid("bad-witness"));
    h.svc.setVoteClosureCheck(check);
    byte[] rbHash = rb(2);
    h.announceWithClosure(rbHash, 2000);
    h.tip = Optional.of(rbHash);

    h.svc.onVoteTick(2003); // casts
    assertEquals(0, check.calls.get(), "not yet at cast time");
    h.svc.onVoteTick(2008); // announce+7=2007 is the deadline; 2008 closes the window
    h.svc.awaitMonitorChecks(5_000); // ZD81: the check runs on its own worker
    assertEquals(1, check.calls.get(), "the sweep runs the check once the window has closed");
    h.svc.onVoteTick(2009); // a further tick after close must never re-run it
    h.svc.awaitMonitorChecks(5_000);
    assertEquals(1, check.calls.get(), "the check runs at most once per RB");

    String status = h.svc.status();
    assertTrue(status.contains("vote-validate: mode=MONITOR"), status);
    assertTrue(status.contains("checked=1"), status);
    assertTrue(status.contains("invalid=1"), status);
    assertTrue(status.contains("unavailable=0"), status);
  }

  @Test
  void unvotedWindowsAreNeverChecked() {
    Harness h = new Harness();
    FixedCheck check =
        new FixedCheck(
            LeiosVoteClosureCheck.Mode.MONITOR, LeiosVoteClosureCheck.Outcome.VALID_OUTCOME);
    h.svc.setVoteClosureCheck(check);
    byte[] rbHash = rb(3);
    // Announce but never satisfy the closure gate — the vote is never cast.
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(96), 48)));
    h.svc.onRbAnnouncement(rbHash, 3000, eb.id());
    h.tip = Optional.of(rbHash);

    h.svc.onVoteTick(3003);
    h.svc.onVoteTick(3008); // window closed, never voted

    h.svc.awaitMonitorChecks(5_000);
    assertEquals(0, check.calls.get(), "a window nobody voted in is never checked");
    assertTrue(h.svc.status().contains("checked=0"), h.svc.status());
  }

  @Test
  void noCheckWiredIsByteIdenticalVoting() {
    Harness h = new Harness();
    byte[] rbHash = rb(4);
    h.announceWithClosure(rbHash, 4000);
    h.tip = Optional.of(rbHash);

    h.svc.onForgeTick(4003);
    h.svc.onVoteTick(4008);

    assertEquals(1, h.diffused.size(), "unwired: voting is entirely unaffected");
    assertFalse(
        h.svc.status().contains("vote-validate:"),
        "unwired: no vote-validate fragment on the status line at all: " + h.svc.status());
  }

  @Test
  void theStatusLineCarriesTheVoteValidateBlockOnlyWhenWired() {
    Harness h = new Harness();
    assertFalse(h.svc.status().contains("vote-validate:"), h.svc.status());

    FixedCheck check =
        new FixedCheck(
            LeiosVoteClosureCheck.Mode.MONITOR, LeiosVoteClosureCheck.Outcome.invalid("x"));
    h.svc.setVoteClosureCheck(check);
    byte[] rbHash = rb(5);
    h.announceWithClosure(rbHash, 5000);
    h.tip = Optional.of(rbHash);
    h.svc.onVoteTick(5003);
    h.svc.onVoteTick(5008);
    h.svc.awaitMonitorChecks(5_000); // ZD81: the check runs on its own worker

    String status = h.svc.status();
    assertTrue(status.contains("vote-validate: mode=MONITOR"), status);
    assertTrue(status.contains("checked=1"), status);
    assertTrue(status.contains("invalid=1"), status);
    assertTrue(status.contains("unavailable=0"), status);
    assertTrue(status.contains("avg-ms="), status);
  }

  /** Records every {@code onMissClassified} reason, so ENFORCE's sweep label is checkable. */
  private static final class RecordingAccounting implements LeiosVoteAccounting {
    final List<String> missReasons = new CopyOnWriteArrayList<>();

    @Override
    public void onMissClassified(byte[] rbHash, String serviceReason) {
      missReasons.add(serviceReason);
    }
  }

  // ---- ENFORCE: the mode that actually withholds a vote ----------------------

  @Test
  void enforceInvalidCastsNoVoteChecksOnceAndSweepClassifiesClosureInvalid() {
    Harness h = new Harness();
    RecordingAccounting recorder = new RecordingAccounting();
    h.svc.setVoteAccounting(recorder);
    FixedCheck check =
        new FixedCheck(
            LeiosVoteClosureCheck.Mode.ENFORCE,
            LeiosVoteClosureCheck.Outcome.invalid("bad-witness"));
    h.svc.setVoteClosureCheck(check);
    byte[] rbHash = rb(6);
    h.announceWithClosure(rbHash, 6000);
    h.tip = Optional.of(rbHash);

    h.svc.onVoteTick(6003); // inside the window — ENFORCE refuses before the seat gate
    assertEquals(0, h.diffused.size(), "ENFORCE withholds the vote on an INVALID outcome");
    assertEquals(1, check.calls.get(), "checked exactly once");

    h.svc.onVoteTick(6005); // re-tick inside the window must not re-check or vote
    assertEquals(0, h.diffused.size());
    assertEquals(1, check.calls.get(), "cached — never re-run");

    h.svc.onVoteTick(6008); // the window closes (deadline = 6007)
    assertEquals(0, h.diffused.size(), "still no vote after the window closed");
    assertTrue(
        recorder.missReasons.contains("closure-invalid"),
        "the sweep must name the real gate: " + recorder.missReasons);
  }

  @Test
  void enforceValidVotesNormally() {
    Harness h = new Harness();
    FixedCheck check =
        new FixedCheck(
            LeiosVoteClosureCheck.Mode.ENFORCE, LeiosVoteClosureCheck.Outcome.VALID_OUTCOME);
    h.svc.setVoteClosureCheck(check);
    byte[] rbHash = rb(7);
    h.announceWithClosure(rbHash, 7000);
    h.tip = Optional.of(rbHash);

    h.svc.onForgeTick(7003);
    assertEquals(1, h.diffused.size(), "ENFORCE + VALID casts the vote normally");
    assertEquals(1, check.calls.get());
  }

  @Test
  void enforceUnavailableFailsClosed() {
    Harness h = new Harness();
    FixedCheck check =
        new FixedCheck(
            LeiosVoteClosureCheck.Mode.ENFORCE,
            LeiosVoteClosureCheck.Outcome.unavailable("no bytes"));
    h.svc.setVoteClosureCheck(check);
    byte[] rbHash = rb(8);
    h.announceWithClosure(rbHash, 8000);
    h.tip = Optional.of(rbHash);

    h.svc.onForgeTick(8003);
    assertEquals(0, h.diffused.size(), "ENFORCE + UNAVAILABLE fails closed — no vote");
    assertEquals(1, check.calls.get());
  }

  // ---- the INVALID warning's forensic field ---------------------------------
  //
  // 27/27 live refusals read "input not found in UTxO: <txid>#0", which does not say whether bean
  // already spent that input (our false-reject) or has no record of it (a genuinely bad EB). Gate B
  // measures that (MissingInputStates) and the producer prints it as ONE bracketed field, so the
  // operator can count the two populations with a grep instead of reading prose.

  @Test
  void theInvalidWarningCarriesTheMissingInputStateSummary() {
    assertEquals(
        " states=[entry=17/2400 missing=1 checked=1 spent=1 never=0 live=0]",
        LeiosProducerService.statesFragment(
            LeiosVoteClosureCheck.Outcome.invalid(
                "certified EB abc123 (announce slot 42) carries a tx that fails phase-1: input not"
                    + " found in UTxO: ff00#0",
                "entry=17/2400 missing=1 checked=1 spent=1 never=0 live=0")));
  }

  @Test
  void aNotJudgedOutcomeDoesNotSayWouldRefuse() {
    LeiosVoteClosureCheck.Outcome notJudged =
        LeiosVoteClosureCheck.Outcome.unavailable("not judged: announcer ledger not captured");
    assertEquals("NOT JUDGED", LeiosProducerService.closureCheckVerb(false, notJudged));
    assertEquals("REFUSED", LeiosProducerService.closureCheckVerb(true, notJudged));
    assertEquals(
        "WOULD REFUSE",
        LeiosProducerService.closureCheckVerb(
            false, LeiosVoteClosureCheck.Outcome.unavailable("closure not held at check time")));
    assertEquals(
        "WOULD REFUSE",
        LeiosProducerService.closureCheckVerb(
            false, LeiosVoteClosureCheck.Outcome.invalid("boom")));
  }

  @Test
  void monitorWithoutACapturedAnnouncerLedgerIsNotJudged() {
    Harness h = new Harness();
    ReasonAccounting accounting = new ReasonAccounting();
    h.svc.setVoteAccounting(accounting);
    FixedCheck check =
        new FixedCheck(
            LeiosVoteClosureCheck.Mode.MONITOR,
            LeiosVoteClosureCheck.Outcome.invalid("must-not-run"),
            false);
    h.svc.setVoteClosureCheck(check);
    byte[] rbHash = rb(9);
    h.announceWithClosure(rbHash, 2000);
    h.tip = Optional.of(rbHash);

    h.svc.onVoteTick(2003); // in window: the vote leaves; capture finds no ledger
    assertEquals(1, h.diffused.size(), "MONITOR still casts when no announcer ledger was captured");
    assertEquals(0, check.calls.get(), "the check has not run at cast time");
    assertNull(h.svc.contextFor(rbHash).voteLedger);

    h.svc.onVoteTick(2008); // window closed; the sweep must not fall back to the moved tip
    h.svc.awaitMonitorChecks(5_000);
    assertEquals(0, check.calls.get(), "a missing announcer ledger is not judged");
    String status = h.svc.status();
    assertTrue(status.contains("checked=1"), status);
    assertTrue(status.contains("invalid=0"), status);
    assertTrue(status.contains("unavailable=1"), status);
    assertEquals(List.of(LeiosVoteClosureCheck.Status.UNAVAILABLE), accounting.statuses);
    assertEquals(1, accounting.reasons.size());
    assertTrue(accounting.reasons.get(0).startsWith("not judged"), accounting.reasons.get(0));
  }

  @Test
  void enforceWithoutAnAnnouncerLedgerFailsClosedAndNeverFallsThroughToTheLiveTip() {
    Harness h = new Harness();
    FixedCheck check =
        new FixedCheck(
            LeiosVoteClosureCheck.Mode.ENFORCE, LeiosVoteClosureCheck.Outcome.VALID_OUTCOME, false);
    h.svc.setVoteClosureCheck(check);
    byte[] rbHash = rb(10);
    h.announceWithClosure(rbHash, 2000);
    h.tip = Optional.of(rbHash);

    h.svc.onVoteTick(2003);
    assertEquals(0, check.calls.get(), "no exact announcer state: the check is not run");
    assertEquals(0, h.diffused.size(), "ENFORCE without the announcer state casts no vote");
    assertTrue(h.svc.status().contains("invalid=0"), h.svc.status());
  }

  @Test
  void announcerLedgerIsReleasedWhenTheContextIsPruned() {
    Harness h = new Harness();
    FixedCheck check =
        new FixedCheck(
            LeiosVoteClosureCheck.Mode.MONITOR, LeiosVoteClosureCheck.Outcome.VALID_OUTCOME);
    h.svc.setVoteClosureCheck(check);
    byte[] rbHash = rb(11);
    h.announceWithClosure(rbHash, 2000);
    h.tip = Optional.of(rbHash);

    h.svc.onVoteTick(2003);
    LeiosProducerService.RbContext ctx = h.svc.contextFor(rbHash);
    assertNotNull(ctx);
    assertNotNull(ctx.voteLedger, "the in-window tick captured the announcer ledger");

    // Retention is announceSlot + 600, dropped only once now is strictly past that.
    h.svc.onVoteTick(2600);
    assertNotNull(h.svc.contextFor(rbHash), "the context is still held at announce+600");
    assertNotNull(ctx.voteLedger);

    h.svc.onVoteTick(2601);
    assertNull(h.svc.contextFor(rbHash), "prune drops the context past announce+600");
    assertNull(ctx.voteLedger, "prune releases the announcer handle with the context");
  }

  @Test
  void anOutcomeThatMeasuredNothingAddsNoFieldAtAll() {
    assertEquals(
        "",
        LeiosProducerService.statesFragment(LeiosVoteClosureCheck.Outcome.invalid("boom")),
        "an unmeasured refusal must not print an empty states=[] field");
    assertEquals(
        "",
        LeiosProducerService.statesFragment(LeiosVoteClosureCheck.Outcome.unavailable("no bytes")));
    assertEquals(
        "", LeiosProducerService.statesFragment(LeiosVoteClosureCheck.Outcome.VALID_OUTCOME));
  }

  // AD49 (+) a monotone pulse advances the fallback clock; (-/regression) a delayed concurrent
  // tick with an older slot never regresses it.
  @Test
  void ad49VotePulseClockNeverRegresses() {
    Harness h = new Harness();
    h.svc.onVoteTick(7000);
    assertEquals(7000, h.svc.lastVotePulseSlotForTest());
    h.svc.onVoteTick(7005);
    assertEquals(7005, h.svc.lastVotePulseSlotForTest(), "monotone case advances");
    h.svc.onVoteTick(7002); // a delayed tick
    assertEquals(7005, h.svc.lastVotePulseSlotForTest(), "an out-of-order tick must not regress");
  }
}
