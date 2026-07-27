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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.WitnessSet.Redeemer;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ColumnFamilyOptions;
import org.rocksdb.DBOptions;
import org.rocksdb.RocksDB;
import org.rocksdb.RocksDBException;

/**
 * {@link RocksDbReadView} must be a byte-faithful, read-only mirror of a {@link
 * RocksDbIndex}-written store — the whole {@link QueryIndex} surface identical to an in-memory fold
 * of the same chain — and it must coexist with the live writer (secondary mode, no lock contention;
 * ADR-0037/ADR-0039). It must also expose the precomputed {@code ASSET_HOLDER_COUNT} projection the
 * CNT emit reads and refuse that path when the projection is stale.
 */
final class RocksDbReadViewTest {

  private static final byte[] ADDR_A = Fixtures.baseAddress(0x01, 0x02);
  private static final byte[] ADDR_B = Fixtures.baseAddress(0x03, 0x04);
  private static final byte[] ADDR_C = Fixtures.baseAddress(0x05, 0x06);
  private static final AssetId BEAN = Fixtures.asset(0x0A, "BEAN");
  private static final MultiAsset FIVE_BEAN = Fixtures.oneAsset(BEAN, 5);
  private static final byte[] INLINE_DATUM = new byte[] {(byte) 0xd8, 0x79, (byte) 0x80};
  private static final byte[] WITNESS_DATUM = new byte[] {(byte) 0x82, 0x01, 0x02};
  private static final byte[] REDEEMER = new byte[] {0x44, 0x45, 0x46};

  private static final IndexPoint A = Fixtures.point(100, 0xA1);
  private static final IndexPoint B = Fixtures.point(200, 0xB2);
  private static final IndexPoint C = Fixtures.point(300, 0xC3);

  @Test
  void readOnlyViewMirrorsAnInMemoryFoldOfTheSameChain(@TempDir Path dir) throws IOException {
    InMemoryIndex heap = new InMemoryIndex();
    applyCanonicalChain(heap);

    Path store = dir.resolve("store");
    try (RocksDbIndex rocks = RocksDbIndex.open(store)) {
      applyCanonicalChain(rocks);
    }

    try (RocksDbReadView view = RocksDbReadView.openReadOnly(store)) {
      assertEquals(RocksDbReadView.Mode.READ_ONLY, view.mode());
      assertReadViewMatches(heap, view);
      assertTrue(
          view.holderProjectionReady(), "live-applied store has a current holder projection");
      // The precomputed projection the CNT emit reads: BEAN is held by ADDR_A + ADDR_B ⇒ 2.
      assertEquals(
          2L, view.assetHolderCount(KalxasFixtures.asset(BEAN)), "precomputed holder count");
      assertEquals(
          AssetAnalytics.holderCount(heap, KalxasFixtures.asset(BEAN)),
          Math.toIntExact(view.assetHolderCount(KalxasFixtures.asset(BEAN))),
          "precomputed holder count equals the derived count");
    }
  }

  @Test
  void forEachPositiveAssetYieldsPrecomputedSupplyHolderAndFirstMint(@TempDir Path dir)
      throws IOException {
    Path store = dir.resolve("store");
    try (RocksDbIndex rocks = RocksDbIndex.open(store)) {
      applyCanonicalChain(rocks);
    }

    List<String> seen = new ArrayList<>();
    try (RocksDbReadView view = RocksDbReadView.openReadOnly(store)) {
      view.forEachPositiveAsset(
          (asset, supply, holderCount, firstMintSlot) ->
              seen.add(
                  hex(asset.policyId())
                      + "/"
                      + hex(asset.assetName())
                      + " supply="
                      + supply
                      + " holders="
                      + holderCount
                      + " firstMint="
                      + firstMintSlot.orElse(-1L)));
    }
    // Only BEAN has positive supply (minted 5 in block B); it is held by two addresses.
    assertEquals(
        List.of(
            hex(BEAN.policyId())
                + "/"
                + hex(BEAN.assetName())
                + " supply=5 holders=2 firstMint="
                + B.slot()),
        seen);
  }

