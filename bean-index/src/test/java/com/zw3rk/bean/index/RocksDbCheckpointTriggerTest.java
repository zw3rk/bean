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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.http.HttpReply;
import com.zw3rk.bean.index.http.HttpReq;
import com.zw3rk.bean.index.http.HttpRoute;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.rocksdb.Checkpoint;
import org.rocksdb.ColumnFamilyDescriptor;
import org.rocksdb.ColumnFamilyHandle;
import org.rocksdb.ColumnFamilyOptions;
import org.rocksdb.DBOptions;
import org.rocksdb.RocksDB;

/**
 * The node-side RocksDB checkpoint trigger (ADR-0039 §5.2) and the <b>node-lock crux</b> it solves.
 * The live serving node holds the exclusive single-writer lock (ADR-0037), so the export cannot
 * open the primary read-write to snapshot it. This test pins, against the pinned {@code
 * rocksdbjni:10.10.1}, the empirical resolution of "can a follower checkpoint instead?":
 *
 * <ol>
 *   <li>a {@code openAsSecondary} follower <em>can</em> call {@code createCheckpoint} — but its
 *       snapshot is <b>flush-bounded</b>: it freezes the primary's last-flushed tip, NOT the
 *       current one (the primary's unflushed memtable rows are invisible). So option (a) cannot
 *       produce a tip-aligned freeze;
 *   <li>only the live primary ({@link RocksDbIndex#checkpoint}) flushes THEN snapshots atomically,
 *       freezing the current, consistent tip — an independent store the export opens read-only via
 *       {@link RocksDbReadView#openCheckpoint}; this is option (b), the wired path; and
 *   <li>the {@link RocksDbCheckpointAdmin} HTTP hook triggers it (dedicated dir, single-flight).
 * </ol>
 */
final class RocksDbCheckpointTriggerTest {

  private static final AssetId BEAN = Fixtures.asset(0x0A, "BEAN");

  // ---- the crux: only the live primary can checkpoint ------------------------------------------

  /**
   * The node-lock crux, resolved empirically against {@code rocksdbjni:10.10.1}. The critical
   * scenario is a checkpoint taken <em>while the serving node holds the exclusive writer lock and
   * is actively writing</em> (a live primary with an unflushed tip):
   *
   * <ul>
   *   <li><b>SECONDARY</b> ({@code openAsSecondary}) — a follower <em>can</em> create a checkpoint,
   *       but it is <b>flush-bounded</b>: it freezes the primary's last-flushed manifest, so the
   *       primary's still-unflushed tip ({@code SECOND}) is INVISIBLE in the snapshot. Option (a)
   *       cannot produce a tip-aligned freeze.
   *   <li><b>READ_ONLY</b> ({@code openReadOnly}) — additionally races primary compaction
   *       file-deletion (ADR-0039 §Consequences), so it cannot guarantee a consistent frozen tip.
   * </ul>
   *
   * <p>Only the live PRIMARY handle ({@link RocksDbIndex#checkpoint}) flushes THEN snapshots
   * atomically under the write monitor, freezing the current, consistent tip — option (b), the
   * wired path. This test pins the secondary flush-boundedness (the fresh mint absent from the
   * secondary checkpoint but present from the primary).
   */
  @Test
  void onlyTheLivePrimaryFreezesTheCurrentTip(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("store");
    try (RocksDbIndex writer = RocksDbIndex.open(store)) {
      writer.apply(mintBlock()); // BEAN=7, flushed to SSTs on close
    }

    // The running-node state: a live writer holds the exclusive single-writer lock (ADR-0037) and
    // has just applied a NEW block (SECOND=3) that is still in its unflushed memtable.
    try (RocksDbIndex live = RocksDbIndex.open(store)) {
      live.apply(secondMintBlock());

      // A SECONDARY follower can only catch up to the primary's last FLUSHED manifest — the fresh
      // SECOND mint sits in the primary's memtable, invisible to it. So even if it can create a
      // checkpoint, that checkpoint freezes a STALE tip (BEAN only), not the current one. This is
      // the flush-boundedness that makes option (a) unsuitable for a tip-aligned freeze.
      Path secondaryInfoLog = dir.resolve("secondary-info");
      Files.createDirectories(secondaryInfoLog);
      List<ColumnFamilyHandle> secHandles = new ArrayList<>();
      Path secondaryCheckpoint = dir.resolve("ckpt-from-secondary");
      try (DBOptions dbOptions = new DBOptions().setCreateIfMissing(false);
          ColumnFamilyOptions cfOptions = new ColumnFamilyOptions()) {
        RocksDB sec =
            RocksDB.openAsSecondary(
                dbOptions,
                store.toString(),
                secondaryInfoLog.toString(),
                descriptors(cfOptions),
                secHandles);
        try {
          sec.tryCatchUpWithPrimary();
          try (Checkpoint cp = Checkpoint.create(sec)) {
            cp.createCheckpoint(secondaryCheckpoint.toString());
          }
        } finally {
          closeAll(secHandles);
          sec.close();
        }
      }
      try (RocksDbReadView view = RocksDbReadView.openCheckpoint(secondaryCheckpoint)) {
        assertEquals(
            BigInteger.valueOf(7),
            view.assetSupply(KalxasFixtures.asset(BEAN)),
            "secondary sees the flushed mint");
        assertEquals(
            BigInteger.ZERO,
            view.assetSupply(KalxasFixtures.asset(SECOND)),
            "a secondary checkpoint is FLUSH-BOUNDED: the primary's unflushed tip is invisible");
      }

      // The live PRIMARY handle flushes THEN snapshots atomically under its write monitor, so it
      // freezes the CURRENT, consistent tip (both mints). This is the viable path (b).
      Path fromPrimary = dir.resolve("ckpt-from-primary");
      assertEquals(fromPrimary, live.checkpoint(fromPrimary));
      try (RocksDbReadView view = RocksDbReadView.openCheckpoint(fromPrimary)) {
        assertEquals(BigInteger.valueOf(7), view.assetSupply(KalxasFixtures.asset(BEAN)));
        assertEquals(
            BigInteger.valueOf(3),
            view.assetSupply(KalxasFixtures.asset(SECOND)),
            "the primary checkpoint captures the current, flushed tip");
      }
    }
  }

