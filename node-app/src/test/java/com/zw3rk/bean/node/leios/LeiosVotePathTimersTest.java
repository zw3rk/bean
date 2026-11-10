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
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.VotePathTimers;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The vote-path timers on {@link LeiosProducerService}: off means no line and an unchanged vote;
 * on, an EB driven through fetch, validate and vote yields one line with every field.
 */
final class LeiosVotePathTimersTest {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  @AfterEach
  void uninstall() {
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

  /** A settled backing with no entries: only has to be a non-null announcer snapshot. */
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

  /** A check that applies three "transactions" through the per-tx sink, as the gate does. */
  private static final class SinkCheck implements LeiosVoteClosureCheck {
    private final Mode mode;
    private final Outcome outcome;

    SinkCheck(Mode mode, Outcome outcome) {
      this.mode = mode;
      this.outcome = outcome;
    }

    @Override
    public Mode mode() {
      return mode;
    }

    @Override
    public LedgerHandle announcerLedger() {
      return MARKER_LEDGER;
    }

    @Override
    public Outcome check(long announceSlot, byte[] ebHash, List<byte[]> closure) {
      VotePathTimers t = VotePathTimers.active();
      VotePathTimers.TxSink sink = t == null ? null : t.currentTxSink();
      for (int i = 0; i < 3; i++) {
        try {
          Thread.sleep(2);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        if (sink != null) {
          sink.add((i + 1) * 100_000L); // 100, 200, 300 µs
        }
      }
      return outcome;
    }
  }

  private static final class Harness {
    final byte[] p0 = pool(0);
    final byte[] p1 = pool(40);
    final LeiosProducerService svc;
    final List<DemoLeiosNotify.Vote> diffused = new CopyOnWriteArrayList<>();
    final List<String> lines = new CopyOnWriteArrayList<>();
    Optional<byte[]> tip = Optional.empty();
    byte[] ebHash;

    Harness(boolean timersOn, long windowOpenOffsetMillis) {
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
      long base = System.currentTimeMillis() + windowOpenOffsetMillis;
      svc.setSlotStartMillis(slot -> base + (slot - 1003) * 1000L);
      if (timersOn) {
        svc.setVotePathTimers(new VotePathTimers(lines::add, System::currentTimeMillis, 300_000L));
      }
    }

    void announceWithClosure(byte[] rbHash, long slot) {
      EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
      ebHash = eb.id();
      svc.onRbAnnouncement(rbHash, slot, ebHash);
      svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, ebHash, 0));
      svc.sink().ebFetched(eb, List.of(new byte[48]));
    }
  }

  @Test
  void offEmitsNothingAndStillVotes() {
    Harness h = new Harness(false, 5_000);
    h.svc.setVoteClosureCheck(
        new SinkCheck(LeiosVoteClosureCheck.Mode.ENFORCE, LeiosVoteClosureCheck.Outcome.VALID_OUTCOME));
    byte[] rbHash = rb(1);
    h.announceWithClosure(rbHash, 1000);
    h.tip = Optional.of(rbHash);
    h.svc.onVoteTick(1004);
    assertFalse(h.diffused.isEmpty(), "the vote is cast with the timers off");
    assertTrue(h.lines.isEmpty(), h.lines.toString());
    assertEquals(null, VotePathTimers.active());
  }

  @Test
  void enforceVoteYieldsOneLineWithEveryField() {
    Harness h = new Harness(true, 5_000); // window opens 5 s after the closure is held
    h.svc.setVoteClosureCheck(
        new SinkCheck(LeiosVoteClosureCheck.Mode.ENFORCE, LeiosVoteClosureCheck.Outcome.VALID_OUTCOME));
    byte[] rbHash = rb(2);
    h.announceWithClosure(rbHash, 1000);
    // The fetch side, as pullClosure reports it: one request, then the deposit.
    VotePathTimers t = VotePathTimers.active();
    long start = System.nanoTime();
    t.fetchRequest(h.ebHash, "peer-a:3001", 1, 48, start, true);
    t.fetchHeld(h.ebHash);
    h.tip = Optional.of(rbHash);
    h.svc.onVoteTick(1004);
    assertFalse(h.diffused.isEmpty(), "the vote left");
    assertEquals(1, h.lines.size(), h.lines.toString());
    String line = h.lines.get(0);
    for (String field :
        new String[] {
          "⏱️ vote-path rb=",
          " eb=",
          " txs=1",
          " bytes=48",
          " announce→fetchStart=",
          " fetch=",
          "(reqs=1 peers=1 maxReqMs=",
          " validate=",
          "perTx p50=200 p99=300 max=300µs n=3",
          "cacheHits=0",
          "validateOnPath=yes",
          " readyBeforeWindow=",
          " heldSrc=fetch",
          " sign=",
          " emit=",
          " outcome=voted"
        }) {
      assertTrue(line.contains(field), field + " in: " + line);
    }
    assertFalse(line.contains("n/a (perTx"), line);
    // The closure was held ~5 s before the window opened.
    long ready = Long.parseLong(line.replaceAll(".* readyBeforeWindow=(-?\\d+).*", "$1"));
    assertTrue(ready > 3_000 && ready <= 5_000, line);
    long validate = Long.parseLong(line.replaceAll(".* validate=(\\d+) .*", "$1"));
    assertTrue(validate >= 5, "three 2 ms sleeps: " + line);
  }

