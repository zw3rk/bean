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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * {@link LeiosProducerService} → {@link LeiosVoteAccounting} event forwarding — the vote-ledger
 * taps. Accounting only: these tests pin that the EXISTING vote-path events (announcement intake,
 * a cast, an unknown-RB receipt, the sweep's per-gate classification, the pulse tick, and the
 * pulse stop) each reach the attached accounting observer; the vote gates themselves are pinned
 * by {@link LeiosProducerServiceRespinVoteTest} and must not change.
 */
final class LeiosProducerServiceVoteAccountingTest {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static final HexFormat HEX = HexFormat.of();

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

  /** Records every accounting event as a compact string, in arrival order. */
  private static final class RecordingAccounting implements LeiosVoteAccounting {
    final List<String> events = new CopyOnWriteArrayList<>();

    @Override
    public void onAnnouncement(byte[] rbHash, byte[] ebHash, long announceSlot) {
      events.add("announce:" + HEX.formatHex(rbHash).substring(0, 8) + ":" + announceSlot);
    }

    @Override
    public void onVoteCast(byte[] rbHash, int seat) {
      events.add("cast:" + HEX.formatHex(rbHash).substring(0, 8) + ":" + seat);
    }

    @Override
    public void onUnknownRbVote(byte[] rbHash) {
      events.add("unknown-rb:" + HEX.formatHex(rbHash).substring(0, 8));
    }

    @Override
    public void onMissClassified(byte[] rbHash, String serviceReason) {
      events.add("miss:" + HEX.formatHex(rbHash).substring(0, 8) + ":" + serviceReason);
    }

    @Override
    public void onTallyAtDeadline(byte[] rbHash, double fraction, int signers) {
      events.add("tally:" + HEX.formatHex(rbHash).substring(0, 8) + ":" + signers);
    }

    @Override
    public void onSlot(long now) {
      events.add("slot:" + now);
    }

    @Override
    public void onShutdown() {
      events.add("shutdown");
    }

    boolean has(String prefix) {
      return events.stream().anyMatch(e -> e.startsWith(prefix));
    }
  }