  @Test
  void livePrimaryCheckpointIsAnIndependentFrozenSnapshot(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("store");
    Path checkpoint = dir.resolve("frozen");

    Optional<IndexPoint> tipAtFreeze;
    try (RocksDbIndex writer = RocksDbIndex.open(store)) {
      writer.apply(mintBlock());
      tipAtFreeze = writer.tip();
      // Freeze the current tip on the LIVE writer handle (option (b), the node-side trigger).
      Path created = writer.checkpoint(checkpoint);
      assertEquals(checkpoint, created);

      // The checkpoint is INDEPENDENT: mutating the primary after the freeze must not change it.
      writer.apply(secondMintBlock());
    }

    assertTrue(Files.isDirectory(checkpoint), "checkpoint dir exists");
    try (RocksDbReadView view = RocksDbReadView.openCheckpoint(checkpoint)) {
      assertEquals(RocksDbReadView.Mode.CHECKPOINT, view.mode());
      assertTrue(view.holderProjectionReady(), "frozen store carries the holder projection");
      assertEquals(tipAtFreeze, view.tip(), "checkpoint holds the frozen tip");
      assertEquals(
          BigInteger.valueOf(7), view.assetSupply(KalxasFixtures.asset(BEAN)), "frozen supply");
      assertEquals(
          BigInteger.ZERO,
          view.assetSupply(KalxasFixtures.asset(SECOND)),
          "post-freeze mint is NOT in the frozen snapshot");
    }
  }

  @Test
  void checkpointTargetMustNotAlreadyExist(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("store");
    Path target = dir.resolve("exists");
    Files.createDirectories(target);
    try (RocksDbIndex writer = RocksDbIndex.open(store)) {
      writer.apply(mintBlock());
      IOException ex = assertThrows(IOException.class, () -> writer.checkpoint(target));
      assertTrue(ex.getMessage().contains("already exists"), ex.getMessage());
    }
  }

  // ---- the admin trigger -----------------------------------------------------------------------

