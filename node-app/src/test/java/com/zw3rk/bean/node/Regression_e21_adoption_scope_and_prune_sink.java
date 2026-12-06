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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.node.sync.SyncTimers;
import com.zw3rk.bean.storage.CollateralFeeStore;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Proxy;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * E21 review follow-ups on the prune sink and the adoption scope.
 *
 * <ul>
 *   <li>reorg-in-flight stays published through the whole O(mempool) flush of {@code
 *       endReorgBatch}, so the forge gate cannot take the empty-body escape while readiness is
 *       still withdrawn;
 *   <li>every decorator that forwards {@code beginReorgBatch} also forwards {@code adoptionScope};
 *   <li>the real follow-sink composition, behind the coordinator, publishes reorg-in-flight and
 *       holds the ordering lock when its scope opens;
 *   <li>a re-delivered older block never moves readiness backwards.
 * </ul>
 */
final class Regression_e21_adoption_scope_and_prune_sink {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static LedgerPoint point(long slot, int hashByte) {
    return new LedgerPoint(slot, filled(32, hashByte));
  }

  private static byte[] fixture() throws IOException {
    try (InputStream in =
        Regression_e21_adoption_scope_and_prune_sink.class.getResourceAsStream(
            "/block/preview-conway-block-txs.cbor")) {
      if (in == null) {
        throw new IOException("missing fixture");
      }
      return in.readAllBytes();
    }
  }

