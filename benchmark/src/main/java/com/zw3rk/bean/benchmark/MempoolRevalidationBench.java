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
 *
 * <p><b>Measured (NDC-4 DELEG/POOL, PLAN 6.16, 2026-10-18; the owner's laptop, local serialized JMH
 * {@code -f 1 -wi 2 -i 3 -w 1 -r 1}, so the absolute numbers are noisy and only the ratios
 * count).</b> {@code shape = delegate}, one stake delegation per held tx, a distinct stake
 * credential each; {@code before} is {@code b174290e1} (a delegation opened no pass), {@code rules}
 * is {@code 3de6d895b} (the DELEG rules, per-level replay fold):
 *
 * <pre>
 *   held txs   admitBurst before   admitBurst rules
 *   1000       ~402  ms/op         ~32,876 ms/op  (27,584 / 34,030 / 37,013)   ~82x
 *   4000       ~1,992 ms/op        not measurable: the 4000-tx fixture admission did not finish
 * </pre>
 *
 * The cause is the per-admission fold of the whole held set into the pass's parent snapshot, one
 * copy of the growing maps per level: O(held x |snapshot|) per admission, O(held^3) per burst.
 *
 * <p><b>Post-fix (NDC-C3, 2026-10-18; aarch64-darwin-4, an otherwise idle M1, JDK 25.0.3, {@code -f
 * 1 -wi 2 -i 3 -w 1 -r 1}, ms/op, +- is the 99.9% half-width of 3 iterations).</b> All three
 * columns ran on that one host, back to back, so unlike the laptop figures above they are
 * comparable with each other. {@code before} is {@code 7011a4cdd} (the DELEG rules, a per-level
 * fold of the held set), {@code batch} is {@code 35ecbcfb8} (that fold in one {@code
 * CertState.applyAllCertificates}), {@code accum} is the tree with {@code CertState.Accumulator}
 * (every kept transaction folded in place):
 *
 * <pre>
 *   benchmark              held  shape     before          batch            accum
 *   admitBurst             1000  pay       70.6  +- 3.7    70.3  +- 0.8     70.4  +- 3.9
 *   admitBurst             4000  pay       286.8 +- 17.0   285.4 +- 25.8    285.0 +- 20.1
 *   admitBurst             1000  delegate  12,724 +- 172   388.6 +- 204.8   371.2 +- 151.2
 *   admitBurst             4000  delegate  not run*        4,769 +- 1,225   4,604 +- 265
 *   fullRevalidate         1000  delegate  175.6 +- 11.3   175.7 +- 23.5    135.7 +- 7.4
 *   fullRevalidate         4000  delegate  not run*        1,121 +- 858     552.5 +- 92.4
 *   incrementalRevalidate  1000  delegate  73.2  +- 7.8    71.3  +- 12.6    2.13  +- 0.07
 *   incrementalRevalidate  4000  delegate  not run*        1,223 +- 90      10.3  +- 0.31
 *   fullRevalidate         1000  pay       73.3  +- 9.7    73.6  +- 11.6    73.4  +- 6.7
 *   fullRevalidate         4000  pay       298.0 +- 31.4   297.1 +- 65.6    297.5 +- 10.6
 *   incrementalRevalidate  1000  pay       1.34  +- 0.05   1.50  +- 0.06    1.35  +- 0.09
 *   incrementalRevalidate  4000  pay       6.56  +- 0.31   6.70  +- 0.49    6.69  +- 1.81
 * </pre>
 *
 * *Not run: the 4000-delegation fixture admission on the {@code before} tree is O(held^3) (1000
 * already takes 12.7 s per burst). The pay rows are the control: no change beyond noise.
 *
 * <p>What each step did. The batch fold fixed the admission burst (1000: 12.7 s to 0.39 s) and
 * nothing else: the per-kept-transaction folds ({@code Mempool.applyDelta}, {@code
 * LedgerValidator.replayCertificateEffects}) still copied the growing maps once per held
 * delegation, so an incremental revalidation, the path the live loop takes on every adopted block,
 * cost 1.2 s at 4000 (pay: 6.7 ms). A {@code -prof stack} run of that benchmark put essentially all
 * runnable samples in {@code HashMap.putMapEntries} and {@code Map.copyOf} under those two call
 * sites. {@code CertState.Accumulator} folds in place: incremental 4000 went 1,223 to 10.3 ms (1.5x
 * pay), full 4000 1,121 to 553 ms (1.9x pay).
 *
 * <p>Re-measured after the half-live fix ({@code c341e9ac5}: a fold FROM an accumulator's live view
 * now copies every map, not only the written ones; same host, flags and protocol, each log headed
 * by the tree's sha). Nothing moved: admitBurst delegate 1000 373.0 +- 151.5, 4000 4,552.5 +- 674.0
 * (a first run gave 5,775 +- 14,160 while another stream's Gradle job shared the host, and 4,552.5
 * on the repeat with the host idle); fullRevalidate delegate 1000 135.4 +- 9.3, 4000 554.7 +- 64.9;
 * incrementalRevalidate delegate 1000 2.22 +- 0.10, 4000 10.6 +- 1.1; pay rows 70.1 / 284.5
 * (admitBurst), 73.6 / 296.6 (full), 1.37 / 6.64 (incremental). That is expected: the single-level
 * admission and revalidation paths never fold from the live view (the validator detaches into its
 * own accumulator), so the extra copies fall only on the multi-level hierarchy loops and the
 * governance return-account check, neither of which this bench exercises.
 *
 * <p>What is left, and why it stays. {@code admitBurst} with 4000 held delegations is 4.6 s, i.e.
 * 1.15 ms per admission (0.37 ms at 1000, 0.07 ms for a payment): every admission of a stateful
 * transaction opens a pass that unions the held set's credentials and pool ids, asks the source for
 * them and replays the held set's certificates. A profile of that benchmark is flat across those
 * steps ({@code HexFormat} of pool ids, the credential and pool unions, the snapshot map, the
 * per-admission accumulator), each a few percent, with nothing that one change would remove. Taking
 * it down means keeping the replayed pass state across admissions, keyed on the held set, which is
 * a different design with its own staleness risk; at about a millisecond per delegation admitted
 * into a full 24 MiB mempool it is not needed, and it is recorded as backlog.
 *
 * <p>The forge's re-check of the packed subset ({@code ForgeRetention}) still folds each kept
 * transaction into an immutable state ({@code currentCertState}). It is not in this bench, so
 * {@code CertStateFoldBench} prices it: for a block of 450 delegations (a full block is {@code
 * maxBlockBodySize} / ~250 B) that fold is 12.6 ms once per forged block, against 0.035 ms for an
 * accumulator; at 4000 it would be 1,594 ms, but a block cannot carry 4000. 12.6 ms against a 1 s
 * slot does not matter, so it is left as it is.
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
   *
   * <p>Every delegating transaction carries its OWN stake credential (a second vkey witness), as a
   * real delegation burst does: the targeted certificate-state snapshot a pass requests then grows
   * with the held set, which is what makes the pass-level fold's cost visible. One shared
   * credential would keep that snapshot at one entry and hide it.
   */
  @Param({"pay", "delegate"})
  public String shape;

  /** The one pool every {@code delegate} transaction targets. */
  private static final byte[] POOL = filled(28, 0x77);

  private static final HexFormat HEX = HexFormat.of();

  private Mempool mempool;
  private Map<Transaction.Input, UtxoEntry> dualView;
  private LsmUtxoStore store;
  private Path dir;

  /** The signed held transactions, in admission order, so {@link #admitBurst} re-admits them. */
  private byte[][] signed;

  /** The registered stake credentials (one per delegating tx) and the tip they are read from. */
  private Set<Credential> registeredStake;

  private CertState tip;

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

    boolean delegate = shape.equals("delegate");
    signed = new byte[txs][];
    Map<Credential, Long> stakeDeposits = new HashMap<>();
    for (int i = 0; i < txs; i++) {
      byte[] body;
      byte[] wits;
      byte[] bodyId;
      if (delegate) {
        byte[] stakeSeed = stakeSeed(i);
        byte[] stakeVkey = Ed25519.derivePublicKey(stakeSeed);
        byte[] stakeHash = Blake2b.hash224(stakeVkey);
        stakeDeposits.put(Credential.keyHash(stakeHash), 2_000_000L);
        body = delegatingBody(inputTxId(i), 0, addr, INPUT_COIN - FEE, FEE, stakeHash);
        bodyId = Blake2b.hash256(body);
        wits = twoVkeyWitnessSet(vkey, SEED, stakeVkey, stakeSeed, bodyId);
      } else {
        body = conwayShapedBody(inputTxId(i), 0, addr, INPUT_COIN - FEE, FEE);
        bodyId = Blake2b.hash256(body);
        wits = vkeyWitnessSet(vkey, bodyId);
      }
      signed[i] = standaloneConwayTx(body, wits);
    }
    registeredStake = Set.copyOf(stakeDeposits.keySet());
    tip =
        new CertState(stakeDeposits, Map.of(), Map.of(HEX.formatHex(POOL), 0L), Map.of(), Map.of());

    mempool = freshMempool();
    int admitted = 0;
    for (byte[] tx : signed) {
      if (mempool.admit(tx) instanceof Mempool.Accepted) {
        admitted++;
      }
    }
    if (admitted != txs) {
      throw new IllegalStateException("fixture built only " + admitted + "/" + txs + " held txs");
    }
  }

  /**
   * A full-validation mempool at the Leios budget over the off-heap base. pparams enable the
   * fee/size rules; networkId=-1 skips the network checks (the fixture's testnet addresses are
   * otherwise fine). For the {@code delegate} shape the reward-account view and the certificate
   * state source answer as {@code LedgerStateTracker} does: only for what the pass asks about.
   */
  private Mempool freshMempool() {
    Mempool m = new Mempool(dualView, new ProtocolParams(44, 155_381), -1, LEIOS_MEMPOOL_BYTES);
    if (shape.equals("delegate")) {
      m.setRewardAccounts(
          new RewardAccountView() {
            @Override
            public Accounts lookup(java.util.Collection<Credential> credentials) {
              Set<Credential> queried = new LinkedHashSet<>(credentials);
              Map<Credential, Long> resolved = new HashMap<>();
              for (Credential c : queried) {
                if (registeredStake.contains(c)) {
                  resolved.put(c, 0L);
                }
              }
              return new Accounts(queried, resolved, 0);
            }

            @Override
            public long accountsVersion() {
              return 0;
            }
          });
      m.setCertStateSource(this::targetedSnapshot);
      m.requireCertState();
    }
    return m;
  }

  /**
   * The targeted projection {@code LedgerStateTracker.validationCertState} returns: the requested
   * credentials and pools that are registered at the tip, nothing else.
   */
  private CertState targetedSnapshot(
      java.util.Collection<Credential> credentials, java.util.Collection<String> poolIds) {
    Map<Credential, Long> stake = new HashMap<>();
    for (Credential c : credentials) {
      Long deposit = tip.stakeDeposits().get(c);
      if (deposit != null) {
        stake.put(c, deposit);
      }
    }
    Map<String, Long> pools = new HashMap<>();
    for (String p : poolIds) {
      Long deposit = tip.poolDeposits().get(p);
      if (deposit != null) {
        pools.put(p, deposit);
      }
    }
    return new CertState(stake, Map.of(), pools, Map.of(), Map.of());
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

  /**
   * The admission path: a fresh mempool admitting the whole held set one transaction at a time, the
   * burst a wallet migration or an airdrop produces. Each admission of a stateful transaction opens
   * a pass over everything already held, so this is where a per-admission O(held) term shows up as
   * a super-linear burst (NDC-4, PLAN 6.16: a delegation is such a transaction since the DELEG
   * membership rules).
   */
  @Benchmark
  public int admitBurst() {
    Mempool fresh = freshMempool();
    for (byte[] tx : signed) {
      fresh.admit(tx);
    }
    return fresh.size();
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

  /** Two vkey witnesses over the same body hash: the payment key and the delegating stake key. */
  private static byte[] twoVkeyWitnessSet(
      byte[] payVkey, byte[] paySeed, byte[] stakeVkey, byte[] stakeSeed, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeArrayHeader(2)
        .writeBytes(payVkey)
        .writeBytes(Ed25519.sign(paySeed, bodyId))
        .writeArrayHeader(2)
        .writeBytes(stakeVkey)
        .writeBytes(Ed25519.sign(stakeSeed, bodyId))
        .toByteArray();
  }

  /** A deterministic distinct Ed25519 seed for the stake key of held-tx {@code i}. */
  private static byte[] stakeSeed(int i) {
    byte[] material = new byte[36];
    System.arraycopy(SEED, 0, material, 0, 32);
    material[32] = (byte) (i >>> 24);
    material[33] = (byte) (i >>> 16);
    material[34] = (byte) (i >>> 8);
    material[35] = (byte) i;
    return Blake2b.hash256(material);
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
