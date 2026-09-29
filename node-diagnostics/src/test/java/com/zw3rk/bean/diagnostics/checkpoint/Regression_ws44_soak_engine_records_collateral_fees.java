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
package com.zw3rk.bean.diagnostics.checkpoint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS44: the real-db VERIFY soak engine folds a fresh σ beside the overlay and σ-only shadows
 * restored from checkpoints — the offline twin of the live composite and the settled checkpointer.
 * Both halves need each phase-2-invalid transaction's forfeited collateral, which only the overlay
 * can resolve. The engine records it from the overlay and every σ it folds reads it.
 */
final class Regression_ws44_soak_engine_records_collateral_fees {

  private static final byte[] COLLATERAL_TX = filled(32, 0x0C);
  private static final long COLLATERAL = 5_000_000L;

  @Test
  void theFreshSigmaAccruesTheForfeitedCollateral(@TempDir Path dir) throws Exception {
    LedgerPoint snapshot = new LedgerPoint(100, hash(0));
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
        RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(new RawUtxoStore.Entry(COLLATERAL_TX, 0, txOut(COLLATERAL))).iterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      db.addBlock(new ChainDb.Block(0, 110, hash(1), hash(0), header(), invalidBlock()));
      SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(null, 0, base, overlay, snapshot, 16, 8, null);
      LedgerStateTracker fresh = sigma();

      LedgerCheckpointSoakEngine.run(
          db,
          utxo,
          fresh,
          new GovernanceTracker(),
          EpochSchedule.forNetwork("preview"),
          snapshot,
          dir.resolve("work"),
          (validated, overlayAtBoundary) -> {
            throw new AssertionError("no boundary in this chain");
          },
          LedgerCheckpointSoakEngine.Config.defaults(),
          new PrintStream(new ByteArrayOutputStream()));

      assertEquals(
          50L + COLLATERAL,
          fresh.ledgerState().pots().orElseThrow().fees(),
          "the fresh σ accrued the collateral the overlay resolved");
      assertTrue(fresh.sigmaFoldCensus().clean(), "and is not quarantined");
    }
  }

  private static LedgerStateTracker sigma() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedPots(new Pots(100L, 1_000L, 50L));
    ls.seedSnapshots(empty, empty, empty, 0L);
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  /** One transaction, listed in {@code invalid_transactions}, pledging the base output. */
  private static byte[] invalidBlock() {
    byte[] body =
        new CborWriter()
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
            .writeBytes(COLLATERAL_TX)
            .writeUInt(0)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header())
        .writeArrayHeader(1)
        .writeEncoded(body)
        .writeArrayHeader(1)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(1)
        .writeUInt(0)
        .toByteArray();
  }

  private static byte[] txOut(long coin) {
    byte[] address = new byte[29];
    address[0] = 0x60;
    Arrays.fill(address, 1, 29, (byte) 0x21);
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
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
    h[31] = (byte) 0xE0;
    return h;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
