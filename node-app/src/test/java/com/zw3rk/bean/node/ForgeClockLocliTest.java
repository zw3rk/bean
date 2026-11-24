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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.ForgeTrace;
import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.network.protocols.PendingHeaderBuffer;
import com.zw3rk.bean.network.protocols.chainsync.BlockSizeEstimate;
import com.zw3rk.bean.node.forge.ForgeService;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Locli jsonl for the forge clock. The production listener is installed and the trace is on. Order
 * is the file order. A leaped slot never enters {@code forgeSlot}.
 */
final class ForgeClockLocliTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final byte[] NONCE = bytes(4, 32);
  private static final Ratio ONE = Ratio.ONE;
  private static final long LED = 111;
  private static final Instant START = Instant.parse("2022-10-25T00:00:00Z");

  private static final List<String> LEADER =
      List.of(
          "Forge.Loop.StartLeadershipCheck",
          "Forge.Loop.LedgerState",
          "Forge.Loop.LedgerView",
          "Forge.Loop.NodeIsLeader",
          "Forge.Loop.ForgedBlock",
          "Forge.Loop.AdoptedBlock");

  @Test
  void leaderFileIsCheckLeaderForgedAdoptedBeforeAnnounce(@TempDir Path dir) throws IOException {
    LocliForgeCapture capture = new LocliForgeCapture();
    capture.install();
    try {
      ForgeLoop loop = freshLoop(dir);
      FileOrder order = new FileOrder();
      order.arm(loop);
      ForgeLoop.Forged forged = loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();

      assertEquals(LEADER, LocliForgeCapture.namespaces(capture.text()));
      assertTrue(order.forgedBeforePublish, "ForgedBlock and AdoptedBlock run before publish");
      assertEquals(1, order.pushes.get());
      assertArrayEquals(forged.hash(), order.buffer.pendingPoint().orElseThrow().hash());
      String text = capture.text();
      assertTrue(text.contains("\"data\":{\"kind\":\"TraceStartLeadershipCheck\",\"slot\":100}"));
      assertTrue(text.contains("\"blockPrev\":\"GenesisHash\""));
      assertTrue(text.contains("\"blockNo\":0"));
      long estimate = BlockSizeEstimate.conwayOrDijkstra(forged.header().length, forged.bodySize());
      assertEquals(forged.header().length + forged.bodySize() + 10L, estimate);
      assertTrue(text.contains("\"blockSize\":" + estimate));
      assertEquals(estimate, order.sizes.get(0));
      assertArrayEquals(forged.hash(), order.adopted.get(0));
      assertNoUnwiredStages(text);
    } finally {
      capture.uninstall();
    }
  }

  @Test
  void cacheHitLeaderWritesTheSameKinds(@TempDir Path dir) throws IOException {
    LocliForgeCapture capture = new LocliForgeCapture();
    capture.install();
    try {
      ForgeLoop live = freshLoop(dir.resolve("live"));
      live.setForgeTrace(LocliForgeCapture.listener());
      live.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
      List<String> liveNames = LocliForgeCapture.namespaces(capture.text());

      capture.reset();
      ForgeLoop hit = freshLoop(dir.resolve("hit"));
      byte[] secret = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE)).secretKey();
      BlockForge.VrfCert cert = BlockForge.evaluateVrf(100, NONCE, secret);
      hit.setLeaderVrfCache((slot, nonce, key) -> Optional.of(cert));
      hit.setForgeTrace(LocliForgeCapture.listener());
      hit.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();

      assertEquals(LEADER, liveNames);
      assertEquals(liveNames, LocliForgeCapture.namespaces(capture.text()));
      assertEquals(ForgeLoop.VrfCacheStatus.HIT, hit.lastVrfCacheStatus());
      assertNoUnwiredStages(capture.text());
    } finally {
      capture.uninstall();
    }
  }

  @Test
  void nonLeaderFileIsCheckAndNotLeaderOnly(@TempDir Path dir) throws IOException {
    LocliForgeCapture capture = new LocliForgeCapture();
    capture.install();
    try {
      ForgeLoop loop = freshLoop(dir);
      loop.setForgeTrace(LocliForgeCapture.listener());
      assertFalse(loop.forgeSlot(100, NONCE, Ratio.ZERO, Ratio.of(1, 2)).isPresent());
      assertEquals(
          List.of(
              "Forge.Loop.StartLeadershipCheck",
              "Forge.Loop.LedgerState",
              "Forge.Loop.LedgerView",
              "Forge.Loop.NodeNotLeader"),
          LocliForgeCapture.namespaces(capture.text()));
      assertTrue(capture.text().contains("\"kind\":\"TraceNodeNotLeader\""));
      assertNoUnwiredStages(capture.text());
    } finally {
      capture.uninstall();
    }
  }

  @Test
  void leapedSlotsWriteNothing(@TempDir Path dir) throws IOException {
    LocliForgeCapture capture = new LocliForgeCapture();
    capture.install();
    try {
      ForgeLoop loop = freshLoop(dir);
      loop.setForgeTrace(LocliForgeCapture.listener());
      SlotClock slots = new SlotClock(START, Duration.ofSeconds(1));
      ForgeService service = new ForgeService(loop, slots);
      assertFalse(service.tick(at(1), NONCE, Ratio.ZERO, Ratio.of(1, 2)).isPresent());
      assertFalse(service.tick(at(5), NONCE, Ratio.ZERO, Ratio.of(1, 2)).isPresent());
      assertEquals(3L, service.skippedSlots(), "slots 2, 3 and 4 were leaped");
      String text = capture.text();
      assertEquals(
          List.of(
              "Forge.Loop.StartLeadershipCheck",
              "Forge.Loop.LedgerState",
              "Forge.Loop.LedgerView",
              "Forge.Loop.NodeNotLeader",
              "Forge.Loop.StartLeadershipCheck",
              "Forge.Loop.LedgerState",
              "Forge.Loop.LedgerView",
              "Forge.Loop.NodeNotLeader"),
          LocliForgeCapture.namespaces(text));
      assertEquals(4, count(text, "\"slot\":1},"));
      assertEquals(4, count(text, "\"slot\":5},"));
      assertFalse(text.contains("\"slot\":2}"));
      assertFalse(text.contains("\"slot\":3}"));
      assertFalse(text.contains("\"slot\":4}"));
      assertNoUnwiredStages(text);
    } finally {
      capture.uninstall();
    }
  }

  @Test
  void cannotForgeWritesTheBeanReasonAndNotDidntAdopt(@TempDir Path dir) throws IOException {
    LocliForgeCapture capture = new LocliForgeCapture();
    capture.install();
    try {
      ForgeLoop loop = freshLoop(dir);
      loop.setForgeableGate((slot, tip) -> ForgeLoop.Verdict.skip());
      loop.setForgeTrace(LocliForgeCapture.listener());
      assertFalse(loop.forgeSlot(100, NONCE, ONE, ONE).isPresent());
      String text = capture.text();
      assertEquals(
          List.of(
              "Forge.Loop.StartLeadershipCheck",
              "Forge.Loop.LedgerState",
              "Forge.Loop.LedgerView",
              "Forge.Loop.NodeIsLeader",
              "Forge.Loop.NodeCannotForge"),
          LocliForgeCapture.namespaces(text));
      assertTrue(text.contains("forgeable gate"));
      assertFalse(text.contains("DidntAdoptBlock"));
      assertNoUnwiredStages(text);
    } finally {
      capture.uninstall();
    }
  }

  @Test
  void tipMovedFileIsForgedThenDidntAdoptAndPublishesNothing(@TempDir Path dir) throws IOException {
    LocliForgeCapture capture = new LocliForgeCapture();
    capture.install();
    try {
      ForgeLoop loop = freshLoop(dir);
      loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
      capture.reset();
      FileOrder order = new FileOrder();
      order.arm(loop);
      MovingTip mover = new MovingTip(loop.chainDb(), 1);

      assertFalse(loop.forgeSlot(LED, NONCE, ONE, ONE, mover::get).isPresent());

      assertEquals(
          List.of(
              "Forge.Loop.StartLeadershipCheck",
              "Forge.Loop.LedgerState",
              "Forge.Loop.LedgerView",
              "Forge.Loop.NodeIsLeader",
              "Forge.Loop.ForgedBlock",
              "Forge.Loop.DidntAdoptBlock"),
          LocliForgeCapture.namespaces(capture.text()));
      assertTrue(order.adopted.isEmpty());
      assertTrue(order.buffer.pendingPoint().isEmpty());
      assertEquals(0, order.pushes.get());
      assertEquals(ForgeLoop.OutcomeReason.TIP_MOVED, loop.lastDecision().reason());
      assertFalse(capture.text().contains("AdoptedBlock"));
    } finally {
      capture.uninstall();
    }
  }

  @Test
  void tipMovedRetryWritesOneCheckAndASizedAdoption(@TempDir Path dir) throws IOException {
    LocliForgeCapture capture = new LocliForgeCapture();
    capture.install();
    try {
      ForgeLoop loop = freshLoop(dir);
      loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
      capture.reset();
      loop.setSlotStillOpen(s -> true);
      FileOrder order = new FileOrder();
      order.arm(loop);
      MovingTip mover = new MovingTip(loop.chainDb(), 1);

      ForgeLoop.Forged forged = loop.forgeSlot(LED, NONCE, ONE, ONE, mover::get).orElseThrow();

      String text = capture.text();
      assertEquals(
          List.of(
              "Forge.Loop.StartLeadershipCheck",
              "Forge.Loop.LedgerState",
              "Forge.Loop.LedgerView",
              "Forge.Loop.NodeIsLeader",
              "Forge.Loop.ForgedBlock",
              "Forge.Loop.DidntAdoptBlock",
              "Forge.Loop.ForgedBlock",
              "Forge.Loop.AdoptedBlock"),
          LocliForgeCapture.namespaces(text));
      assertEquals(1, count(text, "TraceStartLeadershipCheck"));
      assertEquals(1, count(text, "TraceNodeIsLeader"));
      assertFalse(java.util.Arrays.equals(order.forged.get(0), order.forged.get(1)));
      assertArrayEquals(forged.hash(), order.adopted.get(0));
      long estimate = BlockSizeEstimate.conwayOrDijkstra(forged.header().length, forged.bodySize());
      assertEquals(estimate, order.sizes.get(0));
      assertTrue(text.contains("\"blockSize\":" + estimate));
      assertTrue(order.forgedBeforePublish);
      assertEquals(1, order.pushes.get());
      assertArrayEquals(forged.hash(), order.buffer.pendingPoint().orElseThrow().hash());
    } finally {
      capture.uninstall();
    }
  }

  @Test
  void traceOffWritesNothing(@TempDir Path dir) throws IOException {
    LocliForgeCapture capture = new LocliForgeCapture();
    capture.uninstall();
    ForgeLoop loop = freshLoop(dir);
    loop.setForgeTrace(LocliForgeCapture.listener());
    ForgeLoop.Forged forged = loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    assertEquals(0, forged.blockNo());
    assertEquals("", capture.text());
  }

  /**
   * A3: with no tip supplier installed (pure relay, or a test without a chain) the check emits
   * no {@code BlockContext} — only the tip-less context trio.
   */
  @Test
  void noTipSupplierEmitsNoBlockContext() {
    LocliForgeCapture capture = new LocliForgeCapture();
    capture.install();
    try {
      ProducerWiring.locliForgeTrace().leadershipCheckStarted(100);
      assertEquals(
          List.of(
              "Forge.Loop.StartLeadershipCheck",
              "Forge.Loop.LedgerState",
              "Forge.Loop.LedgerView"),
          LocliForgeCapture.namespaces(capture.text()));
    } finally {
      capture.uninstall();
    }
  }

  /**
   * A3: an installed-but-empty chain renders the upstream genesis form ({@code "genesis
   * (origin)"}/0), exactly like the reference stdout's pre-tip slots.
   */
  @Test
  void emptyChainRendersTheGenesisBlockContext() {
    LocliForgeCapture capture = new LocliForgeCapture();
    capture.install();
    ProducerWiring.setBlockContextTip(Optional::empty);
    try {
      ProducerWiring.locliForgeTrace().leadershipCheckStarted(100);
      List<String> names = LocliForgeCapture.namespaces(capture.text());
      assertEquals(
          List.of(
              "Forge.Loop.StartLeadershipCheck",
              "Forge.Loop.BlockContext",
              "Forge.Loop.LedgerState",
              "Forge.Loop.LedgerView"),
          names);
      String context =
          capture.text().lines()
              .filter(line -> line.contains("\"ns\":\"Forge.Loop.BlockContext\""))
              .findFirst()
              .orElseThrow();
      assertTrue(
          context.contains(
              "\"data\":{\"current slot\":100,\"kind\":\"TraceBlockContext\","
                  + "\"tip\":\"genesis (origin)\",\"tipBlockNo\":0}"),
          "genesis form, got: " + context);
      assertTrue(context.contains("\"sev\":\"Debug\""), "context is Debug, got: " + context);
    } finally {
      capture.uninstall();
    }
  }

  /**
   * A3: a stored tip renders {@code "<hex>@<slot>"} with {@code tipBlockNo} one past the header
   * block number — the rule verified tip-by-tip over the whole reference run.
   */
  @Test
  void storedTipRendersHashAtSlotWithTipBlockNoOnePast() {
    LocliForgeCapture capture = new LocliForgeCapture();
    capture.install();
    byte[] hash = bytes(0x22, 32);
    ProducerWiring.setBlockContextTip(
        () -> Optional.of(new ImmutableDb.StoredBlock(7L, 90L, hash, new byte[0], new byte[0])));
    try {
      ProducerWiring.locliForgeTrace().leadershipCheckStarted(100);
      String context =
          capture.text().lines()
              .filter(line -> line.contains("\"ns\":\"Forge.Loop.BlockContext\""))
              .findFirst()
              .orElseThrow();
      String hex = HexFormat.of().formatHex(hash);
      assertTrue(
          context.contains(
              "\"data\":{\"current slot\":100,\"kind\":\"TraceBlockContext\","
                  + "\"tip\":\"" + hex + "@90\",\"tipBlockNo\":8}"),
          "tip form, got: " + context);
    } finally {
      capture.uninstall();
    }
  }

  private static void assertNoUnwiredStages(String text) {
    // LedgerState and LedgerView ride every leadership check now; BlockContext only when a tip
    // supplier is installed (production), so it stays banned here with the still-unwired
    // consensus-internal stages.
    for (String banned :
        List.of(
            "utxoSize",
            "chainDensity",
            "ForgeTickedLedgerState",
            "BlockContext",
            "ForgingMempoolSnapshot")) {
      assertFalse(text.contains(banned), banned);
    }
  }

  private static int count(String text, String needle) {
    int n = 0;
    int from = 0;
    while (true) {
      int at = text.indexOf(needle, from);
      if (at < 0) {
        return n;
      }
      n++;
      from = at + needle.length();
    }
  }

  private static Clock at(long slot) {
    return Clock.fixed(START.plusSeconds(slot), ZoneOffset.UTC);
  }

  /** Records hashes and checks the buffer is still empty when the locli line is written. */
  private static final class FileOrder implements ForgeTrace {
    final ForgeTrace locli = LocliForgeCapture.listener();
    final PendingHeaderBuffer buffer = new PendingHeaderBuffer();
    final List<byte[]> forged = new ArrayList<>();
    final List<byte[]> adopted = new ArrayList<>();
    final List<Long> sizes = new ArrayList<>();
    final AtomicInteger pushes = new AtomicInteger();
    boolean forgedBeforePublish = true;

    void arm(ForgeLoop loop) {
      loop.setForgeTrace(this);
      loop.setAnnounceBuffer(buffer);
      loop.setBlockPushSink((header, block) -> pushes.incrementAndGet());
    }

    @Override
    public void leadershipCheckStarted(long slot) {
      locli.leadershipCheckStarted(slot);
    }

    @Override
    public void leadershipDecided(long slot, boolean led) {
      locli.leadershipDecided(slot, led);
    }

    @Override
    public void cannotForge(long slot, String reason) {
      locli.cannotForge(slot, reason);
    }

    @Override
    public void blockForged(long slot, byte[] hash, long blockNo, byte[] prevHashOrNull) {
      if (buffer.pendingPoint().isPresent()) {
        forgedBeforePublish = false;
      }
      forged.add(hash.clone());
      locli.blockForged(slot, hash, blockNo, prevHashOrNull);
    }

    @Override
    public void blockAdopted(long slot, byte[] hash, long blockSize) {
      if (buffer.pendingPoint().isPresent()) {
        forgedBeforePublish = false;
      }
      adopted.add(hash.clone());
      sizes.add(blockSize);
      locli.blockAdopted(slot, hash, blockSize);
    }

    @Override
    public void didntAdopt(long slot, byte[] hash) {
      locli.didntAdopt(slot, hash);
    }
  }

  /** Lets one foreign block land on the tip the first time the body is drawn. */
  private static final class MovingTip {
    final ChainDb db;
    final int moves;
    final AtomicInteger calls = new AtomicInteger();

    MovingTip(ChainDb db, int moves) {
      this.db = db;
      this.moves = moves;
    }

    List<RawTx> get() {
      int n = calls.incrementAndGet();
      if (n <= moves) {
        var tip = db.tip().orElseThrow();
        assertTrue(
            db.addBlock(
                new ChainDb.Block(
                    tip.blockNo() + 1,
                    100 + n,
                    bytes(100 + n, 32),
                    tip.hash(),
                    new byte[] {1},
                    new byte[] {2})));
      }
      return List.of();
    }
  }

  private static ForgeLoop freshLoop(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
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
