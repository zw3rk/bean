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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.CollateralFeeSource;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.CollateralFeeStore;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS44: a from-genesis boot rebuilds σ by folding the whole local chain through σ alone ({@link
 * FromGenesisCertStateReplay}); the UTxO overlay is durable and is not re-folded. That fold has no
 * UTxO to resolve a phase-2-invalid transaction's collateral, so it reads the per-block record. A
 * node whose chain predates the record has none: σ would quarantine at the first such transaction
 * on every boot.
 */
final class Regression_ws44_from_genesis_rebuild_backfills_the_collateral_record {

  private static final byte[] GENESIS_TX = filled(32, 0x0C);
  private static final long COLLATERAL = 5_000_000L;
  private static final long SEED_FEES = 50L;

  @Test
  void aStoreTheChainPredatesIsBackfilledOnceThenReadOnEveryLaterBoot(@TempDir Path dir)
      throws Exception {
    Path scratch = dir.resolve("collateral-fee-backfill.tmp");
    try (ChainDb db = chain(dir.resolve("chain"));
        RawUtxoStore genesis = genesisBase(dir);
        CollateralFeeStore store = CollateralFeeStore.open(dir.resolve("collateral-fees"))) {
      // Boot 1: the store is new, the chain is not — the one-time composite re-fold.
      LedgerStateTracker sigma = sigma();
      sigma.setCollateralFeeSource(CollateralFeeSource.of(store));
      rebuild(db, sigma, store, genesis, scratch);

      assertEquals(200L, sigma.appliedPoint().orElseThrow().slot(), "fixture: σ at the tip");
      assertEquals(
          SEED_FEES + COLLATERAL,
          sigma.ledgerState().pots().orElseThrow().fees(),
          "the rebuilt fee pot holds the forfeited collateral");
      assertTrue(sigma.sigmaFoldCensus().clean(), "and σ is not quarantined");
      assertTrue(store.completeFromGenesis(), "the backfill completed the record");
      assertFalse(Files.exists(scratch), "the scratch UTxO is gone");
    }
    try (ChainDb db = chain(dir.resolve("chain2"));
        CollateralFeeStore store = CollateralFeeStore.open(dir.resolve("collateral-fees"))) {
      // Boot 2: the σ-only rebuild reads the durable record; no UTxO base is even offered.
      LedgerStateTracker sigma = sigma();
      sigma.setCollateralFeeSource(CollateralFeeSource.of(store));
      rebuild(db, sigma, store, null, scratch);

      assertEquals(SEED_FEES + COLLATERAL, sigma.ledgerState().pots().orElseThrow().fees());
      assertTrue(sigma.sigmaFoldCensus().clean());
    }
  }

  @Test
  void withoutABaseToBackfillFromSigmaQuarantinesAndTheBootGoesOn(@TempDir Path dir) {
    try (ChainDb db = chain(dir.resolve("chain"));
        CollateralFeeStore store = CollateralFeeStore.open(dir.resolve("collateral-fees"))) {
      LedgerStateTracker sigma = sigma();
      sigma.setCollateralFeeSource(CollateralFeeSource.of(store));
      sigma.setFoldFailureEnforce(true); // not even the opt-in ENFORCE posture may throw here

      rebuild(db, sigma, store, null, dir.resolve("scratch"));

      assertEquals(200L, sigma.appliedPoint().orElseThrow().slot(), "σ still reaches the tip");
      assertEquals(SEED_FEES, sigma.ledgerState().pots().orElseThrow().fees(), "nothing guessed");
      assertEquals(1L, sigma.sigmaFoldCensus().partial(), "the missing record quarantines σ");
      assertFalse(store.completeFromGenesis(), "the next boot still backfills");
    }
  }

  @Test
  void aColdBootIsCompleteByConstruction(@TempDir Path dir) {
    try (ChainDb empty = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1);
        CollateralFeeStore store = CollateralFeeStore.open(dir.resolve("collateral-fees"))) {
      rebuild(empty, sigma(), store, null, dir.resolve("scratch"));
      assertTrue(store.completeFromGenesis(), "the live UTxO sink records from genesis on");
    }
  }

  private static void rebuild(
      ChainDb db,
      LedgerStateTracker sigma,
      CollateralFeeStore store,
      RawUtxoStore genesis,
      Path scratch) {
    SnapshotBoot.rebuildFromGenesisCertState(
        db,
        sigma,
        null,
        NodeConfig.LeiosWire.NONE,
        NetworkTarget.resolve("preview"),
        List.of(),
        store,
        genesis,
        0,
        scratch);
  }

  private static RawUtxoStore genesisBase(Path dir) throws Exception {
    return RawUtxoStore.build(
        dir.resolve("genesis-base"),
        List.of(new RawUtxoStore.Entry(GENESIS_TX, 0, genesisOut())).iterator());
  }

  // ---------------------------------------------------------------------------------------------

  static LedgerStateTracker sigma() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedPots(new Pots(100L, 1_000L, SEED_FEES));
    ls.seedSnapshots(empty, empty, empty, 0L);
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  /** Block 0 at slot 100 spends nothing; block 1 at slot 200 forfeits the genesis output. */
  static ChainDb chain(Path dir) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1);
    db.addBlock(new ChainDb.Block(0, 100, hash(1), hash(0), header(), block(List.of(), false)));
    db.addBlock(
        new ChainDb.Block(1, 200, hash(2), hash(1), header(), block(List.of(invalidBody()), true)));
    db.awaitSettled();
    return db;
  }

  /** The genesis output the invalid transaction pledges: an enterprise address, ada only. */
  static byte[] genesisOut() {
    byte[] address = new byte[29];
    address[0] = 0x60;
    Arrays.fill(address, 1, 29, (byte) 0x21);
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(COLLATERAL)
        .toByteArray();
  }

  static byte[] genesisTx() {
    return GENESIS_TX.clone();
  }

  /** {@code {0: [], 1: [], 2: 170000, 13: [genesis#0]}} — no key 16, no key 17. */
  private static byte[] invalidBody() {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(170_000L)
        .writeUInt(13)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(GENESIS_TX)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] block(List<byte[]> bodies, boolean firstInvalid) {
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
    w.writeMapHeader(0);
    if (firstInvalid) {
      w.writeArrayHeader(1).writeUInt(0);
    } else {
      w.writeArrayHeader(0);
    }
    return w.toByteArray();
  }

  private static byte[] header() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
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

  private static byte[] hash(long n) {
    byte[] h = new byte[32];
    h[0] = (byte) n;
    h[31] = (byte) 0xF0;
    return h;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
