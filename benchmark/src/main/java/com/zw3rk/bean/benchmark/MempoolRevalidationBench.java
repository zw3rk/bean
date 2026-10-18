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
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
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
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import org.openjdk.jmh.annotations.Benchmark;
import org.openjdk.jmh.annotations.BenchmarkMode;
import org.openjdk.jmh.annotations.Fork;
import org.openjdk.jmh.annotations.Level;
import org.openjdk.jmh.annotations.Measurement;
import org.openjdk.jmh.annotations.Mode;
import org.openjdk.jmh.annotations.OutputTimeUnit;
import org.openjdk.jmh.annotations.Param;
import org.openjdk.jmh.annotations.Scope;
import org.openjdk.jmh.annotations.Setup;
import org.openjdk.jmh.annotations.State;
import org.openjdk.jmh.annotations.TearDown;
import org.openjdk.jmh.annotations.Warmup;

/**
 * <b>Mempool revalidation under Endorser-Block load</b> (M9.2 P3, §7) — the CIP-0164 §9 central
 * cost centre. On a Leios net the mempool is sized to {@code leiosMempoolSize} (≈24 MiB) and
 * full-Conway -phase-1-validated against the dual state (RB tip + certified-EB tx view); the
 * concern is what it costs to <em>revalidate</em> that enlarged mempool on every adopted block.
 *
 * <p>Fixture (EB-heavy, off-heap per ADR-0010): a settled {@link LsmUtxoStore} of {@code txs}
 * key-locked outputs standing in for the certified-EB-produced UTxO the live fold publishes; the
 * mempool is armed over a lookup-only view of {@link LedgerHandle#base} (each input resolved
 * through the mmap'd store, exactly as {@code SnapshotUtxoLsm.liveView()} does), then filled with
 * {@code txs} independent signed transactions each spending one of those outputs. This keeps the
 * enlarged mempool's UTxO base off-heap while the working overlay stays bounded by the held set.
 *
 * <p>Two paths, both driven by the follow loop on each block:
 *
 * <ul>
 *   <li>{@link #fullRevalidate} — {@code Mempool.revalidate(tip)}: the full rebuild that re-runs
 *       the whole phase-1 suite (Ed25519 witness verify, value conservation, the UTXO/UTXOW rules)
 *       on every held tx. The worst case, and the number to keep inside the per-block budget.
 *   <li>{@link #incrementalRevalidate} — {@code Mempool.revalidate()}: the PERF-8 fast path that
 *       re-checks only what an adopted block can change (input availability + validity interval),
 *       reusing the parameter-dependent verdicts — the path the live loop actually takes.
 * </ul>
 *
 * <p>Run: {@code gradle :benchmark:jmh -PjmhArgs="MempoolRevalidation -f 1 -wi 3 -i 5"}.
 *
 * <p><b>Measured (M9.2 P3, 2026-07-16; Apple-silicon dev box, JDK 25, {@code -f 1 -wi 2 -i 3}).</b>
 * Revalidation is single-threaded under the mempool lock, so the 6-core SPO envelope does not
 * change the per-revalidation time (SSD backs the off-heap store lookups):
 *
 * <pre>
 *   held txs   full revalidate   incremental revalidate
 *   1000       ~89  ms/op        ~1.8 ms/op
 *   4000       ~292 ms/op        ~5.8 ms/op
 * </pre>
 *
 * The live follow loop takes the <b>incremental</b> path on each adopted block: ~6 ms to revalidate
 * a 4000-tx mempool — trivially inside a 1 s Praos slot (blocks arrive ~every 20 s at f = 1/20). It
 * is ~50× cheaper than the full rebuild because it skips per-tx Ed25519 witness re-verification,
 * confirming the §7 strategy (lean on the off-heap UTxO + the PERF-8 fast path). The full rebuild
 * (~292 ms for 4000 txs) runs only on a pparams change (governance enactment), not per block, and
 * still fits inside one slot. Wide CI bars (3 iterations) — re-run with more iterations for a tight
 * figure; the central estimates and the incremental-vs-full ratio are stable.
 */
@BenchmarkMode(Mode.AverageTime)
@OutputTimeUnit(TimeUnit.MILLISECONDS)
@Warmup(iterations = 3, time = 2)
@Measurement(iterations = 5, time = 2)
@Fork(
    value = 1,
    jvmArgsAppend = {"-Dcardano.bean.mempool.trace=false"})
@State(Scope.Benchmark)
public class MempoolRevalidationBench {

  /**
   * The signing key every seeded output is locked by, so each held tx carries a real vkey witness.
   */
  private static final byte[] SEED = filled(32, 0x42);

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final long SLOT = 100;
  private static final long INPUT_COIN = 10_000_000;
  private static final long FEE = 1_000_000; // well above min-fee for a ~180-byte tx

  /**
   * The Leios mempool byte budget (FullNodeMain.LEIOS_MEMPOOL_BYTES), so the fixture is realistic.
   */
  private static final long LEIOS_MEMPOOL_BYTES = 24_090_112L;