  @Test
  void checkpointOpensAFrozenReadOnlySnapshot(@TempDir Path dir) throws IOException {
    InMemoryIndex heap = new InMemoryIndex();
    applyCanonicalChain(heap);

    Path store = dir.resolve("store");
    Path checkpoint = dir.resolve("frozen");
    try (RocksDbIndex rocks = RocksDbIndex.open(store)) {
      applyCanonicalChain(rocks);
      // Freeze the tip on the live writer (ADR-0039 §5.2) — the independent snapshot the export
      // opens read-only with no writer-lock conflict.
      rocks.checkpoint(checkpoint);
    }

    try (RocksDbReadView view = RocksDbReadView.openCheckpoint(checkpoint)) {
      assertEquals(RocksDbReadView.Mode.CHECKPOINT, view.mode());
      view.catchUp(); // frozen tip ⇒ no-op; must not throw
      assertReadViewMatches(heap, view);
      assertTrue(view.holderProjectionReady(), "checkpoint carries a current holder projection");
      assertEquals(
          2L,
          view.assetHolderCount(KalxasFixtures.asset(BEAN)),
          "precomputed holder count from the frozen tip");
    }
  }

  @Test
  void secondaryCoexistsWithALiveWriterHoldingTheExclusiveLock(@TempDir Path dir)
      throws IOException {
    Path store = dir.resolve("store");
    Path secondary = dir.resolve("secondary");

    // Commit the settled chain, then reopen a live writer that holds RocksDB's exclusive
    // single-writer lock — the state a running serving node is in when the export needs to read the
    // store (ADR-0037 §Forces). This is the settled-export coexistence case: the store is fully
    // built (flushed to SSTs + manifest) before the export opens its read-only follower.
    try (RocksDbIndex writer = RocksDbIndex.open(store)) {
      writer.apply(blockA());
      writer.apply(blockB());
    }

    try (RocksDbIndex live = RocksDbIndex.open(store)) {
      // The core ADR-0037 blocker this clears: opening a secondary must NOT contend for the
      // exclusive writer lock the live node holds — RocksDB.open() here would fail with a lock
      // error; openAsSecondary does not.
      try (RocksDbReadView view = RocksDbReadView.openSecondary(store, secondary)) {
        assertEquals(RocksDbReadView.Mode.SECONDARY, view.mode());
        view.catchUp(); // replays the primary's committed MANIFEST; must not throw
        assertEquals(Optional.of(B), view.tip(), "secondary reads the committed writer tip");
        assertEquals(
            BigInteger.valueOf(5),
            view.assetSupply(KalxasFixtures.asset(BEAN)),
            "secondary sees the mint");
        assertEquals(
            2L,
            view.assetHolderCount(KalxasFixtures.asset(BEAN)),
            "secondary sees the holder projection");
      }
    }
  }

  @Test
  void holderProjectionReportedStaleWhenBuiltWithoutFinishSettledBackfill(@TempDir Path dir)
      throws IOException {
    Path store = dir.resolve("store");
    try (RocksDbIndex rocks = RocksDbIndex.open(store)) {
      // Settled backfill WITHOUT finishSettledBackfill leaves the holder projection uninitialized.
      rocks.applySettled(blockA());
      rocks.applySettled(blockB());
    }

    try (RocksDbReadView view = RocksDbReadView.openReadOnly(store)) {
      assertFalse(
          view.holderProjectionReady(), "no finishSettledBackfill ⇒ projection not current");
      // Scalar reads that do not need the holder projection still work.
      assertEquals(BigInteger.valueOf(5), view.assetSupply(KalxasFixtures.asset(BEAN)));
      // But the CNT co-scan must refuse rather than emit zero holders.
      IllegalStateException ex =
          assertThrows(
              IllegalStateException.class, () -> view.forEachPositiveAsset((a, s, h, f) -> {}));
      assertTrue(ex.getMessage().contains("holder projection is not current"), ex.getMessage());
    }
  }

  @Test
  void finishedSettledBackfillReportsProjectionReady(@TempDir Path dir) throws IOException {
    Path store = dir.resolve("store");
    try (RocksDbIndex rocks = RocksDbIndex.open(store)) {
      rocks.applySettled(blockA());
      rocks.applySettled(blockB());
      rocks.finishSettledBackfill();
    }
    try (RocksDbReadView view = RocksDbReadView.openReadOnly(store)) {
      assertTrue(view.holderProjectionReady());
      assertEquals(2L, view.assetHolderCount(KalxasFixtures.asset(BEAN)));
    }
  }