  @Test
  void adminCreatesCheckpointInADedicatedSubdirOfBase(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("store");
    Path base = dir.resolve("snapshots");
    try (RocksDbIndex writer = RocksDbIndex.open(store)) {
      writer.apply(mintBlock());
      RocksDbCheckpointAdmin admin = new RocksDbCheckpointAdmin(writer, base);

      RocksDbCheckpointAdmin.Result result = admin.create(Optional.of("b3-diff"));
      assertTrue(result.dir().startsWith(base), "checkpoint lands under the dedicated base dir");
      assertTrue(result.dir().getFileName().toString().contains("b3-diff"), "name is traceable");
      assertEquals(writer.tip(), result.tip());

      // A second checkpoint lands in a DISTINCT dir (bounded, dedicated, non-clobbering).
      RocksDbCheckpointAdmin.Result second = admin.create(Optional.empty());
      assertNotEquals(result.dir(), second.dir());
    }

    // Both frozen snapshots open read-only and read the frozen state.
    try (var stream = Files.list(base)) {
      List<Path> checkpoints = stream.filter(Files::isDirectory).sorted().toList();
      assertEquals(2, checkpoints.size(), "two dedicated checkpoint dirs");
      for (Path ckpt : checkpoints) {
        try (RocksDbReadView view = RocksDbReadView.openCheckpoint(ckpt)) {
          assertEquals(BigInteger.valueOf(7), view.assetSupply(KalxasFixtures.asset(BEAN)));
        }
      }
    }
  }

  @Test
  void adminRoutePostTriggersCheckpointOtherMethodsRejected(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("store");
    Path base = dir.resolve("snapshots");
    try (RocksDbIndex writer = RocksDbIndex.open(store)) {
      writer.apply(mintBlock());
      HttpRoute route = new RocksDbCheckpointAdmin(writer, base).route();

      HttpReply ok = route.handle(post(RocksDbCheckpointAdmin.PATH));
      assertEquals(200, ok.status());
      String body = new String(ok.body(), StandardCharsets.UTF_8);
      assertTrue(body.contains("\"status\":\"created\""), body);
      assertTrue(body.contains("\"tip_slot\":100"), body);

      HttpReply wrongMethod = route.handle(get(RocksDbCheckpointAdmin.PATH));
      assertEquals(405, wrongMethod.status());

      HttpReply wrongPath = route.handle(post("/admin/nope"));
      assertEquals(404, wrongPath.status());
    }
  }

  // ---- fixtures --------------------------------------------------------------------------------

  private static final AssetId SECOND = Fixtures.asset(0x0B, "CORN");

  private static IngestBlock mintBlock() {
    return new IngestBlock(
        Fixtures.point(100, 0xA1),
        1,
        List.of(
            Fixtures.btx(
                Fixtures.txMint(
                    0x10,
                    List.of(),
                    List.of(
                        Fixtures.assetOut(
                            Fixtures.baseAddress(0x01, 0x02),
                            2_000_000L,
                            Fixtures.oneAsset(BEAN, 7))),
                    Fixtures.oneAsset(BEAN, 7)))));
  }

  private static IngestBlock secondMintBlock() {
    return new IngestBlock(
        Fixtures.point(200, 0xB2),
        2,
        List.of(
            Fixtures.btx(
                Fixtures.txMint(
                    0x20,
                    List.of(),
                    List.of(
                        Fixtures.assetOut(
                            Fixtures.baseAddress(0x03, 0x04),
                            2_000_000L,
                            Fixtures.oneAsset(SECOND, 3))),
                    Fixtures.oneAsset(SECOND, 3)))));
  }

  private static List<ColumnFamilyDescriptor> descriptors(ColumnFamilyOptions cfOptions) {
    List<ColumnFamilyDescriptor> descriptors = new ArrayList<>();
    for (byte[] name : RocksDbSchema.columnFamilyNames()) {
      descriptors.add(new ColumnFamilyDescriptor(name, cfOptions));
    }
    return descriptors;
  }

  private static void closeAll(List<ColumnFamilyHandle> handles) {
    for (ColumnFamilyHandle handle : handles) {
      handle.close();
    }
  }

  private static HttpReq post(String path) {
    return req("POST", path);
  }

  private static HttpReq get(String path) {
    return req("GET", path);
  }

  private static HttpReq req(String method, String path) {
    UnaryOperator<String> noQuery = name -> null;
    return new HttpReq(method, path, noQuery, noQuery, new byte[0]);
  }
}
