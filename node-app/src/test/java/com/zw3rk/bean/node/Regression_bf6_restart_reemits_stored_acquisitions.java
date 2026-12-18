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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.node.leios.EbTxClosureCheck;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import com.zw3rk.bean.node.leios.LeiosRestartReemit;
import com.zw3rk.bean.node.leios.LeiosTestStake;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * BF-6 / LEIOS-W51 N7: a restart inside an open vote window must not forfeit the vote round.
 *
 * <p>Before the fix a restarted producer abstained, like upstream ({@code Decision.hs:448-488}):
 * its voting context is registered only from an adopted header or block (the boot replay uses the
 * pre-observer sink, the follow re-intersects at the stored tip), and its vote gate looks only at
 * in-memory closures, never the durable {@code EbTxStore}. {@link
 * #victimWithoutReemissionAbstainsAsBeforeTheFix} pins that pre-fix behaviour: a restarted service
 * with no re-emission source is exactly the pre-fix service. With the source installed (the BF-6
 * boot wiring) the stored acquisition is re-emitted on the first vote tick and every live gate
 * decides.
 *
 * <p>The pre-restart session runs the real persist path ({@link
 * LeiosBootWiring#wireEbTxObservers}): a live demo-wire acquisition writes the closure to the
 * durable store, which the restarted session reopens from disk.
 */
final class Regression_bf6_restart_reemits_stored_acquisitions {

  // lHdr=2 ⇒ the vote window opens at announce+6; lVote=20 ⇒ it closes at announce+26.
  private static final LeiosParams PARAMS =
      new LeiosParams(2, 20, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  private static final long ANNOUNCE = 100;
  private static final long WINDOW_OPEN = ANNOUNCE + 6;
  private static final long DEADLINE = ANNOUNCE + 26;

  private static final List<byte[]> BODIES =
      List.of(new byte[] {(byte) 0x82, 0x01, 0x02}, new byte[] {0x43, 0x0a, 0x0b, 0x0c});
  private static final byte[] EB = EbTxClosureCheck.ebHashOf(BODIES);
  private static final DemoPoint POINT = new DemoPoint(ANNOUNCE, EB);

  @TempDir Path dir;

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  /** A producer holding the only committee seat. */
  private static LeiosProducerService voter() {
    byte[] pool = filled(28, 0x61);
    return LeiosProducerService.build(
            0,
            LeiosTestStake.DEVNET_EPOCHS,
            LeiosTestStake.keyed(List.of(new PoolStake(pool, 100))),
            LeiosTestStake.operators(List.of(pool)),
            List.of(pool),
            PARAMS,
            new Mempool(new HashMap<>(), null, -1, 1 << 20),
            new LeiosProducerStore())
        .orElseThrow();
  }

  /** The local chain: a plain block at slot 10, then the RB at ANNOUNCE announcing EB (the tip). */
  private record Chain(ChainDb db, byte[] rbHash) {}

  private Chain chain() {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1);
    byte[] prev = filled(32, 0);
    long[] slots = {10, ANNOUNCE};
    byte[] rb = null;
    for (int i = 0; i < slots.length; i++) {
      byte[] announce = i == 1 ? SyntheticLeiosBlocks.announcement(EB, 7) : null;
      SyntheticLeiosBlocks.Built b =
          SyntheticLeiosBlocks.v2Block(i, slots[i], prev, announce, false, null, List.of());
      db.addBlock(
          new ChainDb.Block(
              i, slots[i], b.headerHash(), prev, new byte[] {(byte) 0x80}, b.block()));
      prev = b.headerHash();
      rb = b.headerHash();
    }
    return new Chain(db, rb);
  }

  private EbTxStore openStore() {
    EbTxStore store = new EbTxStore(dir.resolve("eb-txs"));
    EbTxClosureCheck.attach(store); // as StorageStage does (default MONITOR)
    return store;
  }

  private static int votesCast(LeiosProducerService svc) {
    String status = svc.status();
    int at = status.indexOf("votes cast=");
    assertTrue(at >= 0, status);
    int from = at + "votes cast=".length();
    int to = from;
    while (to < status.length() && Character.isDigit(status.charAt(to))) {
      to++;
    }
    return Integer.parseInt(status.substring(from, to));
  }

  /**
   * The pre-restart session: the RB is adopted (voting context), the closure arrives live on the
   * demo wire before the window opens and is persisted by the real observer wiring, then the
   * process dies at {@code crashAt} — before casting.
   */
  private void preRestartSession(Chain chain, long crashAt) {
    try (EbTxStore store = openStore()) {
      LeiosProducerService svc = voter();
      LeiosRelayStore demo = svc.enableDemoWire();
      LeiosBootWiring.wireEbTxObservers(store, null, demo, svc);
      svc.setSelectedTipSupplier(() -> chain.db().tip().map(ImmutableDb.StoredBlock::hash));
      svc.onRbAnnouncement(chain.rbHash(), ANNOUNCE, EB);
      demo.putTxs(POINT, BODIES);
      svc.onVoteTick(crashAt);
      assertEquals(0, votesCast(svc), "the window is not open yet at the crash");
      assertTrue(store.contains(ANNOUNCE, EB), "the live acquisition was persisted");
    }
  }

  /** The restarted session: fresh in-memory state over the same chain and the reopened store. */
  private LeiosProducerService restarted(Chain chain, EbTxStore store, boolean reemit) {
    LeiosProducerService svc = voter();
    svc.enableDemoWire();
    svc.setSelectedTipSupplier(() -> chain.db().tip().map(ImmutableDb.StoredBlock::hash));
    if (reemit) {
      svc.setStoredAcquisitionSource(new LeiosStoredAcquisitions(chain.db(), store));
    }
    return svc;
  }

  @Test
  void controlWithoutRestartVotes() {
    Chain chain = chain();
    try (EbTxStore store = openStore()) {
      LeiosProducerService svc = voter();
      LeiosRelayStore demo = svc.enableDemoWire();
      LeiosBootWiring.wireEbTxObservers(store, null, demo, svc);
      svc.setSelectedTipSupplier(() -> chain.db().tip().map(ImmutableDb.StoredBlock::hash));
      svc.onRbAnnouncement(chain.rbHash(), ANNOUNCE, EB);
      demo.putTxs(POINT, BODIES);
      svc.onVoteTick(WINDOW_OPEN);
      assertEquals(1, votesCast(svc), "the unrestarted voter votes: " + svc.status());
    } finally {
      chain.db().close();
    }
  }

  @Test
  void victimWithoutReemissionAbstainsAsBeforeTheFix() {
    Chain chain = chain();
    try {
      preRestartSession(chain, ANNOUNCE + 3);
      try (EbTxStore store = openStore()) {
        LeiosProducerService svc = restarted(chain, store, false);
        svc.onVoteTick(ANNOUNCE + 10);
        svc.onVoteTick(ANNOUNCE + 20);
        assertEquals(0, svc.rbAnnouncementsObserved(), "no voting context after the restart");
        assertEquals(0, votesCast(svc), "pre-fix: the restart forfeits the round");
      }
    } finally {
      chain.db().close();
    }
  }

  @Test
  void victimRestartedInsideTheWindowVotes() {
    Chain chain = chain();
    try {
      preRestartSession(chain, ANNOUNCE + 3);
      try (EbTxStore store = openStore()) {
        LeiosProducerService svc = restarted(chain, store, true);
        svc.onVoteTick(ANNOUNCE + 10);
        LeiosRestartReemit reemit = svc.restartReemit();
        assertEquals(1, reemit.reemitted(), reemit.status());
        assertEquals(0, reemit.alreadyHeld(), reemit.status());
        assertEquals(1, svc.rbAnnouncementsObserved(), "the voting context is re-created");
        assertEquals(1, votesCast(svc), "the restarted voter votes: " + svc.status());
      }
    } finally {
      chain.db().close();
    }
  }

  @Test
  void restartBeforeTheWindowOpensVotesWhenItOpens() {
    Chain chain = chain();
    try {
      preRestartSession(chain, ANNOUNCE + 2);
      try (EbTxStore store = openStore()) {
        LeiosProducerService svc = restarted(chain, store, true);
        svc.onVoteTick(ANNOUNCE + 4);
        assertEquals(1, svc.restartReemit().reemitted());
        assertEquals(0, votesCast(svc), "the window opens at announce+6");
        svc.onVoteTick(WINDOW_OPEN);
        assertEquals(1, votesCast(svc), svc.status());
      }
    } finally {
      chain.db().close();
    }
  }

  @Test
  void restartAfterTheWindowClosedProducesNoVote() {
    Chain chain = chain();
    try {
      preRestartSession(chain, ANNOUNCE + 3);
      try (EbTxStore store = openStore()) {
        LeiosProducerService svc = restarted(chain, store, true);
        svc.onVoteTick(DEADLINE + 1);
        svc.onVoteTick(DEADLINE + 2);
        assertTrue(svc.restartReemit().ran());
        assertEquals(0, svc.restartReemit().reemitted(), svc.restartReemit().status());
        assertEquals(0, svc.rbAnnouncementsObserved(), "a closed window is never re-opened");
        assertEquals(0, votesCast(svc));
      }
    } finally {
      chain.db().close();
    }
  }

  @Test
  void aClosedWindowCandidateIsRefusedEvenIfTheSourceYieldsIt() {
    Chain chain = chain();
    try {
      LeiosProducerService svc = voter();
      svc.enableDemoWire();
      svc.setSelectedTipSupplier(() -> chain.db().tip().map(ImmutableDb.StoredBlock::hash));
      svc.setStoredAcquisitionSource(
          stillOpen ->
              List.of(
                  new LeiosRestartReemit.StoredAcquisition(chain.rbHash(), ANNOUNCE, EB, BODIES)));
      svc.onVoteTick(DEADLINE + 1);
      assertEquals(1, svc.restartReemit().windowClosed(), svc.restartReemit().status());
      assertEquals(0, svc.restartReemit().reemitted());
      assertEquals(0, votesCast(svc));
    } finally {
      chain.db().close();
    }
  }

  @Test
  void aTamperedStoredClosureIsNeverVoted() {
    Chain chain = chain();
    try {
      List<byte[]> tampered = List.of(new byte[] {(byte) 0x83, 0x01, 0x02}, BODIES.get(1));
      try (EbTxStore store = openStore()) {
        store.put(ANNOUNCE, EB, tampered); // local corruption under the EB's key
      }
      long mismatchesBefore = EbTxClosureCheck.mismatches();
      try (EbTxStore store = openStore()) {
        LeiosProducerService svc = restarted(chain, store, true);
        svc.onVoteTick(ANNOUNCE + 10);
        svc.onVoteTick(ANNOUNCE + 11);
        assertEquals(1, svc.restartReemit().rehashRefused(), svc.restartReemit().status());
        assertEquals(0, svc.restartReemit().reemitted());
        assertTrue(EbTxClosureCheck.mismatches() > mismatchesBefore, "the store counted it too");
        assertEquals(0, votesCast(svc), "no vote on a closure that fails the re-hash");
      }
    } finally {
      chain.db().close();
    }
  }

  @Test
  void reemissionNeverCastsASecondVoteForTheSameSeat() {
    Chain chain = chain();
    try {
      preRestartSession(chain, ANNOUNCE + 3);
      try (EbTxStore store = openStore()) {
        LeiosProducerService svc = restarted(chain, store, true);
        svc.onVoteTick(ANNOUNCE + 10);
        svc.onVoteTick(ANNOUNCE + 11);
        // A live re-delivery of the same RB and closure after the re-emission.
        svc.onRbAnnouncement(chain.rbHash(), ANNOUNCE, EB);
        svc.enableDemoWire().putTxs(POINT, BODIES);
        svc.onVoteTick(ANNOUNCE + 12);
        // A second source install re-runs the scan: the closure is held, the context exists.
        svc.setStoredAcquisitionSource(new LeiosStoredAcquisitions(chain.db(), store));
        svc.onVoteTick(ANNOUNCE + 13);
        svc.onVoteTick(ANNOUNCE + 14);
        assertEquals(1, svc.restartReemit().alreadyHeld(), svc.restartReemit().status());
        assertEquals(1, svc.rbAnnouncementsObserved(), "one context per RB");
        assertEquals(1, votesCast(svc), "one vote per (RB, seat): " + svc.status());
      }
    } finally {
      chain.db().close();
    }
  }

  @Test
  void theOptOutPropertyIsTheOnlyWayOff() {
    assertTrue(LeiosRestartReemit.enabled(null), "default on");
    assertTrue(LeiosRestartReemit.enabled("true"));
    assertTrue(LeiosRestartReemit.enabled(""));
    assertEquals(false, LeiosRestartReemit.enabled("false"));
    assertEquals(false, LeiosRestartReemit.enabled(" FALSE "));
  }
}
