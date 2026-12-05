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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CollateralFeeSource;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.CollateralFeeStore;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS44 (WS35 RCA): a phase-2-invalid transaction's fee income is its collateral balance resolved
 * from the UTxO, not the declared {@code total_collateral} (tx body key 17).
 *
 * <p>cardano-ledger {@code a8202cd7f3}: {@code Babbage/Rules/Utxo.hs:477-499} ({@code
 * updateUTxOState}, {@code Phase2Invalid}; Conway calls it from {@code Conway/Rules/Utxo.hs:255})
 * adds {@code collAdaBalance txBody utxoDel} to {@code utxosFees}, where {@code utxoDel} is the
 * collateral inputs restricted to the UTxO ({@code :492}) and {@code collAdaBalance} is their coin
 * minus the collateral-return coin ({@code Babbage/Collateral.hs:30-41}). Key 17 is only checked
 * equal when present ({@code Babbage/Rules/Utxo.hs:251,311-315}).
 *
 * <p>Each case folds one block through the production follow composition ({@link
 * NodeBootstrap#composeFollowSink}: the multi-fork UTxO sink over a real {@link SnapshotUtxoLsm},
 * wrapped in the {@code CollateralFeeRecorder} that writes the node's durable {@link
 * CollateralFeeStore}, then the σ {@link LedgerStateTracker} reading it) and checks the fee pot.
 * The boot replays (serial and parallel; the TRUST replay is the same driver) fold through the same
 * composite. A missing record quarantines σ and never throws.
 *
 * <p>Red before the fix: {@code logs/ws44-red.log} (the first three cases, with the pre-fix
 * composition; the store did not exist yet).
 */
final class Regression_ws44_collateral_fee_is_the_resolved_balance {

  private static final HexFormat HEX = HexFormat.of();
  private static final StakeSnapshot EMPTY_SNAPSHOT = new StakeSnapshot(Map.of(), Map.of());
  private static final Pots SEED_POTS = new Pots(100L, 1_000L, 50L);

  /**
   * Preprod tx {@code 6fa70eb3…de5c44} (slot 133476231, epoch 312), Koios {@code tx_cbor}: a
   * phase-2-invalid transaction ({@code is_valid = false}) with one collateral input and neither a
   * collateral return (key 16) nor {@code total_collateral} (key 17). Body fee 2368958.
   */
  private static final String PREPROD_TX_HEX =
      "84a700d90102818258206f3d575ed9bae6ec776534f98aa208b754d3622e99e92a68b8b5779fbf020bba000dd9"
          + "01028182582031bdd27a2b527a650b1a592dbb0639180a914565af1de77e0c71b43903272fdb0012d901"
          + "0281825820ec93e334e23088bca93c5f5780908e2243d689956b791d2702a635581b20d443000181a300"
          + "58391048c110051874a41ac63fae57fe61805dbe8156c3d8f456670a63f0376c6815423eb5c6a362208b"
          + "06783a789f9c4649f2efec01f11e15dcb4011a001e8480028201d8185835d87983d87981581c2e331da2"
          + "ded02f84510e5e26906e870401bb0a364751e29a674538a31a001e8480d879811b000003bb2cc3d80002"
          + "1a002425be0ed9010281581c2e331da2ded02f84510e5e26906e870401bb0a364751e29a674538a30b58"
          + "20c4e715978f77b36190565bcf5d749e942ecf2261f2d8506a8a94f22be461dbe5a200d9010282825820"
          + "75111dc85f44d2f8fe83a8b5ab1dfa7418d71ec09e22185fa4bd929a70d293f158404729fc556eeeb122"
          + "ffcabd0f5c24db7d32d7eeefb645ceeecc2d06a066657593f3292780ddf1d58fa07d79d1036ae62fd471"
          + "e4288370d6e34c053eab0230830e825820cf8f8aca9a8f6e58d4910276b13b51eba7ca0b3c43ae7636ad"
          + "522d01bdc97e8b58408056eb34a5265658981ec1e012dc5622b67bd2332cc077aabf1cae56a0b17f3b7a"
          + "2c4acc592aa7485fd1a324b7354747dd753ab682dbaed9eea50eddf1bcd50905a182000082d87980821a"
          + "008583b01b000000012a05f200f4f6";