  @Test
  void schemaVersionDriftFailsTheOpenLoudly(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("store");
    try (RocksDbIndex rocks = RocksDbIndex.open(store)) {
      applyCanonicalChain(rocks);
    }
    corruptMetaSchema(store, RocksDbSchema.SCHEMA_VERSION + 99);

    IllegalStateException ex =
        assertThrows(IllegalStateException.class, () -> RocksDbReadView.openReadOnly(store));
    assertTrue(ex.getMessage().contains("schema mismatch"), ex.getMessage());
  }

  // ---- equivalence assertion (a QueryIndex mirror of the in-memory fold) -----------------------

  private static void assertReadViewMatches(InMemoryIndex expected, RocksDbReadView actual) {
    assertEquals(expected.tip(), actual.tip(), "tip");
    assertEquals(expected.matchCount(), actual.matchCount(), "matchCount");
    assertEquals(asSet(expected.allMatches()), asSet(actual.allMatches()), "allMatches");
    assertEquals(asSet(expected.mintedAssets()), asSet(actual.mintedAssets()), "mintedAssets");
    assertEquals(
        AssetAnalytics.leaderboard(expected, AssetAnalytics.Ranking.TOP_SUPPLY, 10),
        AssetAnalytics.leaderboard(actual, AssetAnalytics.Ranking.TOP_SUPPLY, 10),
        "topSupply");
    assertEquals(
        AssetAnalytics.leaderboard(expected, AssetAnalytics.Ranking.MOST_HOLDERS, 10),
        AssetAnalytics.leaderboard(actual, AssetAnalytics.Ranking.MOST_HOLDERS, 10),
        "mostHolders");

    for (OutputRef ref :
        List.of(
            new OutputRef(Fixtures.txId(0x10), 0),
            new OutputRef(Fixtures.txId(0x10), 1),
            new OutputRef(Fixtures.txId(0x20), 0),
            new OutputRef(Fixtures.txId(0x30), 0))) {
      assertEquals(expected.getMatch(ref), actual.getMatch(ref), "getMatch " + ref);
    }

    for (byte[] address : List.of(ADDR_A, ADDR_B, ADDR_C)) {
      assertEquals(
          asSet(expected.matchesByAddress(address)),
          asSet(actual.matchesByAddress(address)),
          "byAddress");
    }
    assertEquals(
        asSet(expected.matchesByPaymentCredential(Credential.keyHash(Fixtures.hash28(0x01)))),
        asSet(actual.matchesByPaymentCredential(Credential.keyHash(Fixtures.hash28(0x01)))),
        "byPaymentCredential");
    assertEquals(
        asSet(expected.matchesByStakeCredential(Credential.keyHash(Fixtures.hash28(0x04)))),
        asSet(actual.matchesByStakeCredential(Credential.keyHash(Fixtures.hash28(0x04)))),
        "byStakeCredential");
    assertEquals(
        asSet(expected.matchesByAsset(KalxasFixtures.asset(BEAN))),
        asSet(actual.matchesByAsset(KalxasFixtures.asset(BEAN))),
        "byAsset");
    assertEquals(
        asSet(expected.matchesByPolicy(BEAN.policyId())),
        asSet(actual.matchesByPolicy(BEAN.policyId())),
        "byPolicy");

    for (int txFill : List.of(0x10, 0x20, 0x30)) {
      byte[] txId = Fixtures.txId(txFill);
      assertEquals(asSet(expected.createdBy(txId)), asSet(actual.createdBy(txId)), "createdBy");
      assertEquals(asSet(expected.spentBy(txId)), asSet(actual.spentBy(txId)), "spentBy");
      assertEquals(expected.tx(txId), actual.tx(txId), "tx");
    }

    assertEquals(expected.metadata(A.slot()), actual.metadata(A.slot()), "metadata A");
    assertDatumEquals(
        expected.datum(Blake2b.hash256(INLINE_DATUM)), actual.datum(Blake2b.hash256(INLINE_DATUM)));
    assertDatumEquals(
        expected.datum(Blake2b.hash256(WITNESS_DATUM)),
        actual.datum(Blake2b.hash256(WITNESS_DATUM)));
    WitnessSet.PlutusScript script =
        Fixtures.plutusScript(WitnessSet.PlutusScript.Language.V2, 0x55);
    assertEquals(
        expected.script(script.scriptHash()), actual.script(script.scriptHash()), "script");
    assertEquals(
        expected.assetSupply(KalxasFixtures.asset(BEAN)),
        actual.assetSupply(KalxasFixtures.asset(BEAN)),
        "assetSupply");
    assertEquals(
        expected.assetFirstMintSlot(KalxasFixtures.asset(BEAN)),
        actual.assetFirstMintSlot(KalxasFixtures.asset(BEAN)),
        "assetFirstMintSlot");
    assertEquals(
        OptionalLong.of(B.slot()),
        actual.assetFirstMintSlot(KalxasFixtures.asset(BEAN)),
        "firstMint is block B");
  }

