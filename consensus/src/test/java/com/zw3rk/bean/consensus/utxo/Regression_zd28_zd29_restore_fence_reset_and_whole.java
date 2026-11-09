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
package com.zw3rk.bean.consensus.utxo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Supplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD28 / ZD29: two lock-free readers missed the T118 restore fence. {@code reset} truncated the
 * settled backing and swapped {@code head} with no fence, so {@code byTxIn} served a per-key torn
 * pre/post-reset mix; {@code wholeCbor} had no retry at all, so a concurrent below-frontier
 * rollback tore its multi-key scan. Every concurrent answer must be wholly pre or wholly post.
 */
class Regression_zd28_zd29_restore_fence_reset_and_whole {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >>> 8);
    id[31] = (byte) seed;
    return id;
  }

  private static byte[] hashFor(int seed) {
    byte[] h = new byte[32];
    h[0] = (byte) seed;
    h[31] = (byte) (seed * 31 + 7);
    return h;
  }

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static ConwayBlockBody spendAndCreate(byte[] spendTxid, byte[] newTxOut) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(spendTxid)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(newTxOut)
            .toByteArray();
    Transaction tx =
        new Transaction(new byte[0], List.of(new Transaction.Input(spendTxid, 0)), List.of(), 0);
    return new ConwayBlockBody(
        List.of(new ConwayBlockBody.BlockTransaction(tx, body, null, null, null, true)));
  }

  private static byte[] bodyTxId(ConwayBlockBody block) {
    return ConwayTx.txId(block.transactions().get(0).bodyBytes());
  }

  private static byte[] txInQuery2(byte[] txidA, long ixA, byte[] txidB, long ixB) {
    return new CborWriter()
        .writeTag(258)
        .writeArrayHeader(2)
        .writeArrayHeader(2)
        .writeBytes(txidA)
        .writeUInt(ixA)
        .writeArrayHeader(2)
        .writeBytes(txidB)
        .writeUInt(ixB)
        .toByteArray();
  }

  /** The chain under test: base {A}; 101 spends A creating X; 102 spends X; 103..105 extend. */
  private record Chain(
      SnapshotUtxoLsm impl, byte[] txidA, byte[] txidTip, LedgerPoint basePoint) {}

  private interface Body {
    void run(Chain chain) throws Exception;
  }

  private static void withChain(Path dir, Body body) throws Exception {
    byte[] txidA = txId(0xAA);
    LedgerPoint basePoint = new LedgerPoint(100, hashFor(100));
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(
                            txidA, 0, conwayTxOut(enterpriseAddr(0xAA), 5_000_000)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      SnapshotUtxoLsm impl = new SnapshotUtxoLsm(null, 0, base, overlay, basePoint, 3, 1, null);
      ConwayBlockBody b101 = spendAndCreate(txidA, conwayTxOut(enterpriseAddr(0x11), 9_500_000));
      byte[] prev = bodyTxId(b101);
      impl.apply(new LedgerPoint(101, hashFor(101)), b101);
      for (int slot = 102; slot <= 105; slot++) {
        ConwayBlockBody b = spendAndCreate(prev, conwayTxOut(enterpriseAddr(slot), 9_000_000));
        prev = bodyTxId(b);
        impl.apply(new LedgerPoint(slot, hashFor(slot)), b);
      }
      assertEquals(102, impl.resumePoint().slot(), "101 and 102 folded - frontier at 102");
      body.run(new Chain(impl, txidA, prev, basePoint));
    }
  }

  /** Hammer {@code query} on a reader thread while {@code mutation} runs on this thread. */
  private static List<byte[]> sampleDuring(Supplier<byte[]> query, Runnable mutation)
      throws Exception {
    List<byte[]> seen = Collections.synchronizedList(new ArrayList<>());
    AtomicBoolean done = new AtomicBoolean(false);
    Thread reader =
        new Thread(
            () -> {
              while (!done.get()) {
                seen.add(query.get());
              }
            });
    reader.setDaemon(true);
    reader.start();
    try {
      mutation.run();
    } finally {
      done.set(true);
    }
    reader.join(10_000);
    assertFalse(reader.isAlive(), "the reader thread must terminate");
    assertFalse(seen.isEmpty(), "the reader must have sampled during the mutation");
    return seen;
  }

  private static Runnable parkOnce(CountDownLatch started) {
    return () -> {
      if (started.getCount() > 0) {
        started.countDown();
        try {
          Thread.sleep(300);
        } catch (InterruptedException interrupted) {
          Thread.currentThread().interrupt();
        }
      }
    };
  }

  /**
   * ZD28 (-): reset() between truncate and head swap. Query {A, tip-output}: pre-reset A is spent
   * and the tip output live; post-reset A is live and the tip output gone. A torn view serves both
   * live.
   */
  @Test
  void resetNeverServesATornPreAndPostMix(@TempDir Path dir) throws Exception {
    withChain(
        dir,
        c -> {
          byte[] query = txInQuery2(c.txidA(), 0, c.txidTip(), 0);
          byte[] pre = c.impl().byTxIn(query);
          c.impl().resetTruncatedHookForTest = parkOnce(new CountDownLatch(1));

          List<byte[]> seen =
              sampleDuring(() -> c.impl().byTxIn(query), () -> c.impl().reset(c.basePoint()));
          c.impl().resetTruncatedHookForTest = null;

          byte[] post = c.impl().byTxIn(query);
          assertFalse(Arrays.equals(pre, post), "precondition: reset changes the answer");
          for (byte[] answer : seen) {
            assertTrue(
                Arrays.equals(answer, pre) || Arrays.equals(answer, post),
                "byTxIn served a torn answer across reset()");
          }
        });
  }

  /** ZD29 (-): wholeCbor racing a below-frontier rollback is wholly pre or wholly post. */
  @Test
  void wholeCborNeverServesAMidRestoreMix(@TempDir Path dir) throws Exception {
    withChain(
        dir,
        c -> {
          byte[] pre = c.impl().wholeCbor();
          c.impl().restoreReplayKeyHookForTest = parkOnce(new CountDownLatch(1));

          List<byte[]> seen =
              sampleDuring(
                  () -> c.impl().wholeCbor(),
                  () -> c.impl().rollbackTo(new LedgerPoint(101, hashFor(101))));
          c.impl().restoreReplayKeyHookForTest = null;

          byte[] post = c.impl().wholeCbor();
          assertFalse(Arrays.equals(pre, post), "precondition: the rollback changes the answer");
          for (byte[] answer : seen) {
            assertTrue(
                Arrays.equals(answer, pre) || Arrays.equals(answer, post),
                "wholeCbor served a torn answer across a below-frontier restore");
          }
        });
  }

  /** (+) Quiescent control: the unfenced fast path still answers and agrees with itself. */
  @Test
  void quiescentQueriesAreStable(@TempDir Path dir) throws Exception {
    withChain(
        dir,
        c -> {
          assertTrue(Arrays.equals(c.impl().wholeCbor(), c.impl().wholeCbor()));
          byte[] query = txInQuery2(c.txidA(), 0, c.txidTip(), 0);
          assertTrue(Arrays.equals(c.impl().byTxIn(query), c.impl().byTxIn(query)));
        });
  }
}