  private static Mempool armed() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(new Transaction.Input(filled(32, 0x01), 0), UtxoEntry.ofCoin(10_000_000L));
    return new Mempool(base, new ProtocolParams(0, 0), 0, 1 << 20);
  }

  /**
   * The flush enters the mempool monitor first thing. The test holds that monitor, so the flusher
   * is provably INSIDE the flush (parked on it) when reorg-in-flight is read.
   */
  @Test
  @Timeout(60)
  void reorgInFlightStaysPublishedThroughTheBatchFlush() throws Exception {
    Mempool mempool = armed();
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    LedgerPoint last = point(6_001, 0xF5);
    BlockSink.AdoptionScope scope = sink.adoptionScope();
    sink.beginReorgBatch();
    sink.applyBlock(last, uncheckedFixture());
    Thread flusher = new Thread(sink::endReorgBatch, "e21-flush");
    flusher.setDaemon(true);
    synchronized (mempool) {
      flusher.start();
      long deadline = System.nanoTime() + 30_000_000_000L;
      while (flusher.getState() != Thread.State.BLOCKED && System.nanoTime() < deadline) {
        Thread.onSpinWait();
      }
      assertEquals(Thread.State.BLOCKED, flusher.getState(), "the flush is parked in the prune");
      assertTrue(
          mempool.reorgInFlight(),
          "during the flush the gate must still see a reorg in flight, not an empty-body escape");
      assertEquals(null, mempool.revalidatedAt(), "readiness is still withdrawn during the flush");
    }
    flusher.join(30_000);
    assertFalse(flusher.isAlive());
    assertEquals(last, mempool.revalidatedAt(), "the flush published its point");
    scope.close();
    assertFalse(mempool.reorgInFlight(), "cleared at scope close");
  }

  private static byte[] uncheckedFixture() {
    try {
      return fixture();
    } catch (IOException e) {
      throw new IllegalStateException(e);
    }
  }

  /** A re-delivered block older than the reconciled point must not move readiness backwards. */
  @Test
  void aRedeliveredOlderBlockLeavesReadinessAtTheTip() throws Exception {
    Mempool mempool = armed();
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    byte[] body = fixture();
    LedgerPoint healed = point(7_000, 0xA1);
    LedgerPoint tip = point(7_010, 0xA2);
    sink.applyBlock(healed, body);
    sink.applyBlock(tip, body);
    assertEquals(tip, mempool.revalidatedAt());

    sink.applyBlock(healed, body); // the late self-adopt of the already-healed block

    assertEquals(tip, mempool.revalidatedAt(), "readiness stays monotonic at the tip");
  }

  /** (+) the next block above the reconciled point still applies. */
  @Test
  void aNewerBlockStillAdvancesReadiness() throws Exception {
    Mempool mempool = armed();
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    byte[] body = fixture();
    sink.applyBlock(point(7_000, 0xA1), body);
    LedgerPoint next = point(7_001, 0xA3);
    sink.applyBlock(next, body);
    assertEquals(next, mempool.revalidatedAt());
  }

  // ── wiring: the real composition ──────────────────────────────────────────────────────────────

  private static LiveUtxo stubUtxo() {
    InvocationHandler h =
        (proxy, method, args) -> {
          if (method.isDefault()) {
            return InvocationHandler.invokeDefault(proxy, method, args);
          }
          return switch (method.getName()) {
            case "liveView" -> Map.of();
            case "appliedPoint" -> Optional.empty();
            default -> {
              Class<?> r = method.getReturnType();
              yield r == boolean.class ? Boolean.FALSE : r == long.class ? (Object) 0L : null;
            }
          };
        };
    return (LiveUtxo)
        Proxy.newProxyInstance(LiveUtxo.class.getClassLoader(), new Class<?>[] {LiveUtxo.class}, h);
  }

  private static BlockSink plain() {
    return new BlockSink() {
      @Override
      public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

      @Override
      public void rollbackTo(LedgerPoint point) {}
    };
  }

  /**
   * Guard against a decorator that forgets to forward the scope: the REAL {@code composeFollowSink}
   * (UTxO folder with its collateral recorder, governance folder, σ slot, mempool prune sink), the
   * coordinator and the production composite, with a real mempool. Opening the scope must publish
   * reorg-in-flight and hold the ordering lock on this thread.
   */
  @Test
  void theRealFollowSinkCompositionPublishesInFlightAndHoldsTheOrderingLock() throws Exception {
    // composeFollowSink now enables the prune sink's async worker by default, which clears the
    // in-flight flag on the worker after the scope closes (MempoolPruneBlockSinkAsyncTest covers
    // that path). This test's oracle is the synchronous bracket: scope close clears on this
    // thread. Pin that mode for this test only.
    String asyncBefore = System.getProperty(MempoolPruneBlockSink.ASYNC_PROP);
    System.setProperty(MempoolPruneBlockSink.ASYNC_PROP, "false");
    try {
      realFollowSinkCompositionBracketsTheScope();
    } finally {
      if (asyncBefore == null) {
        System.clearProperty(MempoolPruneBlockSink.ASYNC_PROP);
      } else {
        System.setProperty(MempoolPruneBlockSink.ASYNC_PROP, asyncBefore);
      }
    }
  }

  private void realFollowSinkCompositionBracketsTheScope() throws Exception {
    Mempool mempool = armed();
    EbFoldingBlockSink.ClosureResolver closures = (slot, hash) -> Optional.empty();
    try (CollateralFeeStore store = CollateralFeeStore.inMemory()) {
      for (SyncTimers timers : List.of(SyncTimers.OFF)) {
        BlockSink follow =
            NodeBootstrap.composeFollowSink(
                stubUtxo(),
                new EbFoldingBlockSink(plain(), closures),
                new EbFoldingBlockSink(plain(), closures),
                null,
                null,
                new EbFoldingBlockSink(plain(), closures),
                mempool,
                null,
                closures,
                null,
                store,
                timers);
        BlockSink announced = new LeiosAnnouncementBlockSink(follow, () -> null);
        AdoptionSinkCoordinator adoption = new AdoptionSinkCoordinator(announced);
        BlockSink production = new CompositeBlockSink(List.of(adoption, plain()));
        assertFalse(mempool.reorgInFlight());
        try (BlockSink.AdoptionScope scope = production.adoptionScope()) {
          assertTrue(mempool.reorgInFlight(), "the mempool sink was reached by the scope");
          assertTrue(adoption.isOrderingHeldByCurrentThread(), "the ordering lock is held");
        }
        assertFalse(mempool.reorgInFlight());
        assertEquals(0, adoption.orderingHoldCount());
      }
    }
  }

  // ── reflective guard ──────────────────────────────────────────────────────────────────────────

  /**
   * A future decorator cannot forget: every compiled BlockSink class that declares {@code
   * beginReorgBatch} AND holds a BlockSink-typed field must also declare {@code adoptionScope}.
   */
  @Test
  void everyForwardingDecoratorForwardsTheAdoptionScope() throws Exception {
    List<Path> roots = new ArrayList<>();
    for (String module : List.of("node-app", "consensus", "node-diagnostics")) {
      for (String base : List.of("", "../")) {
        Path p = Path.of(base + module + "/build/classes/java/main");
        if (Files.isDirectory(p)) {
          roots.add(p);
          break;
        }
      }
    }
    assertFalse(roots.isEmpty(), "compiled classes were found");
    List<String> missing = new ArrayList<>();
    for (Path root : roots) {
      try (Stream<Path> files = Files.walk(root)) {
        for (Path f :
            (Iterable<Path>) files.filter(x -> x.toString().endsWith(".class"))::iterator) {
          String name = root.relativize(f).toString().replace('/', '.').replaceAll("\\.class$", "");
          Class<?> c;
          try {
            c = Class.forName(name, false, BlockSink.class.getClassLoader());
          } catch (Throwable unloadable) {
            continue;
          }
          if (c.isInterface() || !BlockSink.class.isAssignableFrom(c)) {
            continue;
          }
          if (!declares(c, "beginReorgBatch") || declares(c, "adoptionScope")) {
            continue;
          }
          boolean holdsSink = false;
          for (Field fld : c.getDeclaredFields()) {
            holdsSink |= BlockSink.class.isAssignableFrom(fld.getType());
          }
          if (holdsSink) {
            missing.add(c.getName());
          }
        }
      }
    }
    assertEquals(
        List.of(),
        missing,
        "these decorators forward beginReorgBatch but not adoptionScope; the ordering scope and"
            + " reorg-in-flight would stop at them");
  }

  private static boolean declares(Class<?> c, String method) {
    return Arrays.stream(c.getDeclaredMethods()).anyMatch(m -> m.getName().equals(method));
  }
}