  // ---- canonical chain (mirrors RocksDbIndexTest: mint, holders, spend, datum, script) ----------

  private static void applyCanonicalChain(LiveIndex index) {
    index.apply(blockA());
    index.apply(blockB());
    index.apply(blockC());
  }

  private static IngestBlock blockA() {
    WitnessSet.PlutusScript script =
        Fixtures.plutusScript(WitnessSet.PlutusScript.Language.V2, 0x55);
    WitnessSet witnesses =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(script),
            List.of(),
            List.of(WITNESS_DATUM),
            List.of());
    Transaction create =
        Fixtures.tx(
            0x10,
            List.of(),
            List.of(
                Fixtures.datumOut(
                    ADDR_A, 1_000_000L, new Transaction.Output.OutputDatum(null, INLINE_DATUM)),
                Fixtures.assetOut(ADDR_B, 2_000_000L, FIVE_BEAN)));
    return new IngestBlock(
        A, 1, List.of(Fixtures.btx(create, witnesses, new byte[] {(byte) 0xA1, 0x01}, true)));
  }

  private static IngestBlock blockB() {
    WitnessSet witnesses =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(new Redeemer(Redeemer.Tag.SPEND, 0, new byte[0], REDEEMER, 0L, 0L)));
    Transaction spendAndMint =
        Fixtures.txMint(
            0x20,
            List.of(Fixtures.input(0x10, 0)),
            List.of(Fixtures.assetOut(ADDR_A, 3_000_000L, FIVE_BEAN)),
            FIVE_BEAN);
    return new IngestBlock(
        B, 2, List.of(Fixtures.btx(spendAndMint, witnesses, new byte[] {(byte) 0xA1, 0x02}, true)));
  }

  private static IngestBlock blockC() {
    Transaction create = Fixtures.tx(0x30, List.of(), List.of(Fixtures.adaOut(ADDR_C, 4_000_000L)));
    return new IngestBlock(
        C,
        3,
        List.of(Fixtures.btx(create, Fixtures.emptyWits(), new byte[] {(byte) 0xA1, 0x03}, true)));
  }

  // ---- helpers ---------------------------------------------------------------------------------

  private static void corruptMetaSchema(Path dir, int badVersion) throws RocksDBException {
    RocksDB.loadLibrary();
    List<ColumnFamilyHandle> handles = new ArrayList<>();
    try (DBOptions dbOptions = new DBOptions().setCreateIfMissing(false);
        ColumnFamilyOptions cfOptions = new ColumnFamilyOptions()) {
      List<ColumnFamilyDescriptor> descriptors = new ArrayList<>();
      for (byte[] name : RocksDbSchema.columnFamilyNames()) {
        descriptors.add(new ColumnFamilyDescriptor(name, cfOptions));
      }
      RocksDB db = RocksDB.open(dbOptions, dir.toString(), descriptors, handles);
      try {
        // handles[0] = DEFAULT, handles[1] = the "meta" column family (first Cf constant).
        db.put(
            handles.get(1),
            "schema".getBytes(StandardCharsets.UTF_8),
            ByteBuffer.allocate(Integer.BYTES).putInt(badVersion).array());
      } finally {
        for (ColumnFamilyHandle handle : handles) {
          handle.close();
        }
        db.close();
      }
    }
  }

  private static <T> Set<T> asSet(List<T> values) {
    return new HashSet<>(values);
  }

  private static void assertDatumEquals(Optional<byte[]> expected, Optional<byte[]> actual) {
    assertEquals(expected.isPresent(), actual.isPresent(), "datum presence");
    if (expected.isPresent()) {
      assertArrayEquals(expected.orElseThrow(), actual.orElseThrow(), "datum bytes");
    }
  }

  private static String hex(byte[] bytes) {
    return java.util.HexFormat.of().formatHex(bytes);
  }
}
