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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.node.relay.MempoolTxConsumer;
import com.zw3rk.bean.observability.trace.LocliTraceEmitter;
import com.zw3rk.bean.observability.trace.TraceEvents;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Tx-inbound pairing and mempool size lines. Collected and Processed stay on the calling thread.
 * Every removal batch — including a capacity eviction, which the admitted candidate's AddedTx
 * then follows — is RemoveTxs. A rollback re-admit is AddedTx. With the emitter uninstalled,
 * neither seam writes a line.
 */
final class LocliTxInboundTraceTest {

  @Test
  void collectedThenProcessedOnTheCallingThread() {
    byte[] tx = standaloneTx(filled(32, 0x0A), 5_000);
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    MempoolTxConsumer consumer = new MempoolTxConsumer(mempool, 0, false);
    StringBuilder sink = new StringBuilder();
    LocliTraceHookup.setInstalledForTests(new LocliTraceEmitter(sink));
    try {
      consumer.receive(tx);
      long thread = Thread.currentThread().threadId();
      List<String> lines = linesOf(sink.toString(), thread);
      assertEquals(2, lines.size(), sink.toString());
      assertPair(lines.get(0), lines.get(1), true);
      assertEquals(1, mempool.size());
      assertFalse(sink.toString().contains("RemoveTxs"));
      assertFalse(sink.toString().contains("AddedTx"));
    } finally {
      LocliTraceHookup.clearInstalledForTests();
    }
  }

  @Test
  void consecutiveReceivesDoNotNest() {
    byte[] good = standaloneTx(filled(32, 0x0A), 5_000);
    byte[] garbage = new byte[] {0x01, 0x02, 0x03};
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    MempoolTxConsumer consumer = new MempoolTxConsumer(mempool, 0, false);
    StringBuilder sink = new StringBuilder();
    LocliTraceHookup.setInstalledForTests(new LocliTraceEmitter(sink));
    try {
      consumer.receive(good);
      consumer.receive(garbage);
      List<String> lines = linesOf(sink.toString(), Thread.currentThread().threadId());
      assertEquals(4, lines.size(), sink.toString());
      assertPair(lines.get(0), lines.get(1), true);
      assertPair(lines.get(2), lines.get(3), false);
      assertEquals(1, consumer.rejectedByMempool());
      assertFalse(sink.toString().contains("RemoveTxs"));
    } finally {
      LocliTraceHookup.clearInstalledForTests();
    }
  }

  @Test
  void twoThreadsDoNotShareAPair() throws Exception {
    byte[] txA = standaloneTx(filled(32, 0x0A), 5_000);
    byte[] txB = standaloneTx(filled(32, 0x0B), 5_000);
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    MempoolTxConsumer consumer = new MempoolTxConsumer(mempool, 0, false);
    StringBuilder sink = new StringBuilder();
    LocliTraceHookup.setInstalledForTests(new LocliTraceEmitter(sink));
    CountDownLatch start = new CountDownLatch(1);
    long[] ids = new long[2];
    AtomicReference<Throwable> failure = new AtomicReference<>();
    Thread t0 = worker(start, ids, 0, failure, () -> consumer.receive(txA));
    Thread t1 = worker(start, ids, 1, failure, () -> consumer.receive(txB));
    try {
      t0.start();
      t1.start();
      start.countDown();
      t0.join(5_000);
      t1.join(5_000);
      assertFalse(t0.isAlive());
      assertFalse(t1.isAlive());
      assertNull(failure.get());
      assertTrue(ids[0] != ids[1]);
      for (long id : ids) {
        List<String> lines = linesOf(sink.toString(), id);
        assertEquals(2, lines.size(), "thread " + id + " in " + sink);
        assertPair(lines.get(0), lines.get(1), true);
      }
      assertEquals(2, mempool.size());
    } finally {
      LocliTraceHookup.clearInstalledForTests();
    }
  }

