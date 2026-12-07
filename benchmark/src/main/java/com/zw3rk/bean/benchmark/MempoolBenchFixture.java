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
package com.zw3rk.bean.benchmark;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.AbstractMap;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;

/**
 * Shared, deterministic fixture for the mempool scalability benchmarks ({@link
 * MempoolScalabilityBench}, {@link MempoolScalabilityMain}, {@link MempoolContentionMain}).
 *
 * <p>Everything here is synthetic ground truth: we mint every base UTxO and every held transaction,
 * so each admission outcome is known by construction and reproducible — no network, no corpus, no
 * cardano-node oracle. The base UTxO is a real off-heap {@link LsmUtxoStore} resolved through
 * {@link LedgerHandle#base} exactly as {@code SnapshotUtxoLsm.liveView()} does, so every per-input
 * resolution in the mempool goes through the memtable → bloom → mmap'd-run decode-on-demand path —
 * the prime suspect the profile must include, not fake out with an on-heap map.
 *
 * <p>Layout: the store holds {@code loaded + spare} single-key-locked outputs. The first {@code
 * loaded} back the held transactions (each held tx spends output {@code i} and produces one fresh
 * output). The trailing {@code spare} outputs [{@code loaded}, {@code loaded+spare}) are left
 * unspent so a benchmark can admit fresh, distinct, valid transactions on top of an already-full
 * mempool (the ingest hot path) without ever re-admitting an id (which would be an O(1) idempotent
 * no-op and corrupt the measurement).
 */
final class MempoolBenchFixture {

  /**
   * The single signing key every seeded output is locked by, so each held tx has a real witness.
   */
  static final byte[] SEED = filled(32, 0x42);

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  static final long INPUT_COIN = 10_000_000;
  static final long FEE = 1_000_000; // well above min-fee for a ~180-byte tx
  static final long SLOT = 100;

  /**
   * Conway deployed pparams (minFeeA=44, minFeeB=155381). networkId=-1 skips the network checks.
   */
  static final ProtocolParams PPARAMS = new ProtocolParams(44, 155_381);

  private MempoolBenchFixture() {}

  /**
   * A built fixture: the loaded mempool over its off-heap base, plus the handles to tear it down.
   */
  static final class Fixture implements AutoCloseable {
    final Mempool mempool;
    final Map<Transaction.Input, UtxoEntry> base;
    final byte[] vkey;
    final byte[] addr;
    final int loaded;
    final int spare;
    final long fillNanos;
    private final LsmUtxoStore store;
    private final Path dir;

    private Fixture(
        Mempool mempool,
        Map<Transaction.Input, UtxoEntry> base,
        byte[] vkey,
        byte[] addr,
        int loaded,
        int spare,
        long fillNanos,
        LsmUtxoStore store,
        Path dir) {
      this.mempool = mempool;
      this.base = base;
      this.vkey = vkey;
      this.addr = addr;
      this.loaded = loaded;
      this.spare = spare;
      this.fillNanos = fillNanos;
      this.store = store;
      this.dir = dir;
    }

    /** A fresh, distinct, valid standalone tx spending spare base output {@code loaded + k}. */
    byte[] spareTx(int k) {
      if (k < 0 || k >= spare) {
        throw new IllegalArgumentException("spare index out of range: " + k + " / " + spare);
      }
      return spendTx(loaded + k, vkey, addr);
    }

    @Override
    public void close() throws IOException {
      if (store != null) {
        store.close();
      }
      deleteTree(dir);
    }
  }

  /** Best-effort removal of a temp directory tree (shared by {@link Fixture#close} and build). */
  static void deleteTree(Path dir) throws IOException {
    if (dir != null && Files.exists(dir)) {
      try (var walk = Files.walk(dir)) {
        walk.sorted((a, b) -> b.compareTo(a))
            .forEach(
                p -> {
                  try {
                    Files.deleteIfExists(p);
                  } catch (IOException ignored) {
                    // best-effort temp cleanup
                  }
                });
      }
    }
  }