  /** The RespinVoteTest harness + an attached recording accounting observer. */
  private static final class Harness {
    final byte[] p0 = pool(0);
    final byte[] p1 = pool(40);
    final LeiosProducerService svc;
    final RecordingAccounting accounting = new RecordingAccounting();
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
                  new Mempool(new HashMap<>(), null, -1, 1 << 20),
                  new LeiosProducerStore())
              .orElseThrow();
      svc.setSelectedTipSupplier(() -> tip);
      svc.setVoteAccounting(accounting);
    }

    void announceWithClosure(byte[] rbHash, long slot) {
      EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
      svc.onRbAnnouncement(rbHash, slot, eb.id());
      svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
      svc.sink().ebFetched(eb, List.of(new byte[48]));
    }
  }

  @Test
  void announcementCastAndSlotEventsReachTheAccounting() {
    Harness h = new Harness();
    byte[] rbHash = rb(1);
    String rbShort = HEX.formatHex(rbHash).substring(0, 8);
    h.announceWithClosure(rbHash, 1000);
    assertTrue(h.accounting.has("announce:" + rbShort + ":1000"), "" + h.accounting.events);

    h.tip = Optional.of(rbHash);
    h.svc.onVoteTick(1004); // in-window, closure held, tip is the announcer ⇒ the vote is cast
    assertTrue(h.accounting.has("slot:1004"), "the pulse tick drives the ledger's finalization");
    assertTrue(h.accounting.has("cast:" + rbShort + ":"), "" + h.accounting.events);
  }

  @Test
  void duplicateAnnouncementForwardsOnlyOnce() {
    Harness h = new Harness();
    byte[] rbHash = rb(2);
    h.announceWithClosure(rbHash, 1000);
    h.svc.onRbAnnouncement(rbHash, 1000, rb(91)); // re-delivery of the same announcing RB
    assertEquals(
        1,
        h.accounting.events.stream().filter(e -> e.startsWith("announce:")).count(),
        "one accounting intake per announcing RB: " + h.accounting.events);
  }

  @Test
  void unknownRbVoteReceiptReachesTheAccounting() {
    Harness h = new Harness();
    byte[] unannounced = rb(3);
    byte[] sig =
        BlsVote.signDemoVote(
            BlsVote.demoVoteSecretKeyFromPoolId(h.p1), LeiosVoteTally.preimage(unannounced));
    h.svc.onDemoVotes(List.of(new DemoLeiosNotify.Vote(unannounced, 0, sig)));
    assertTrue(
        h.accounting.has("unknown-rb:" + HEX.formatHex(unannounced).substring(0, 8)),
        "" + h.accounting.events);
  }

  @Test
  void sweepClassificationPrecedesTheSameTickSlotEvent() {
    Harness h = new Harness();
    byte[] rbHash = rb(4);
    String rbShort = HEX.formatHex(rbHash).substring(0, 8);
    h.announceWithClosure(rbHash, 1000);
    // Tip never the announcer; the window closes at 1008 — the sweep classifies the fresh miss
    // and its label must land BEFORE the same tick's onSlot (the ledger finalizes there).
    h.svc.onVoteTick(1008);
    int missIdx = h.accounting.events.indexOf("miss:" + rbShort + ":tip-not-announcer");
    int slotIdx = h.accounting.events.indexOf("slot:1008");
    assertTrue(missIdx >= 0, "the sweep's gate label is forwarded: " + h.accounting.events);
    assertTrue(slotIdx > missIdx, "classification precedes finalization: " + h.accounting.events);
  }

  @Test
  void sweepFiresTheTallySnapshotAtDeadlinePassage() {
    // Fix 3: every classified miss carries the rb's network tally at deadline passage, so a
    // NO_CLOSURE ledger row can self-document a network-wide diffusion failure.
    Harness h = new Harness();
    byte[] rbHash = rb(7);
    String rbShort = HEX.formatHex(rbHash).substring(0, 8);
    h.announceWithClosure(rbHash, 3000);
    // Tip never the announcer → the sweep classifies at window close and snapshots the tally.
    h.svc.onVoteTick(3008);
    assertTrue(h.accounting.has("tally:" + rbShort + ":"), "" + h.accounting.events);
  }

  @Test
  void sweepLabelsTipMovedWindowMissAsWindowMissedTipMoved() {
    // Observability-only label refinement: the tip matched in-window (gate passed) but the chain
    // moved past the announcer BEFORE closure+tip ever aligned — the upstream LeiosVoting.hs
    // ChainTipDoesNotAnnounce shape. The sweep's 🌿 window-missed COUNTER is unchanged; only the
    // accounting label distinguishes the spec non-vote from a genuine window miss.
    Harness h = new Harness();
    byte[] rbHash = rb(5);
    String rbShort = HEX.formatHex(rbHash).substring(0, 8);
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(92), 48)));
    h.svc.onRbAnnouncement(rbHash, 2000, eb.id());
    h.tip = Optional.of(rbHash);
    h.svc.onVoteTick(2003); // in-window, tip IS the announcer, closure still missing
    h.svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(2000, eb.id(), 0));
    h.svc.sink().ebFetched(eb, List.of(new byte[48])); // the closure lands ...
    h.tip = Optional.of(rb(6)); // ... but the chain has already moved past the announcer
    h.svc.onVoteTick(2008); // window closed → the sweep classifies
    assertTrue(
        h.accounting.has("miss:" + rbShort + ":window-missed-tip-moved"),
        "" + h.accounting.events);
    assertEquals(1, h.svc.voteSkipWindowMissed(), "the 🌿 counter itself is unchanged");
  }

  @Test
  @Timeout(30)
  void pulseStopFiresTheShutdownEvent() throws Exception {
    Harness h = new Harness();
    h.svc.startVotePulse(() -> 1000, () -> false); // producer already stopped
    for (int i = 0; i < 400 && !h.accounting.has("shutdown"); i++) {
      Thread.sleep(25);
    }
    assertTrue(h.accounting.has("shutdown"), "" + h.accounting.events);
  }
}