  @Test
  void windowLateClosureIsCountedInTheSummary() {
    Harness h = new Harness(true, -2_000); // the window opened 2 s before the closure was held
    h.svc.setVoteClosureCheck(
        new SinkCheck(LeiosVoteClosureCheck.Mode.ENFORCE, LeiosVoteClosureCheck.Outcome.VALID_OUTCOME));
    byte[] rbHash = rb(3);
    h.announceWithClosure(rbHash, 1000);
    h.tip = Optional.of(rbHash);
    h.svc.onVoteTick(1004);
    String line = h.lines.get(0);
    long ready = Long.parseLong(line.replaceAll(".* readyBeforeWindow=(-?\\d+).*", "$1"));
    assertTrue(ready < -1_000, line);
    String summary = VotePathTimers.active().summaryNow();
    assertTrue(summary.contains("windowLate=1"), summary);
    assertTrue(summary.contains("validateShareOfPostWindowPath="), summary);
  }

  @Test
  void enforceRefusalIsReportedAsDeclined() {
    Harness h = new Harness(true, 5_000);
    h.svc.setVoteClosureCheck(
        new SinkCheck(
            LeiosVoteClosureCheck.Mode.ENFORCE, LeiosVoteClosureCheck.Outcome.invalid("bad")));
    byte[] rbHash = rb(4);
    h.announceWithClosure(rbHash, 1000);
    h.tip = Optional.of(rbHash);
    h.svc.onVoteTick(1004);
    assertTrue(h.diffused.isEmpty(), "ENFORCE withholds the vote");
    assertEquals(1, h.lines.size(), h.lines.toString());
    assertTrue(h.lines.get(0).contains("outcome=declined:closure-invalid"), h.lines.get(0));
  }

  /**
   * Regression (darwin-2, 2026-11-03): a window declined as tip-not-announcer never reaches the
   * pulse's closure gate, so {@code closureSeen} never ran and the line said {@code txs=0 bytes=0}
   * for an EB whose closure was fetched and held. The decline now reports the held closure.
   */
  @Test
  void tipNotAnnouncerDeclineReportsTheHeldClosureSize() {
    Harness h = new Harness(true, 5_000);
    byte[] rbHash = rb(6);
    h.announceWithClosure(rbHash, 1000); // one 48-byte tx, held
    h.tip = Optional.of(rb(7)); // the tip never IS the announcer
    h.svc.onVoteTick(1004);
    h.svc.onVoteTick(1009); // window closed: the sweep classifies the miss
    assertTrue(h.diffused.isEmpty(), "no vote without the tip gate");
    assertEquals(1, h.lines.size(), h.lines.toString());
    String line = h.lines.get(0);
    assertTrue(line.contains("outcome=declined:tip-not-announcer"), line);
    assertTrue(line.contains(" txs=1 bytes=48 "), line);
  }

  /** A window declined with no closure held renders its size as unknown, never as 0. */
  @Test
  void noClosureDeclineRendersTheSizeAsUnknown() {
    Harness h = new Harness(true, 5_000);
    byte[] rbHash = rb(8);
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(91), 48)));
    h.svc.onRbAnnouncement(rbHash, 1000, eb.id()); // announced, never fetched
    h.tip = Optional.of(rbHash);
    h.svc.onVoteTick(1004);
    h.svc.onVoteTick(1009);
    assertEquals(1, h.lines.size(), h.lines.toString());
    String line = h.lines.get(0);
    assertTrue(line.contains("outcome=declined:no-closure"), line);
    assertTrue(line.contains(" txs=? bytes=? "), line);
  }

  @Test
  void monitorLineIsCompletedAfterTheWindowWithValidationOffThePath() {
    Harness h = new Harness(true, 5_000);
    h.svc.setVoteClosureCheck(
        new SinkCheck(LeiosVoteClosureCheck.Mode.MONITOR, LeiosVoteClosureCheck.Outcome.VALID_OUTCOME));
    byte[] rbHash = rb(5);
    h.announceWithClosure(rbHash, 1000);
    h.tip = Optional.of(rbHash);
    h.svc.onVoteTick(1004);
    assertFalse(h.diffused.isEmpty());
    assertTrue(h.lines.isEmpty(), "MONITOR validates after the window: " + h.lines);
    try {
      Thread.sleep(400); // the sweep finishes the line well after the vote left
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    h.svc.onVoteTick(1009); // window closed: the sweep runs the monitor check
    h.svc.awaitMonitorChecks(5_000); // ZD81: the check runs on its own worker
    assertEquals(1, h.lines.size(), h.lines.toString());
    // total is announce->emit, not announce->finish: it must not include the 400 ms sweep delay.
    String summary = VotePathTimers.active().summaryNow();
    long total = Long.parseLong(summary.replaceAll(".* total\\(ms\\)=p50:(\\d+)/.*", "$1"));
    assertTrue(total < 300, summary);
    assertTrue(h.lines.get(0).contains("validateOnPath=no(post-vote monitor)"), h.lines.get(0));
    assertTrue(h.lines.get(0).contains("outcome=voted"), h.lines.get(0));
  }
}