  @Test
  void capShedIsRejectedOne() {
    byte[] txA = standaloneTx(filled(32, 0x0A), 5_000);
    byte[] txB = standaloneTx(filled(32, 0x0B), 5_000);
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    MempoolTxConsumer consumer = new MempoolTxConsumer(mempool, 1, false);
    StringBuilder sink = new StringBuilder();
    LocliTraceHookup.setInstalledForTests(new LocliTraceEmitter(sink));
    try {
      consumer.receive(txA);
      consumer.receive(txB);
      List<String> lines = linesOf(sink.toString(), Thread.currentThread().threadId());
      assertEquals(4, lines.size(), sink.toString());
      assertPair(lines.get(0), lines.get(1), true);
      assertPair(lines.get(2), lines.get(3), false);
      assertEquals(1, mempool.size());
      assertEquals(1, consumer.droppedAtCap());
      assertEquals(0, consumer.rejectedByMempool());
    } finally {
      LocliTraceHookup.clearInstalledForTests();
    }
  }

  @Test
  void thrownAdmitEmitsNoProcessed() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    MempoolTxConsumer consumer = new MempoolTxConsumer(mempool, 0, false);
    StringBuilder sink = new StringBuilder();
    LocliTraceHookup.setInstalledForTests(new LocliTraceEmitter(sink));
    try {
      assertThrows(NullPointerException.class, () -> consumer.receive(null));
      String out = sink.toString();
      assertTrue(out.contains("\"ns\":\"TxSubmission.TxInbound.Collected\""), out);
      assertFalse(out.contains("Processed"), out);
      assertEquals(0, mempool.size());
    } finally {
      LocliTraceHookup.clearInstalledForTests();
    }
  }

  @Test
  void removeEmitsRemoveTxsAtThePostRemovalSize() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x11), 0);
    Transaction.Input b = new Transaction.Input(filled(32, 0x12), 0);
    Mempool mempool = full(a, b);
    Mempool.Tx t1 = held(a);
    Mempool.Tx t2 = held(b);
    assertTrue(mempool.add(t1));
    assertTrue(mempool.add(t2));
    StringBuilder sink = new StringBuilder();
    installCount(mempool, sink);
    try {
      mempool.remove(List.of(t1.transaction().txId()));
      String one = sink.toString();
      assertEquals(1, count(one, "\"ns\":\"Mempool.RemoveTxs\""));
      assertTrue(one.contains(hex(t1.transaction().txId())), one);
      assertTrue(one.contains("\"numTxs\":1"), one);
      assertFalse(one.contains("AddedTx"), one);

      sink.setLength(0);
      mempool.remove(List.of(t2.transaction().txId(), id(9)));
      String rest = sink.toString();
      assertEquals(1, count(rest, "\"ns\":\"Mempool.RemoveTxs\""));
      assertTrue(rest.contains(hex(t2.transaction().txId())), rest);
      assertTrue(rest.contains("\"numTxs\":0"), rest);
      assertFalse(rest.contains("AddedTx"), rest);
    } finally {
      clear(mempool);
    }
  }

  @Test
  void removeOfTwoIsOneRemoveTxsLine() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x21), 0);
    Transaction.Input b = new Transaction.Input(filled(32, 0x22), 0);
    Mempool mempool = full(a, b);
    Mempool.Tx t1 = held(a);
    Mempool.Tx t2 = held(b);
    assertTrue(mempool.add(t1));
    assertTrue(mempool.add(t2));
    StringBuilder sink = new StringBuilder();
    installCount(mempool, sink);
    try {
      mempool.remove(List.of(t1.transaction().txId(), t2.transaction().txId()), 100);
      String out = sink.toString();
      assertEquals(1, count(out, "\"ns\":\"Mempool.RemoveTxs\""), out);
      assertTrue(out.contains(hex(t1.transaction().txId())), out);
      assertTrue(out.contains(hex(t2.transaction().txId())), out);
      assertTrue(out.contains("\"numTxs\":0"), out);
      assertTrue(out.contains("\"bytes\":0"), out);
      assertFalse(out.contains("AddedTx"), out);
    } finally {
      clear(mempool);
    }
  }

  @Test
  void reAdmitEmitsAddedTxAtThePostBatchSizeAndNoRemoveTxs() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x31), 0);
    Transaction.Input b = new Transaction.Input(filled(32, 0x32), 0);
    Mempool mempool = full(a, b);
    Mempool.Tx t1 = held(a);
    Mempool.Tx t2 = held(b);
    assertTrue(mempool.add(t1));
    assertTrue(mempool.add(t2));
    mempool.remove(List.of(t1.transaction().txId(), t2.transaction().txId()), 100);
    StringBuilder sink = new StringBuilder();
    installCount(mempool, sink);
    try {
      assertEquals(2, mempool.reAdmitDrainedAbove(50));
      String out = sink.toString();
      assertFalse(out.contains("RemoveTxs"), out);
      assertFalse(out.contains("Processed"), out);
      assertFalse(out.contains("Collected"), out);
      List<String> added = new ArrayList<>();
      for (String line : out.split("\n")) {
        if (line.contains("\"ns\":\"Mempool.AddedTx\"")) {
          added.add(line);
        }
      }
      assertEquals(2, added.size(), out);
      String size = "\"numTxs\":2";
      String bytes = "\"bytes\":" + mempool.byteSize();
      for (String line : added) {
        assertTrue(line.contains(size), line);
        assertFalse(line.contains("\"numTxs\":1"), line);
        assertTrue(line.contains(bytes), line);
        assertTrue(line.contains("\"txid\""), line);
      }
      assertTrue(out.contains(hex(t1.transaction().txId())), out);
      assertTrue(out.contains(hex(t2.transaction().txId())), out);
    } finally {
      clear(mempool);
    }
  }

  @Test
  void revalidateAndPruneEmitRemoveTxs() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x41), 0);
    Map<Transaction.Input, UtxoEntry> live = base(a);
    Mempool dropped = fullOver(live);
    assertTrue(dropped.add(held(a)));
    StringBuilder sink = new StringBuilder();
    installCount(dropped, sink);
    try {
      live.remove(a);
      dropped.revalidate();
      String out = sink.toString();
      assertEquals(1, count(out, "\"ns\":\"Mempool.RemoveTxs\""), out);
      assertTrue(out.contains("\"numTxs\":0"), out);
      assertFalse(out.contains("AddedTx"), out);
    } finally {
      clear(dropped);
    }

    Transaction.Input b = new Transaction.Input(filled(32, 0x42), 0);
    Mempool pruned = full(b);
    Mempool.Tx t = held(b);
    assertTrue(pruned.add(t));
    StringBuilder pruneSink = new StringBuilder();
    installCount(pruned, pruneSink);
    try {
      pruned.pruneConfirmed(List.of(t.transaction().txId()), List.of(b), 10);
      String out = pruneSink.toString();
      assertEquals(1, count(out, "\"ns\":\"Mempool.RemoveTxs\""), out);
      assertTrue(out.contains(hex(t.transaction().txId())), out);
      assertTrue(out.contains("\"numTxs\":0"), out);
      assertFalse(out.contains("AddedTx"), out);
    } finally {
      clear(pruned);
    }
  }

  @Test
  void capacityEvictionEmitsRemoveTxsThenAddedTx() {
    byte[] txA = standaloneTx(filled(32, 0x51), 1000);
    byte[] txB = standaloneTx(filled(32, 0x52), 1000);
    Mempool mempool = Mempool.witnessesValid(txA.length + Mempool.PER_TX_OVERHEAD);
    StringBuilder sink = new StringBuilder();
    LocliTraceEmitter emitter = new LocliTraceEmitter(sink);
    LocliTraceHookup.setInstalledForTests(emitter);
    try {
      LocliTraceHookup.attachMempool(mempool, emitter, null);
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(txA));
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(txB));
      String out = sink.toString();
      assertEquals(2, count(out, "\"ns\":\"Mempool.AddedTx\""), out);
      assertEquals(1, count(out, "\"ns\":\"Mempool.RemoveTxs\""), out);
      assertTrue(out.contains(hex(Mempool.Tx.decode(txA).transaction().txId())), out);
      assertEquals(1, mempool.size());
      assertFalse(mempool.hasTx(Mempool.Tx.decode(txA).transaction().txId()));
    } finally {
      clear(mempool);
    }
  }

  @Test
  void fullModeByteEvictionEmitsRemoveTxsThenAddedTx() {
    Transaction.Input inA = new Transaction.Input(filled(32, 0x53), 0);
    Transaction.Input inB = new Transaction.Input(filled(32, 0x54), 0);
    byte[] txA = standaloneTx(filled(32, 0x53), 1000);
    byte[] txB = standaloneTx(filled(32, 0x54), 1000);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(inA, UtxoEntry.ofCoin(1000));
    utxo.put(inB, UtxoEntry.ofCoin(1000));
    Mempool mempool = new Mempool(utxo, null, -1, txA.length + Mempool.PER_TX_OVERHEAD);
    StringBuilder sink = new StringBuilder();
    LocliTraceEmitter emitter = new LocliTraceEmitter(sink);
    LocliTraceHookup.setInstalledForTests(emitter);
    try {
      LocliTraceHookup.attachMempool(mempool, emitter, null);
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(txA));
      assertInstanceOf(Mempool.Accepted.class, mempool.admit(txB));
      String out = sink.toString();
      assertEquals(1, count(out, "\"ns\":\"Mempool.RemoveTxs\""), out);
      assertTrue(out.contains(hex(Mempool.Tx.decode(txA).transaction().txId())), out);
      assertTrue(out.contains("\"numTxs\":1"), out);
      assertEquals(2, count(out, "\"ns\":\"Mempool.AddedTx\""), out);
      assertEquals(1, mempool.size());
      assertFalse(mempool.hasTx(Mempool.Tx.decode(txA).transaction().txId()));
      assertTrue(mempool.hasTx(Mempool.Tx.decode(txB).transaction().txId()));
    } finally {
      clear(mempool);
    }
  }

  @Test
  void traceOffWritesNoLineAndDoesNotBuildTheEvent() {
    byte[] tx = standaloneTx(filled(32, 0x61), 5_000);
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    MempoolTxConsumer consumer = new MempoolTxConsumer(mempool, 0, false);
    StringBuilder sink = new StringBuilder();
    LocliTraceHookup.setInstalledForTests(new LocliTraceEmitter(sink));
    LocliTraceHookup.clearInstalledForTests();

    consumer.receive(tx);
    assertEquals(1, mempool.size());
    assertEquals("", sink.toString());

    Transaction.Input a = new Transaction.Input(filled(32, 0x62), 0);
    Mempool held = full(a);
    Mempool.Tx t = held(a);
    assertTrue(held.add(t));
    AtomicBoolean built = new AtomicBoolean();
    held.setCountTrace(
        new Mempool.MempoolCountTrace() {
          @Override
          public void removed(List<byte[]> txIds, long numTxs, long bytes) {
            LocliTraceHookup.emit(
                () -> {
                  built.set(true);
                  return TraceEvents.mempoolRemoveTxs(List.of("aa"), numTxs, bytes);
                });
          }
        });
    held.remove(List.of(t.transaction().txId()));
    assertFalse(built.get(), "emit does not run the supplier when the emitter is not installed");
    assertEquals(0, held.size());
    assertEquals("", sink.toString());
    held.setCountTrace(null);
  }

  @Test
  void offSpecLeavesTheListenerNoOp(@TempDir Path dir) throws Exception {
    Transaction.Input a = new Transaction.Input(filled(32, 0x71), 0);
    Mempool mempool = full(a);
    Mempool.Tx t = held(a);
    assertTrue(mempool.add(t));
    BootProbe probe = new BootProbe(null, mempool, null, null, List.of(), null, false, null, null, null);
    assertNull(LocliTraceHookup.maybeInstall(probe, "off"));
    assertNull(LocliTraceHookup.maybeInstall(probe, null));

    StringBuilder sink = new StringBuilder();
    LocliTraceHookup.setInstalledForTests(new LocliTraceEmitter(sink));
    try {
      mempool.remove(List.of(t.transaction().txId()));
      assertEquals("", sink.toString());
      assertEquals(0, mempool.size());
    } finally {
      LocliTraceHookup.clearInstalledForTests();
      mempool.setCountTrace(null);
    }

    Mempool again = full(a);
    assertTrue(again.add(t));
    Path trace = dir.resolve("node.jsonl");
    try (var install = LocliTraceHookup.maybeInstall(probeOf(again), trace.toString(), null)) {
      assertNotNull(install);
    }
    LocliTraceHookup.setInstalledForTests(new LocliTraceEmitter(sink));
    try {
      again.remove(List.of(t.transaction().txId()));
      assertFalse(sink.toString().contains("RemoveTxs"), sink.toString());
    } finally {
      LocliTraceHookup.clearInstalledForTests();
      again.setCountTrace(null);
    }
  }

  @Test
  void throwingSupplierDoesNotBreakRemove() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x81), 0);
    Mempool mempool = full(a);
    Mempool.Tx t = held(a);
    assertTrue(mempool.add(t));
    StringBuilder sink = new StringBuilder();
    LocliTraceHookup.setInstalledForTests(new LocliTraceEmitter(sink));
    mempool.setCountTrace(
        new Mempool.MempoolCountTrace() {
          @Override
          public void removed(List<byte[]> txIds, long numTxs, long bytes) {
            LocliTraceHookup.emit(
                () -> {
                  throw new IllegalStateException("boom");
                });
          }
        });
    try {
      mempool.remove(List.of(t.transaction().txId()));
      assertEquals(0, mempool.size());
    } finally {
      clear(mempool);
    }
  }

  private static void assertPair(String collected, String processed, boolean accepted) {
    assertTrue(collected.contains("\"ns\":\"TxSubmission.TxInbound.Collected\""), collected);
    assertTrue(collected.contains("\"kind\":\"TraceTxSubmissionCollected\""), collected);
    assertTrue(collected.contains("\"count\":1"), collected);
    assertTrue(collected.contains("\"peer\":{}"), collected);
    assertTrue(processed.contains("\"ns\":\"TxSubmission.TxInbound.Processed\""), processed);
    assertTrue(processed.contains("\"kind\":\"TraceTxSubmissionProcessed\""), processed);
    assertTrue(processed.contains("\"peer\":{}"), processed);
    if (accepted) {
      assertTrue(processed.contains("\"accepted\":1"), processed);
      assertTrue(processed.contains("\"rejected\":0"), processed);
    } else {
      assertTrue(processed.contains("\"accepted\":0"), processed);
      assertTrue(processed.contains("\"rejected\":1"), processed);
    }
  }

  private static List<String> linesOf(String sink, long threadId) {
    String needle = "\"thread\":\"" + threadId + "\"";
    List<String> lines = new ArrayList<>();
    for (String line : sink.split("\n")) {
      if (line.contains(needle)) {
        lines.add(line);
      }
    }
    return lines;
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

  private static Thread worker(
      CountDownLatch start,
      long[] ids,
      int slot,
      AtomicReference<Throwable> failure,
      Runnable body) {
    return new Thread(
        () -> {
          ids[slot] = Thread.currentThread().threadId();
          try {
            start.await();
            body.run();
          } catch (Throwable t) {
            failure.set(t);
          }
        });
  }

  private static void installCount(Mempool mempool, StringBuilder sink) {
    LocliTraceHookup.setInstalledForTests(new LocliTraceEmitter(sink));
    mempool.setCountTrace(LocliTraceHookup.countTrace());
  }

  private static void clear(Mempool mempool) {
    LocliTraceHookup.clearInstalledForTests();
    mempool.setCountTrace(null);
  }

  private static BootProbe probeOf(Mempool mempool) {
    return new BootProbe(null, mempool, null, null, List.of(), null, false, null, null, null);
  }

  private static String hex(byte[] id) {
    return java.util.HexFormat.of().formatHex(id);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] id(int n) {
    return Blake2b.hash256(new byte[] {(byte) n});
  }

  /** A held tx spending {@code input}; its id is its body's hash, its size its CBOR length. */
  private static Mempool.Tx held(Transaction.Input input) {
    Transaction t =
        new Transaction(
            id(0),
            List.of(input),
            List.of(new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(10_000_000))),
            0);
    return MempoolTxs.of(t);
  }

  private static Map<Transaction.Input, UtxoEntry> base(Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    for (Transaction.Input in : inputs) {
      utxo.put(in, UtxoEntry.ofCoin(10_000_000));
    }
    return utxo;
  }

  private static Mempool fullOver(Map<Transaction.Input, UtxoEntry> utxo) {
    return new Mempool(utxo, new ProtocolParams(0, 0), 0, 1 << 20);
  }

  private static Mempool full(Transaction.Input... inputs) {
    return fullOver(base(inputs));
  }

  private static byte[] standaloneTx(byte[] inputId, long coin) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(coin)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }
}