  private static final String PREPROD_TX_ID =
      "6fa70eb3cb9d4df58b9014138cad0ebdb9b7986316115bb96faf7af0d4de5c44";

  /**
   * Its collateral input {@code 31bdd27a…3272fdb#0}, Koios {@code utxo_info}: 4441796 lovelace at
   * the base address {@code addr_test1qqe2t7v7…qwpewht} (payment {@code 32a5f99e…}, stake {@code
   * 6c681542…}), ada only.
   */
  private static final String PREPROD_COLLATERAL_TX =
      "31bdd27a2b527a650b1a592dbb0639180a914565af1de77e0c71b43903272fdb";

  private static final String PREPROD_COLLATERAL_ADDRESS =
      "0032a5f99e2c98c7d3351439130b29de43701a3d3e04fea321690b897c"
          + "6c6815423eb5c6a362208b06783a789f9c4649f2efec01f11e15dcb4";

  private static final long PREPROD_COLLATERAL_COIN = 4_441_796L;

  @Test
  void theRealPreprodTransactionForfeitsItsWholeCollateral(@TempDir Path dir) throws Exception {
    byte[] tx = HEX.parseHex(PREPROD_TX_HEX);
    ConwayTx.DecodedTransaction decoded = ConwayTx.decodeTransaction(tx);
    assertFalse(decoded.valid(), "the fixture is the phase-2-invalid transaction");
    assertArrayEquals(
        HEX.parseHex(PREPROD_TX_ID),
        ConwayTx.txId(decoded.rawBody()),
        "the fixture body hashes to the preprod tx id");
    assertEquals(2_368_958L, decoded.body().fee(), "body fee (not collected on the invalid arm)");
    assertFalse(decoded.body().collateral().totalPresent(), "no key 17");
    assertEquals(null, decoded.body().collateral().returnOutput(), "no key 16");

    Transaction.Input collateral = new Transaction.Input(HEX.parseHex(PREPROD_COLLATERAL_TX), 0);
    byte[] collateralOut = txOut(HEX.parseHex(PREPROD_COLLATERAL_ADDRESS), PREPROD_COLLATERAL_COIN);

    try (Fixture f = Fixture.open(dir, collateral, collateralOut)) {
      f.sink.applyBlock(point(10), invalidBlock(decoded.rawBody()));

      assertFalse(
          f.utxo.liveView().containsKey(collateral), "the UTxO sink consumed the collateral input");
      assertEquals(
          SEED_POTS.fees() + PREPROD_COLLATERAL_COIN,
          f.fees(),
          "upstream fee pot +4441796 (Koios tx_info.fee); the σ fold must accrue the resolved"
              + " collateral, not key 17");
    }
  }

  @Test
  void anEnterpriseCollateralInputIsResolvedFromTheUtxo(@TempDir Path dir) throws Exception {
    // An enterprise (no stake part) collateral input: the incremental stake index does not hold its
    // coin, so only the UTxO can answer.
    Transaction.Input collateral = new Transaction.Input(filled(32, 0x0C), 0);
    byte[] collateralOut = txOut(enterpriseAddress(0x21), 5_000_000L);
    byte[] body = invalidBody(collateral, null, null);

    try (Fixture f = Fixture.open(dir, collateral, collateralOut)) {
      f.sink.applyBlock(point(10), invalidBlock(body));

      assertFalse(f.utxo.liveView().containsKey(collateral), "collateral consumed");
      assertEquals(
          SEED_POTS.fees() + 5_000_000L, f.fees(), "collAdaBalance = the enterprise input's coin");
    }
  }