  /** Number of held transactions — the enlarged, EB-heavy mempool depth. */
  @Param({"1000", "4000"})
  public int txs;

  /**
   * What each held transaction carries. {@code pay}: a plain payment (the original fixture). {@code
   * delegate}: the same payment plus one stake delegation to a registered pool from a registered
   * stake credential (the commonest certificate), with the reward-account view and the
   * certificate-state source wired as the node wires them. NDC-4 made a delegation read the
   * registered accounts, pools and DReps, so this is the shape whose revalidation cost it changed.
   */
  @Param({"pay", "delegate"})
  public String shape;

  /** The one pool every {@code delegate} transaction targets. */
  private static final byte[] POOL = filled(28, 0x77);

  private Mempool mempool;
  private Map<Transaction.Input, UtxoEntry> dualView;
  private LsmUtxoStore store;
  private Path dir;

  @Setup(Level.Trial)
  public void setup() throws IOException {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] keyHash = Blake2b.hash224(vkey);
    byte[] addr = enterprise(keyHash);

    dir = Files.createTempDirectory("bean-mempool-reval-bench");
    store = LsmUtxoStore.create(dir, BPK);
    for (int i = 0; i < txs; i++) {
      store.put(inputTxId(i), 0, txOut(addr, INPUT_COIN), 5);
    }
    store.flush(5);

    // Off-heap dual-state base: each input resolves through the mmap'd store (the liveView shape).
    LedgerHandle base = LedgerHandle.base(store);
    dualView = viewOf(base);

    // Full-validation mempool at the Leios budget. pparams enable the fee/size rules; networkId=-1
    // skips the network checks (the fixture's testnet addresses are otherwise fine).
    mempool = new Mempool(dualView, new ProtocolParams(44, 155_381), -1, LEIOS_MEMPOOL_BYTES);

    boolean delegate = shape.equals("delegate");
    if (delegate) {
      // The tip, as LedgerStateTracker answers it: the stake credential's account and the pool.
      Credential stake = Credential.keyHash(keyHash);
      CertState tip =
          CertState.EMPTY
              .registerStakeKey(stake, 2_000_000L)
              .registerPool(HexFormat.of().formatHex(POOL), 0L);
      mempool.setRewardAccounts(
          new RewardAccountView() {
            @Override
            public Accounts lookup(java.util.Collection<Credential> credentials) {
              Set<Credential> queried = new LinkedHashSet<>(credentials);
              Map<Credential, Long> resolved = new HashMap<>();
              if (queried.contains(stake)) {
                resolved.put(stake, 0L);
              }
              return new Accounts(queried, resolved, 0);
            }

            @Override
            public long accountsVersion() {
              return 0;
            }
          });
      mempool.setCertStateSource((credentials, poolIds) -> tip);
      mempool.requireCertState();
    }

    int admitted = 0;
    for (int i = 0; i < txs; i++) {
      byte[] body =
          delegate
              ? delegatingBody(inputTxId(i), 0, addr, INPUT_COIN - FEE, FEE, keyHash)
              : conwayShapedBody(inputTxId(i), 0, addr, INPUT_COIN - FEE, FEE);
      byte[] tx = standaloneConwayTx(body, vkeyWitnessSet(vkey, Blake2b.hash256(body)));
      if (mempool.admit(tx) instanceof Mempool.Accepted) {
        admitted++;
      }
    }
    if (admitted != txs) {
      throw new IllegalStateException("fixture built only " + admitted + "/" + txs + " held txs");
    }
  }

  @TearDown(Level.Trial)
  public void tearDown() throws IOException {
    if (store != null) {
      store.close();
    }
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

  /** Full rebuild: re-run the whole phase-1 suite on every held tx (worst case). */
  @Benchmark
  public int fullRevalidate() {
    mempool.revalidate(dualView);
    return mempool.size();
  }

  /** PERF-8 incremental: re-check only input availability + validity interval (the live path). */
  @Benchmark
  public int incrementalRevalidate() {
    mempool.revalidate();
    return mempool.size();
  }

  // ---- lookup-only TxIn -> UtxoEntry view over a LedgerHandle (the liveView shape) --------------

  private static Map<Transaction.Input, UtxoEntry> viewOf(LedgerHandle handle) {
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

  // ---- wire builders (mirrored from LedgerHandleTxApplierTest) ----------------------------------

  private static byte[] conwayShapedBody(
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

  /** {@link #conwayShapedBody} plus key 4: one {@code stake_delegation = [2, [0, stake], pool]}. */
  private static byte[] delegatingBody(
      byte[] inputTxId, long index, byte[] address, long coin, long fee, byte[] stakeKeyHash) {
    return new CborWriter()
        .writeMapHeader(4)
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
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(stakeKeyHash)
        .writeBytes(POOL)
        .toByteArray();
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

  private static byte[] standaloneConwayTx(byte[] rawBody, byte[] rawWits) {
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

  /** A deterministic distinct 32-byte input id for held-tx {@code i}. */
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

  /** A 29-byte enterprise testnet address: header 0x60 (key-hash payment, no stake) ‖ hash. */
  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }
}
