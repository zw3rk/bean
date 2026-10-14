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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * LF1 step 3, measured before it is believed (the owner's instrument-first rule): what the mempool
 * capacity change does to admission and to the per-block revalidation, at the size a node without
 * {@code --leios} used to get (the Leios floor, {@link FullNodeMain#LEIOS_MEMPOOL_BYTES}, because
 * its wire defaulted to CIP) and at the stock node's default it gets now ({@link
 * FullNodeMain#stockMempoolCapacityBytes} at {@code maxBlockBodySize = 90 112}, the value on every
 * public network).
 *
 * <p>Fixture: a full-validation mempool over an in-memory UTxO, filled with independent signed
 * transactions of one size (one key-locked input, 24 outputs, about 1 kB) until the next one no
 * longer fits the budget. Then three "blocks" of {@code maxBlockBodySize − 1024} bytes each are
 * confirmed: their transactions are removed and their inputs spent, and the mempool revalidates —
 * the path {@code MempoolPruneBlockSink} takes on each adopted block. Then one full rebuild ({@code
 * revalidate(view)}, the parameter-change path). Last, the pool is refilled and 20 more
 * transactions are admitted into it while full: bean's full-validation admission then evicts to
 * make room (the #135 anti-wedge) where the stock node leaves the transaction waiting. Each size is
 * measured twice in one JVM and the second pass is reported, so the first does the JIT warm-up. The
 * numbers are printed (stdout, in the JUnit XML); only structural facts are asserted: the pool
 * fills to within one transaction of its budget, never exceeds it, and evicts at full.
 *
 * <p>Upstream rule: {@code computeMempoolCapacity}, ouroboros-consensus {@code
 * release-ouroboros-consensus-3.0.1.0} {@code Mempool/Capacity.hs:59-82}.
 */
final class Regression_lf1_mempool_capacity_measurement {

  private static final byte[] SEED = filled(32, 0x42);
  private static final long INPUT_COIN = 100_000_000;
  private static final long FEE = 1_000_000;
  private static final int OUTPUTS = 24;
  private static final long MAX_BLOCK_BODY_SIZE = 90_112;

  /** Admissions measured into the full pool. */
  private static final int AT_FULL = 20;

  /** One measured pass. */
  record Pass(
      long capacity,
      int admitted,
      long heldBytes,
      int txSize,
      double fillMillis,
      double admitMicrosPerTx,
      double atFullMicrosPerAdmit,
      double[] perBlockMillis,
      double fullRebuildMillis) {

    String line() {
      return String.format(
          "capacity=%,d B  held=%,d tx (%,d B, tx=%d B)  fill=%.1f ms (%.1f µs/tx)"
              + "  admit-at-full=%.1f µs/tx  per-block remove+revalidate=%s ms"
              + "  full-rebuild=%.1f ms",
          capacity,
          admitted,
          heldBytes,
          txSize,
          fillMillis,
          admitMicrosPerTx,
          atFullMicrosPerAdmit,
          Arrays.toString(
              Arrays.stream(perBlockMillis).map(d -> Math.round(d * 100) / 100.0).toArray()),
          fullRebuildMillis);
    }
  }

  @Test
  void admissionUntilFullAndRevalidationPerBlockAtBothSizes() {
    long stock = FullNodeMain.stockMempoolCapacityBytes(MAX_BLOCK_BODY_SIZE);
    long before = FullNodeMain.LEIOS_MEMPOOL_BYTES;
    List<String> report = new ArrayList<>();
    for (long capacity : new long[] {stock, before}) {
      measure(capacity); // warm-up pass
      Pass p = measure(capacity);
      report.add(p.line());
    }
    System.out.println("LF1 mempool capacity measurement (second pass of each):");
    report.forEach(l -> System.out.println("  " + l));
  }

  private static Pass measure(long capacity) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    // Every tx this fixture builds has the same size; size the input supply from one.
    byte[] probeBody = body(inputTxId(0), addr);
    int txSize = tx(probeBody, witnesses(vkey, Blake2b.hash256(probeBody))).length;
    int perBlock = (int) ((MAX_BLOCK_BODY_SIZE - FullNodeMain.FIXED_BLOCK_BODY_OVERHEAD) / txSize);
    int maxTxs = (int) (capacity / txSize) + 3 * perBlock + AT_FULL + 8;
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    UtxoEntry funding = ConwayTx.decodeTxOutEntry(txOut(addr, INPUT_COIN));
    for (int i = 0; i < maxTxs; i++) {
      view.put(new Transaction.Input(inputTxId(i), 0), funding);
    }
    Mempool mempool = new Mempool(view, new ProtocolParams(44, 155_381), -1, capacity);

    // 1. Admission until the next transaction no longer fits the budget.
    List<byte[]> heldIds = new ArrayList<>();
    List<Transaction.Input> heldInputs = new ArrayList<>();
    int i = 0;
    long t0 = System.nanoTime();
    while (mempool.byteSize() + txSize <= capacity) {
      Mempool.Accepted accepted =
          assertInstanceOf(Mempool.Accepted.class, admit(mempool, i, vkey, addr));
      heldIds.add(accepted.txId());
      heldInputs.add(new Transaction.Input(inputTxId(i), 0));
      i++;
    }
    double fillMillis = (System.nanoTime() - t0) / 1e6;
    long held = mempool.byteSize();
    int admitted = heldIds.size();
    assertTrue(held <= capacity && held > capacity - txSize, "filled to within one tx: " + held);
    assertEquals(admitted, mempool.size());

    // 2. One full rebuild of the full pool (the parameter-change path).
    long tf = System.nanoTime();
    mempool.revalidate(view);
    double fullRebuildMillis = (System.nanoTime() - tf) / 1e6;

    // 3. Three adopted blocks of maxBlockBodySize − 1024 bytes of transactions each, the pool
    //    refilled to full between them (untimed), as under steady load.
    double[] perBlockMillis = new double[3];
    for (int b = 0; b < 3; b++) {
      List<byte[]> ids = new ArrayList<>(heldIds.subList(0, perBlock));
      List<Transaction.Input> spent = new ArrayList<>(heldInputs.subList(0, perBlock));
      long tb = System.nanoTime();
      spent.forEach(view::remove);
      mempool.remove(ids, 1_000 + b);
      mempool.revalidate();
      perBlockMillis[b] = (System.nanoTime() - tb) / 1e6;
      heldIds.subList(0, perBlock).clear();
      heldInputs.subList(0, perBlock).clear();
      while (mempool.byteSize() + txSize <= capacity) {
        heldIds.add(assertInstanceOf(Mempool.Accepted.class, admit(mempool, i, vkey, addr)).txId());
        heldInputs.add(new Transaction.Input(inputTxId(i), 0));
        i++;
      }
    }

    // 4. AT_FULL more admissions into the full pool. bean does not refuse there: its
    //    full-validation admission evicts to make room (the #135 anti-wedge), where the stock
    //    node would leave the transaction waiting for space.
    long evictedBefore = mempool.capacityEvictCount();
    long ta = System.nanoTime();
    for (int k = 0; k < AT_FULL; k++) {
      assertInstanceOf(Mempool.Accepted.class, admit(mempool, i++, vkey, addr));
    }
    double atFullMicros = (System.nanoTime() - ta) / 1e3 / AT_FULL;
    assertTrue(mempool.byteSize() <= capacity, "never above the budget");
    assertTrue(
        mempool.capacityEvictCount() - evictedBefore >= AT_FULL, "each admission at full evicts");
    return new Pass(
        capacity,
        admitted,
        held,
        txSize,
        fillMillis,
        fillMillis * 1000 / Math.max(1, admitted),
        atFullMicros,
        perBlockMillis,
        fullRebuildMillis);
  }

  private static Mempool.Result admit(Mempool mempool, int i, byte[] vkey, byte[] addr) {
    byte[] body = body(inputTxId(i), addr);
    return mempool.admit(tx(body, witnesses(vkey, Blake2b.hash256(body))));
  }

  // ---- wire builders (as MempoolRevalidationBench, with OUTPUTS outputs)
  // -------------------------

  private static byte[] body(byte[] inputTxId, byte[] address) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputTxId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(OUTPUTS);
    long each = (INPUT_COIN - FEE) / OUTPUTS;
    for (int o = 0; o < OUTPUTS; o++) {
      w.writeMapHeader(2).writeUInt(0).writeBytes(address).writeUInt(1).writeUInt(each);
    }
    return w.writeUInt(2).writeUInt(INPUT_COIN - each * OUTPUTS).toByteArray();
  }

  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] witnesses(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  private static byte[] tx(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] inputTxId(int i) {
    byte[] t = new byte[32];
    long x = i * 0x9E3779B97F4A7C15L + 0x123456789L;
    for (int b = 0; b < 32; b++) {
      x ^= (x >>> 30);
      x *= 0xBF58476D1CE4E5B9L;
      x ^= (x >>> 27);
      t[b] = (byte) x;
    }
    return t;
  }

  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }
}