  @Test
  void aCollateralReturnIsSubtractedWhenKey17IsAbsent(@TempDir Path dir) throws Exception {
    // collAdaBalance = Σ collateral coin − the return coin (Babbage/Collateral.hs:36-41).
    Transaction.Input collateral = new Transaction.Input(filled(32, 0x0D), 0);
    byte[] collateralOut = txOut(enterpriseAddress(0x22), 7_000_000L);
    byte[] ret = txOut(enterpriseAddress(0x23), 2_500_000L);
    byte[] body = invalidBody(collateral, ret, null);

    try (Fixture f = Fixture.open(dir, collateral, collateralOut)) {
      f.sink.applyBlock(point(10), invalidBlock(body));

      Transaction.Input returned = new Transaction.Input(ConwayTx.txId(body), 0);
      assertTrue(f.utxo.liveView().containsKey(returned), "the return output is created");
      assertEquals(
          SEED_POTS.fees() + 4_500_000L, f.fees(), "7000000 collateral − 2500000 returned");
    }
  }

  @Test
  void aDeclaredTotalCollateralAgreesWithTheResolvedBalance(@TempDir Path dir) throws Exception {
    // (+) Control: key 17 present and equal to the balance (Babbage/Rules/Utxo.hs:251 part 6).
    Transaction.Input collateral = new Transaction.Input(filled(32, 0x0E), 0);
    byte[] collateralOut = txOut(enterpriseAddress(0x24), 7_000_000L);
    byte[] ret = txOut(enterpriseAddress(0x25), 2_500_000L);
    byte[] body = invalidBody(collateral, ret, 4_500_000L);

    try (Fixture f = Fixture.open(dir, collateral, collateralOut)) {
      f.sink.applyBlock(point(10), invalidBlock(body));

      assertEquals(SEED_POTS.fees() + 4_500_000L, f.fees(), "key 17 == collAdaBalance");
    }
  }

  @Test
  void aCollateralInputCreatedEarlierInTheBlockIsResolvedFromTheBlock(@TempDir Path dir)
      throws Exception {
    // Transactions apply in order: tx 0 creates an output that tx 1 (phase-2-invalid) uses as its
    // collateral. The parent UTxO does not hold it; the block does.
    Transaction.Input funding = new Transaction.Input(filled(32, 0x0F), 0);
    byte[] spendFunding = validBody(funding, txOut(enterpriseAddress(0x26), 6_000_000L));
    Transaction.Input created = new Transaction.Input(ConwayTx.txId(spendFunding), 0);
    byte[] invalid = invalidBody(created, null, null);

    try (Fixture f = Fixture.open(dir, funding, txOut(enterpriseAddress(0x27), 9_000_000L))) {
      long before = f.fees();
      f.sink.applyBlock(point(10), block(List.of(spendFunding, invalid), 1));

      assertEquals(
          before + 170_000L + 6_000_000L,
          f.fees(),
          "tx 0's fee plus tx 1's collateral, resolved from tx 0's output");
      assertEquals(0, f.partial(), "nothing quarantined");
    }
  }

  @Test
  void theBootReplaysRecordThroughTheSameComposite(@TempDir Path dir) throws Exception {
    // SettledSinkReplay (serial) and ParallelSettledReplay (the default; also the TRUST replay's
    // driver) fold the local chain through this composite, the parallel one via applyDecoded.
    Transaction.Input collateral = new Transaction.Input(filled(32, 0x10), 0);
    byte[] collateralOut = txOut(enterpriseAddress(0x28), 3_000_000L);
    byte[] invalid = invalidBody(collateral, null, null);
    byte[] blockBytes = invalidBlock(invalid);

    for (boolean parallel : new boolean[] {false, true}) {
      Path run = dir.resolve(parallel ? "parallel" : "serial");
      try (Fixture f = Fixture.open(run, collateral, collateralOut);
          ChainDb db = new ChainDb(new ImmutableDb(run.resolve("immutable")), 2160)) {
        db.addBlock(
            new ChainDb.Block(0, 10, point(10).hash(), point(1).hash(), header(), blockBytes));
        long folded =
            parallel
                ? ParallelSettledReplay.rebuild(db, f.sink, point(1))
                : SettledSinkReplay.rebuild(db, f.sink, point(1));

        assertEquals(1L, folded, (parallel ? "parallel" : "serial") + " replay folds the block");
        assertEquals(
            SEED_POTS.fees() + 3_000_000L,
            f.fees(),
            (parallel ? "parallel" : "serial") + " replay accrues the resolved collateral");
        assertEquals(
            3_000_000L,
            f.store.fee(point(10).hash(), ConwayTx.txId(invalid)).orElseThrow(),
            "and records it for the σ-only folds");
      }
    }
  }

