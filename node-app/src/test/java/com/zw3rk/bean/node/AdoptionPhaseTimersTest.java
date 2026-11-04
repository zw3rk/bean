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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeFalse;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The adoption-bracket phase line ({@link AdoptionPhaseTimers}) behind {@code
 * -Dcardano.bean.mempool.reconcileTimers}. The switch is a {@code static final} read once per JVM,
 * so the flag-on case runs the real coordinator adoption in a child JVM started with the flag; the
 * flag-off case runs it here, where the flag is off by default.
 *
 * <p>The fixture makes two phases deliberately slow so the split is checked against something
 * known: a sink ahead of the mempool sink holds the mempool's monitor from another thread when the
 * rollback starts (the mempool's re-admit must wait for it: BLOCKED time in {@code rollbackTo}),
 * and a sink after it spins during each block apply ({@code apply}).
 */
final class AdoptionPhaseTimersTest {

  private static final long HOLD_MS = 120;
  private static final long APPLY_SPIN_MS = 80;

  // ── fixture ───────────────────────────────────────────────────────────────────────────────────

  private static byte[] hash(long slot, int variant) {
    byte[] h = new byte[32];
    h[28] = (byte) (slot >> 8);
    h[29] = (byte) slot;
    h[30] = (byte) variant;
    h[31] = (byte) 0xF0;
    return h;
  }

  private static byte[] raw(long slot) {
    return new byte[] {(byte) 0x82, (byte) slot, (byte) (slot >> 8)};
  }

  private static ChainDb.Block blk(long blockNo, long slot, int variant, byte[] prev) {
    return new ChainDb.Block(
        blockNo, slot, hash(slot, variant), prev, new byte[] {(byte) blockNo}, raw(slot));
  }

  private static LedgerPoint pointOf(ChainDb.Block b) {
    return new LedgerPoint(b.slotNo(), b.hash());
  }

  private static void spin(long millis) {
    long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
    while (System.nanoTime() < until) {
      Thread.onSpinWait();
    }
  }

  /** Ahead of the mempool sink: on rollback, another thread takes the mempool monitor and holds. */
  private static final class MonitorHolder implements BlockSink {
    final Mempool mempool;

    MonitorHolder(Mempool mempool) {
      this.mempool = mempool;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {
      CountDownLatch held = new CountDownLatch(1);
      Thread holder =
          new Thread(
              () -> {
                synchronized (mempool) {
                  held.countDown();
                  spin(HOLD_MS);
                }
              },
              "phase-timer-test-holder");
      holder.setDaemon(true);
      holder.start();
      try {
        held.await();
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
  }

  /** After the mempool sink: a slow block apply; records whether a timer was bound meanwhile. */
  private static final class SlowApply implements BlockSink {
    final AtomicBoolean sawTimer = new AtomicBoolean();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      if (AdoptionPhaseTimers.ENABLED && AdoptionPhaseTimers.current() != null) {
        sawTimer.set(true);
      }
      spin(APPLY_SPIN_MS);
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  /** One forward adoption P → T through the real coordinator; returns every tapped line. */
  static List<String> runForwardAdoption(Path dir, AtomicBoolean sawTimer) {
    List<String> lines = Collections.synchronizedList(new ArrayList<>());
    AdoptionPhaseTimers.tapLinesForTest(lines::add);
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      ChainDb.Block p = blk(0, 300, 0, new byte[0]);
      ChainDb.Block t = blk(1, 310, 0, p.hash());
      if (!db.addBlock(p)) {
        throw new AssertionError("fixture: P not added");
      }
      Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
      base.put(new Transaction.Input(new byte[32], 0), UtxoEntry.ofCoin(10_000_000L));
      Mempool mempool = new Mempool(base, new ProtocolParams(0, 0), 0, 1 << 20);
      mempool.publishRevalidatedAt(pointOf(p));
      SlowApply slow = new SlowApply();
      AdoptionSinkCoordinator adoption =
          new AdoptionSinkCoordinator(
              new CompositeBlockSink(
                  List.of(new MonitorHolder(mempool), new MempoolPruneBlockSink(mempool), slow)));
      ReorgCoordinator coordinator = new ReorgCoordinator(db, adoption);
      ReorgCoordinator.GuardedSwitch g =
          coordinator.reorgReportingGuarded(
              p.hash(),
              pointOf(p),
              List.of(new ReorgCoordinator.ForkBlock(t, pointOf(t), raw(t.slotNo()))),
              false,
              () -> true,
              List::of);
      if (!g.result().switched()) {
        throw new AssertionError("fixture: the adoption did not switch");
      }
      sawTimer.set(slow.sawTimer.get());
    } finally {
      AdoptionPhaseTimers.tapLinesForTest(null);
    }
    return List.copyOf(lines);
  }

  /**
   * The child-JVM entry point: run the adoption, print each tapped line prefixed by {@code LINE}.
   *
   * <p>A first, discarded adoption on its own store warms the JVM: class loading, interpretation
   * and JIT of the coordinator's code between phases otherwise land in {@code other} (about 20 ms
   * cold, 0.3 ms warm), and under CPU load that cold-start cost could pass the coverage bound (a
   * 1-in-8 flake under six busy loops: total=524 other=246). The measured adoption is the second
   * one, on a fresh store.
   */
  public static final class Driver {
    public static void main(String[] args) {
      runForwardAdoption(Path.of(args[0] + "-warmup"), new AtomicBoolean());
      AtomicBoolean sawTimer = new AtomicBoolean();
      List<String> lines = runForwardAdoption(Path.of(args[0]), sawTimer);
      for (String l : lines) {
        System.out.println("LINE " + l);
      }
      System.out.println("ENABLED " + AdoptionPhaseTimers.ENABLED);
      System.out.println("SAW_TIMER " + sawTimer.get());
      System.out.flush();
    }
  }

  private static double field(String line, String key) {
    Matcher m =
        Pattern.compile("[ (]" + Pattern.quote(key) + "=(-?[0-9]+(?:\\.[0-9]+)?)").matcher(line);
    assertTrue(m.find(), "no " + key + "= in: " + line);
    double v = Double.parseDouble(m.group(1));
    assertTrue(!m.find(), "duplicate " + key + "= in: " + line);
    return v;
  }

  private static final String[] PHASES = {
    "storeSwitch", "heal", "rollbackTo", "beginBatch", "apply", "commit", "endBatch"
  };

  // ── tests ─────────────────────────────────────────────────────────────────────────────────────

  /** Run the forward adoption in a child JVM with the flag on (plus {@code extra}); the line. */
  private static String childPhaseLine(Path dir, String... extra) throws Exception {
    Path out = dir.resolve("child.out");
    List<String> cmd = new ArrayList<>();
    cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    cmd.add("-cp");
    cmd.add(System.getProperty("java.class.path"));
    cmd.add("--enable-native-access=ALL-UNNAMED");
    cmd.add("-D" + AdoptionPhaseTimers.PROP + "=true");
    cmd.addAll(List.of(extra));
    cmd.add(Driver.class.getName());
    cmd.add(dir.resolve("db").toString());
    Process child =
        new ProcessBuilder(cmd).redirectErrorStream(true).redirectOutput(out.toFile()).start();
    boolean exited = child.waitFor(120, TimeUnit.SECONDS);
    if (!exited) {
      child.destroyForcibly();
    }
    String output = Files.readString(out, StandardCharsets.UTF_8);
    assertTrue(exited, "the child JVM did not finish:\n" + output);
    assertEquals(0, child.exitValue(), "child failed:\n" + output);
    assertTrue(output.contains("ENABLED true"), "the child saw the flag:\n" + output);
    assertTrue(output.contains("SAW_TIMER true"), "a timer is bound inside the bracket");

    List<String> lines =
        output.lines().filter(l -> l.startsWith("LINE ")).map(l -> l.substring(5)).toList();
    assertEquals(2, lines.size(), "the bracket line and the phase line, once each:\n" + output);
    assertTrue(lines.get(0).startsWith("[reconcile-timer] adoption bracket open "), lines.get(0));
    String line = lines.get(1);
    assertTrue(line.startsWith("[reconcile-timer] phases total="), line);
    return line;
  }

  /** The phases plus {@code other} add up to {@code total}, and the phases cover the bracket. */
  private static void assertSumInvariant(String line) {
    double total = field(line, "total");
    double sum = 0;
    for (String p : PHASES) {
      double v = field(line, p);
      assertTrue(v >= 0, p + " is non-negative: " + line);
      sum += v;
    }
    double other = field(line, "other");
    // Each value is rounded to 0.1 ms; nine of them bound the rounding error well below 1 ms.
    assertEquals(total, sum + other, 1.0, "phases + other = total: " + line);
    assertTrue(other >= -1.0 && other < 0.25 * total, "the phases cover the bracket: " + line);
  }

  @Test
  @DisplayName("flag ON: one phase line per bracket; the phases plus other add up to the total")
  void flagOnEmitsTheSplit(@TempDir Path dir) throws Exception {
    String line = childPhaseLine(dir);

    assertSumInvariant(line);

    // The two slow phases carry their known cost.
    assertTrue(field(line, "rollbackTo") >= HOLD_MS * 0.5, "the held monitor: " + line);
    assertTrue(field(line, "apply") >= APPLY_SPIN_MS * 0.9, "the slow apply: " + line);
    assertTrue(field(line, "lockWait") >= HOLD_MS * 0.5, "the wait is counted: " + line);
    assertTrue(field(line, "blocked") >= HOLD_MS * 0.5, "as BLOCKED time: " + line);
    assertTrue(line.contains(" rollbackTo:"), "and charged to rollbackTo: " + line);
    assertTrue(field(line, "reAdmit") >= HOLD_MS * 0.5, "inside the mempool's re-admit: " + line);

    // The mempool sink's own share is reported inside the phases it ran in.
    assertTrue(field(line, "perBlockPrune") <= field(line, "apply"), line);
    assertTrue(field(line, "flush") <= field(line, "endBatch"), line);
    assertEquals(1.0, field(line, "blocks"), line);
    assertEquals(1.0, field(line, "rollbacks"), line);
    assertEquals(0.0, field(line, "depthSlots"), "a forward extension: " + line);
    assertTrue(line.contains(" forward=true"), line);
    for (String k : new String[] {"mempoolBefore", "mempoolAfter", "gc", "scopeWait", "cpu"}) {
      field(line, k);
    }
    // E42 Fix 2 (default on): the forward rollback left its revalidate to the flush.
    assertTrue(line.contains(" skippedRevalidate=true)"), line);
    assertEquals(0.0, field(line, "revalidate"), "no revalidate ran at the rollback: " + line);
    assertEquals(-1.0, field(line, "revalidatedTxs"), "-1: no revalidate was measured: " + line);
  }

  @Test
  @DisplayName("flag ON, kill switch off: the rollback revalidates and the line says so")
  void killSwitchOffShowsTheRollbackRevalidate(@TempDir Path dir) throws Exception {
    String line =
        childPhaseLine(dir, "-D" + MempoolPruneBlockSink.FORWARD_ROLLBACK_SKIP_PROP + "=false");
    assertSumInvariant(line);
    assertTrue(line.contains(" skippedRevalidate=false)"), line);
    assertEquals(1.0, field(line, "rollbacks"), line);
    assertTrue(line.contains(" forward=true"), line);
  }

  @Test
  @DisplayName("flag OFF (default): no timer is bound and nothing is emitted")
  void flagOffEmitsNothing(@TempDir Path dir) {
    assumeFalse(AdoptionPhaseTimers.ENABLED, "this JVM was started with the flag on");
    AtomicBoolean sawTimer = new AtomicBoolean();
    List<String> lines = runForwardAdoption(dir, sawTimer);
    assertEquals(List.of(), lines, "no [reconcile-timer] line with the flag off");
    assertTrue(!sawTimer.get(), "no timer bound inside the bracket");
    assertNull(AdoptionPhaseTimers.current(), "nothing left on the thread");
  }
}
