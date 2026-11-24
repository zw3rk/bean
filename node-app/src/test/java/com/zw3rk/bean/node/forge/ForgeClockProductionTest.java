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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.ForgeTrace;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.LocliForgeCapture;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The forge clock through {@link ProducerService#produceAllForLocalSlot} and {@link
 * ProducerService#produceScheduledForLocalSlot}. Those methods stop after the first successful
 * forge. {@code ForgedBlock} is already in the file when they return; {@code onForged} has not run.
 */
final class ForgeClockProductionTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final long SLOT = 100;
  private static final byte[] NONCE = bytes(4, 32);
  private static final Clock CLOCK = Clock.fixed(Instant.parse("2022-10-25T00:00:00Z"), ZoneOffset.UTC);

  private static final List<String> WINNER =
      List.of(
          "Forge.Loop.StartLeadershipCheck",
          "Forge.Loop.LedgerState",
          "Forge.Loop.LedgerView",
          "Forge.Loop.NodeIsLeader",
          "Forge.Loop.ForgedBlock",
          "Forge.Loop.AdoptedBlock");

  @Test
  void localSlotSuppressesTheLaterPoolAfterTheFirstForge(@TempDir Path dir) throws IOException {
    LocliForgeCapture capture = new LocliForgeCapture();
    capture.install();
    try {
      List<String> events = new ArrayList<>();
      AtomicInteger onForged = new AtomicInteger();
      Built early = pool(dir.resolve("a"), "A", 1, false, events, onForged);
      Built winner = pool(dir.resolve("b"), "B", 5, true, events, onForged);
      Built later = pool(dir.resolve("c"), "C", 9, true, events, onForged);

      List<ProducerService.PoolForge> outcomes =
          ProducerService.produceAllForLocalSlot(
              List.of(early.producer, winner.producer, later.producer), CLOCK, () -> true);

      assertEquals(BlockProducer.OutcomeReason.NOT_LED, outcomes.get(0).reason());
      assertEquals(BlockProducer.OutcomeReason.FORGED, outcomes.get(1).reason());
      assertEquals(BlockProducer.OutcomeReason.LOCAL_SLOT_SUPPRESSED, outcomes.get(2).reason());
      assertEquals(SLOT, early.loop.lastDecision().slot());
      assertEquals(SLOT, winner.loop.lastDecision().slot());
      assertEquals(-1L, later.loop.lastDecision().slot(), "the suppressed pool never entered forge");
      assertEquals(
          List.of(
              "A StartLeadershipCheck",
              "A NodeNotLeader",
              "B StartLeadershipCheck",
              "B NodeIsLeader",
              "B ForgedBlock",
              "B AdoptedBlock"),
          events);
      assertEquals(0, onForged.get(), "produceAllForLocalSlot does not call onForged");
      String text = capture.text();
      List<String> names = LocliForgeCapture.namespaces(text);
      assertEquals(
          List.of(
              "Forge.Loop.StartLeadershipCheck",
              "Forge.Loop.LedgerState",
              "Forge.Loop.LedgerView",
              "Forge.Loop.NodeNotLeader",
              "Forge.Loop.StartLeadershipCheck",
              "Forge.Loop.LedgerState",
              "Forge.Loop.LedgerView",
              "Forge.Loop.NodeIsLeader",
              "Forge.Loop.ForgedBlock",
              "Forge.Loop.AdoptedBlock"),
          names);
      int forgedAt = names.indexOf("Forge.Loop.ForgedBlock");
      assertTrue(forgedAt > 0, "ForgedBlock is in the file when produceAllForLocalSlot returns");
      assertTrue(
          names.lastIndexOf("Forge.Loop.StartLeadershipCheck") < forgedAt,
          "every leadership check is from a pool consulted before the winning forge");
      assertTrue(text.contains("Forge.Loop.ForgedBlock"));
      assertNoUnwiredStages(text);
    } finally {
      capture.uninstall();
    }
  }

  @Test
  void scheduledLocalSlotForgesOnlyTheFirstElectedPool(@TempDir Path dir) throws IOException {
    LocliForgeCapture capture = new LocliForgeCapture();
    capture.install();
    try {
      List<String> events = new ArrayList<>();
      AtomicInteger onForged = new AtomicInteger();
      Built first = pool(dir.resolve("a"), "A", 1, true, events, onForged);
      Built unelected = pool(dir.resolve("b"), "B", 5, true, events, onForged);
      Built later = pool(dir.resolve("c"), "C", 9, true, events, onForged);

      List<ProducerService.PoolForge> outcomes =
          ProducerService.produceScheduledForLocalSlot(
              List.of(first.producer, unelected.producer, later.producer),
              new int[] {0, 2},
              CLOCK,
              () -> true);

      assertEquals(BlockProducer.OutcomeReason.FORGED, outcomes.get(0).reason());
      assertEquals(BlockProducer.OutcomeReason.NOT_LED, outcomes.get(1).reason());
      assertEquals(BlockProducer.OutcomeReason.LOCAL_SLOT_SUPPRESSED, outcomes.get(2).reason());
      assertEquals(SLOT, first.loop.lastDecision().slot());
      assertEquals(-1L, unelected.loop.lastDecision().slot());
      assertEquals(-1L, later.loop.lastDecision().slot());
      assertEquals(
          List.of(
              "A StartLeadershipCheck", "A NodeIsLeader", "A ForgedBlock", "A AdoptedBlock"),
          events);
      assertEquals(0, onForged.get());
      String text = capture.text();
      List<String> names = LocliForgeCapture.namespaces(text);
      assertEquals(WINNER, names);
      assertEquals(1, count(names, "Forge.Loop.StartLeadershipCheck"));
      assertTrue(text.contains("\"blockSize\":"));
      assertNoUnwiredStages(text);
    } finally {
      capture.uninstall();
    }
  }

  private static void assertNoUnwiredStages(String text) {
    // LedgerState and LedgerView ride every leadership check now; the rest stay unwired.
    for (String banned :
        List.of(
            "utxoSize",
            "chainDensity",
            "ForgeTickedLedgerState",
            "BlockContext",
            "ForgingMempoolSnapshot")) {
      assertEquals(-1, text.indexOf(banned), banned);
    }
  }

  private static int count(List<String> names, String name) {
    int n = 0;
    for (String each : names) {
      if (each.equals(name)) {
        n++;
      }
    }
    return n;
  }

  /**
   * A pool that reaches {@code forgeSlot} when consulted. {@code lead} false still enters the loop
   * (stake lookup is positive) and records a not-leader verdict. A suppressed pool is never
   * consulted, so its decision slot stays the initial {@code -1}.
   */
  private static Built pool(
      Path dir, String name, int kesSeed, boolean lead, List<String> events, AtomicInteger onForged)
      throws IOException {
    ForgeLoop loop = freshLoop(dir, kesSeed);
    loop.setForgeTrace(tagged(name, events, LocliForgeCapture.listener()));
    BlockProducer producer =
        new BlockProducer(
            (clock, nonce, sigma, f) ->
                lead
                    ? loop.forgeSlot(SLOT, nonce, sigma, f)
                    : loop.forgeSlot(SLOT, nonce, Ratio.ZERO, Ratio.of(1, 2)),
            clock -> SLOT,
            EpochSchedule.forNetwork("preview"),
            0L,
            Ratio.ONE,
            null,
            0L,
            epoch -> Ratio.ONE,
            epoch -> NONCE);
    ProducerService.PoolProducer wrapped =
        new ProducerService.PoolProducer(
            producer, loop, name, new AtomicLong(), forged -> onForged.incrementAndGet());
    return new Built(loop, wrapped);
  }

  private record Built(ForgeLoop loop, ProducerService.PoolProducer producer) {}

  private static ForgeTrace tagged(String pool, List<String> events, ForgeTrace delegate) {
    return new ForgeTrace() {
      @Override
      public void leadershipCheckStarted(long slot) {
        events.add(pool + " StartLeadershipCheck");
        delegate.leadershipCheckStarted(slot);
      }

      @Override
      public void leadershipDecided(long slot, boolean led) {
        events.add(pool + (led ? " NodeIsLeader" : " NodeNotLeader"));
        delegate.leadershipDecided(slot, led);
      }

      @Override
      public void cannotForge(long slot, String reason) {
        events.add(pool + " NodeCannotForge");
        delegate.cannotForge(slot, reason);
      }

      @Override
      public void blockForged(long slot, byte[] hash, long blockNo, byte[] prevHashOrNull) {
        events.add(pool + " ForgedBlock");
        delegate.blockForged(slot, hash, blockNo, prevHashOrNull);
      }

      @Override
      public void blockAdopted(long slot, byte[] hash, long blockSize) {
        events.add(pool + " AdoptedBlock");
        delegate.blockAdopted(slot, hash, blockSize);
      }

      @Override
      public void didntAdopt(long slot, byte[] hash) {
        events.add(pool + " DidntAdoptBlock");
        delegate.didntAdopt(slot, hash);
      }
    };
  }

  private static ForgeLoop freshLoop(Path dir, int kesSeed) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(kesSeed, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(kesSeed + 1, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(kesSeed + 2, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, 10, 0);
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }
}