  @Test
  void aMissingRecordQuarantinesAndNeverThrows(@TempDir Path dir) throws Exception {
    // The composition without the recorder: σ finds no record. It must not guess (no key 17
    // here, and key 17 is not read anyway), must not throw even under the opt-in fold ENFORCE
    // posture, and must quarantine via the census the forge veto and the mempool gate read.
    Transaction.Input collateral = new Transaction.Input(filled(32, 0x11), 0);
    byte[] collateralOut = txOut(enterpriseAddress(0x29), 5_000_000L);

    try (Fixture f = Fixture.open(dir, collateral, collateralOut, false)) {
      f.tracker.setFoldFailureEnforce(true);
      f.sink.applyBlock(point(10), invalidBlock(invalidBody(collateral, null, 5_000_000L)));

      assertEquals(10L, f.tracker.appliedPoint().orElseThrow().slot(), "the block commits");
      assertEquals(SEED_POTS.fees(), f.fees(), "no fee is guessed");
      assertEquals(1, f.partial(), "the missing record is counted");
      assertFalse(f.tracker.sigmaDependentStateReady(), "σ-dependent decisions are quarantined");
    }
  }

  @Test
  void anUnresolvableCollateralInputIsNotRecordedAndQuarantines(@TempDir Path dir)
      throws Exception {
    // The collateral input is not in bean's UTxO: a block the network accepted cannot do that
    // (validateBadInputsUTxO), so bean's UTxO is wrong. The recorder records nothing; σ
    // quarantines.
    Transaction.Input seeded = new Transaction.Input(filled(32, 0x12), 0);
    Transaction.Input missing = new Transaction.Input(filled(32, 0x13), 0);

    try (Fixture f = Fixture.open(dir, seeded, txOut(enterpriseAddress(0x2A), 1_000_000L))) {
      f.sink.applyBlock(point(10), invalidBlock(invalidBody(missing, null, null)));

      assertEquals(10L, f.tracker.appliedPoint().orElseThrow().slot(), "the block commits");
      assertEquals(SEED_POTS.fees(), f.fees(), "no fee is guessed");
      assertEquals(0, f.store.blockCount(), "nothing recorded");
      assertEquals(1, f.partial(), "σ quarantines");
    }
  }

  // ---------------------------------------------------------------------------------------------

  /** The production follow composition over a one-entry snapshot UTxO and a pot-seeded σ. */
  private static final class Fixture implements AutoCloseable {
    final SnapshotUtxoLsm utxo;
    final LedgerStateTracker tracker;
    final BlockSink sink;
    final CollateralFeeStore store;
    private final AutoCloseable[] toClose;

    private Fixture(
        SnapshotUtxoLsm utxo,
        LedgerStateTracker tracker,
        BlockSink sink,
        CollateralFeeStore store,
        AutoCloseable[] close) {
      this.utxo = utxo;
      this.tracker = tracker;
      this.sink = sink;
      this.store = store;
      this.toClose = close;
    }

    static Fixture open(Path dir, Transaction.Input seeded, byte[] seededOut) throws Exception {
      return open(dir, seeded, seededOut, true);
    }