  /**
   * Build a full-validation mempool holding exactly {@code loaded} transactions over an off-heap
   * LSM base of {@code loaded + spare} outputs. {@code maxBytes} is deliberately set well above
   * {@code loaded × txSize} by the caller so the byte cap never bounds the held set — the
   * scalability axis under study is the tx COUNT (the RCA reached 90 325 tx / ~20 MiB, never near
   * its 128 MiB byte cap), so the fixture isolates count-scaling from byte-cap eviction.
   */
  static Fixture build(int loaded, int spare, long maxBytes) throws IOException {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] keyHash = Blake2b.hash224(vkey);
    byte[] addr = enterprise(keyHash);

    Path dir = Files.createTempDirectory("bean-mempool-scale");
    LsmUtxoStore store = LsmUtxoStore.create(dir, BPK);
    int total = loaded + spare;
    for (int i = 0; i < total; i++) {
      store.put(inputTxId(i), 0, txOut(addr, INPUT_COIN), 5);
    }
    store.flush(5);

    // Off-heap base: each input resolves through the mmap'd store (the liveView shape).
    Map<Transaction.Input, UtxoEntry> base = viewOf(LedgerHandle.base(store));

    // Construct every signed/encoded tx before the clock starts. The timed fill is the production
    // admit path itself — including validation and forge-snapshot publication — not fixture CBOR or
    // Ed25519 construction.
    byte[][] loadedTxs = new byte[loaded][];
    for (int i = 0; i < loaded; i++) {
      loadedTxs[i] = spendTx(i, vkey, addr);
    }

    Mempool mempool = new Mempool(base, PPARAMS, -1, maxBytes);
    int admitted = 0;
    long fillStart = System.nanoTime();
    for (int i = 0; i < loaded; i++) {
      if (mempool.admit(loadedTxs[i]) instanceof Mempool.Accepted) {
        admitted++;
      }
    }
    long fillNanos = System.nanoTime() - fillStart;
    if (admitted != loaded) {
      store.close();
      deleteTree(dir); // AD189: no Fixture is returned, so nothing else removes the temp dir
      throw new IllegalStateException(
          "fixture built only " + admitted + "/" + loaded + " held txs");
    }
    return new Fixture(mempool, base, vkey, addr, loaded, spare, fillNanos, store, dir);
  }

  /**
   * A standalone Conway tx spending base output {@code index} → one fresh output back to {@code
   * addr}.
   */
  static byte[] spendTx(int index, byte[] vkey, byte[] addr) {
    byte[] body = conwayShapedBody(inputTxId(index), 0, addr, INPUT_COIN - FEE, FEE);
    return standaloneConwayTx(body, vkeyWitnessSet(vkey, Blake2b.hash256(body)));
  }

  // ---- lookup-only TxIn -> UtxoEntry view over a LedgerHandle (the liveView shape) --------------

  static Map<Transaction.Input, UtxoEntry> viewOf(LedgerHandle handle) {
    return new AbstractMap<>() {
      @Override
      public UtxoEntry get(Object key) {
        return key instanceof Transaction.Input in
            ? handle.get(in.txId(), in.index()).map(ConwayTx::decodeTxOutEntry).orElse(null)
            : null;
      }

      @Override
      public boolean containsKey(Object key) {
        return get(key) != null;
      }

      @Override
      public int size() {
        return Integer.MAX_VALUE >> 1; // lookup-only; validation never enumerates
      }

      @Override
      public Set<Entry<Transaction.Input, UtxoEntry>> entrySet() {
        throw new UnsupportedOperationException("lookup-only ledger-handle view");
      }
    };
  }

  // ---- wire builders (mirrored from LedgerHandleTxApplierTest / MempoolRevalidationBench)
  // --------

  static byte[] conwayShapedBody(
      byte[] inputTxId, long index, byte[] address, long coin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(index)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  static byte[] standaloneConwayTx(byte[] rawBody, byte[] rawWits) {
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

  /**
   * A deterministic, well-spread, distinct 32-byte input id for output {@code i} (SplitMix-style).
   */
  static byte[] inputTxId(int i) {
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

  /** A 29-byte enterprise testnet address: header 0x60 (key-hash payment, no stake) ‖ hash. */
  static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }
}