    /**
     * {@code recording = false}: the composition without the record, σ still wired to the store.
     */
    static Fixture open(Path dir, Transaction.Input seeded, byte[] seededOut, boolean recording)
        throws Exception {
      LedgerPoint base = point(1);
      RawUtxoStore raw =
          RawUtxoStore.build(
              dir.resolve("base"),
              List.of(new RawUtxoStore.Entry(seeded.txId(), seeded.index(), seededOut)).iterator());
      LsmUtxoStore overlay =
          LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
      SnapshotUtxoLsm lsm = new SnapshotUtxoLsm(null, 0, raw, overlay, base, 16, 8, null);
      MultiForkUtxoSink forkSink =
          new MultiForkUtxoSink(new MultiForkUtxo(lsm.settledBacking(), "main"), "main", lsm, base);
      LedgerState state = new LedgerState();
      state.seedPots(SEED_POTS);
      state.seedSnapshots(EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, EMPTY_SNAPSHOT, 300L);
      LedgerStateTracker tracker = new LedgerStateTracker(state);
      CollateralFeeStore store = CollateralFeeStore.open(dir.resolve("collateral-fees"));
      tracker.setCollateralFeeSource(CollateralFeeSource.of(store));
      BlockSink sink =
          NodeBootstrap.composeFollowSink(
              lsm,
              forkSink,
              null,
              null,
              null,
              tracker,
              null,
              null,
              null,
              null,
              recording ? store : null);
      return new Fixture(lsm, tracker, sink, store, new AutoCloseable[] {store, overlay, raw});
    }

    int partial() {
      return (int) tracker.sigmaFoldCensus().partial();
    }

    long fees() {
      return tracker.ledgerState().pots().orElseThrow().fees();
    }

    @Override
    public void close() throws Exception {
      for (AutoCloseable c : toClose) {
        c.close();
      }
    }
  }

  /**
   * {@code {0: [spend], 1: [], 2: fee, 13: [collateral], 16?: return, 17?: total}} — a transaction
   * whose only effect when phase-2-invalid is its collateral.
   */
  private static byte[] invalidBody(
      Transaction.Input collateral, byte[] collateralReturn, Long totalCollateral) {
    int entries = 4 + (collateralReturn != null ? 1 : 0) + (totalCollateral != null ? 1 : 0);
    CborWriter w =
        new CborWriter()
            .writeMapHeader(entries)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x7F))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(170_000L)
            .writeUInt(13)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(collateral.txId())
            .writeUInt(collateral.index());
    if (collateralReturn != null) {
      w.writeUInt(16).writeEncoded(collateralReturn);
    }
    if (totalCollateral != null) {
      w.writeUInt(17).writeUInt(totalCollateral);
    }
    return w.toByteArray();
  }

  /** {@code {0: [spend], 1: [out], 2: 170000}} — a valid transaction with one output. */
  private static byte[] validBody(Transaction.Input spend, byte[] out) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(spend.txId())
        .writeUInt(spend.index())
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(out)
        .writeUInt(2)
        .writeUInt(170_000L)
        .toByteArray();
  }

  /** A Conway block of {@code bodies} whose {@code invalid_transactions} is {@code [invalidIx]}. */
  private static byte[] block(List<byte[]> bodies, int invalidIx) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header())
            .writeArrayHeader(bodies.size());
    for (byte[] b : bodies) {
      w.writeEncoded(b);
    }
    w.writeArrayHeader(bodies.size());
    for (int i = 0; i < bodies.size(); i++) {
      w.writeMapHeader(0);
    }
    return w.writeMapHeader(0).writeArrayHeader(1).writeUInt(invalidIx).toByteArray();
  }

  /** A Conway block whose single transaction is listed in {@code invalid_transactions}. */
  private static byte[] invalidBlock(byte[] body) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header())
        .writeArrayHeader(1)
        .writeEncoded(body)
        .writeArrayHeader(1)
        .writeMapHeader(0) // witness set (the folds do not read it)
        .writeMapHeader(0) // auxiliary data
        .writeArrayHeader(1)
        .writeUInt(0) // invalid_transactions = [0]
        .toByteArray();
  }

  private static byte[] header() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(10)
        .writeBytes(new byte[32])
        .writeBytes(filled(32, 0x31))
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }

  /** A post-Alonzo ada-only output {@code {0: address, 1: coin}}. */
  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] enterpriseAddress(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60; // enterprise, key payment, testnet
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, (int) (0xA0 + slot)));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
