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
package com.zw3rk.bean.index.rollback;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.backend.LsmBackendFactory;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Properties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

final class ScriptedRollbackPeerTest {

  private static final long MAGIC = 2L;

  @Test
  @Timeout(20)
  void emitsCursorRollbackThenForwardsThenRealRollbackAndServesBlocks() throws IOException {
    RollbackWindowChainReader reader = new RollbackWindowChainReader(blocks(4));
    List<String> events = new ArrayList<>();

    try (ScriptedRollbackPeer peer =
        new ScriptedRollbackPeer(0, MAGIC, reader, reader.firstPoint(), 2, 0, events::add)) {
      peer.start();
      try (Mux mux = Mux.connectTcp("localhost", peer.port(), 5_000, 10_000)) {
        HandshakeResult handshake =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC);
        assertInstanceOf(HandshakeResult.Accepted.class, handshake);

        ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
        ChainSyncMessage.IntersectFound found =
            assertInstanceOf(
                ChainSyncMessage.IntersectFound.class,
                chainSync.findIntersect(List.of(reader.firstPoint())));
        assertEquals(reader.firstPoint(), found.point());

        ChainSyncMessage.RollBackward cursorRollback =
            assertInstanceOf(ChainSyncMessage.RollBackward.class, chainSync.requestNext());
        assertEquals(reader.firstPoint(), cursorRollback.point());

        ChainSyncMessage.RollForward forward1 =
            assertInstanceOf(ChainSyncMessage.RollForward.class, chainSync.requestNext());
        assertArrayEquals(header(1), forward1.header());

        ChainSyncMessage.RollForward forward2 =
            assertInstanceOf(ChainSyncMessage.RollForward.class, chainSync.requestNext());
        assertArrayEquals(header(2), forward2.header());

        ChainSyncMessage.RollBackward realRollback =
            assertInstanceOf(ChainSyncMessage.RollBackward.class, chainSync.requestNext());
        assertEquals(reader.firstPoint(), realRollback.point());
        assertEquals(reader.firstBlockNo(), realRollback.tip().blockNo());

        BlockFetchClient blockFetch = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));
        List<byte[]> fetched =
            blockFetch.fetchRange(reader.pointAtWindowIndex(1), reader.pointAtWindowIndex(2));
        assertEquals(2, fetched.size());
        assertArrayEquals(wrapped(body(1)), fetched.get(0));
        assertArrayEquals(wrapped(body(2)), fetched.get(1));
      }
    }

    List<String> kinds = events.stream().map(ScriptedRollbackPeerTest::kind).toList();
    assertEquals(
        List.of("intersect", "cursor-rollback", "roll-forward", "roll-forward", "roll-backward"),
        kinds);
  }

  @Test
  @Timeout(10)
  void rejectsRollbackDrillWithoutAForwardBeforeRollback() {
    RollbackWindowChainReader reader = new RollbackWindowChainReader(blocks(2));

    assertThrows(
        IllegalArgumentException.class,
        () -> new ScriptedRollbackPeer(0, MAGIC, reader, reader.firstPoint(), 0, 0, ignored -> {}));
  }

  @Test
  @Timeout(10)
  void rejectsForwardCountPastAvailableWindow() {
    RollbackWindowChainReader reader = new RollbackWindowChainReader(blocks(2));

    assertThrows(
        IllegalArgumentException.class,
        () -> new ScriptedRollbackPeer(0, MAGIC, reader, reader.firstPoint(), 2, 0, ignored -> {}));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new ScriptedRollbackChainSyncServer(
                null, reader, reader.firstPoint(), 2, 0, ignored -> {}));
  }

  @Test
  void convertsSettledBlocksIntoAnOwnedRollbackWindow() {
    byte[] firstHash = hash(7);
    byte[] firstHeader = header(7);
    byte[] firstBody = body(7);
    List<SettledBlockReader.Block> settled =
        List.of(
            settledBlock(7, 700, firstHash, firstHeader, firstBody),
            settledBlock(8, 800, hash(8), header(8), body(8)));

    RollbackWindowChainReader reader = RollbackWindowChainReader.fromSettledBlocks(settled);
    firstHash[0] = 1;
    firstHeader[0] = 1;
    firstBody[0] = 1;

    Point firstPoint = reader.firstPoint();
    assertEquals(7, reader.firstBlockNo());
    assertEquals(2, reader.windowSize());
    assertArrayEquals(hash(7), firstPoint.hash());
    assertArrayEquals(header(7), reader.blockByHash(hash(7)).orElseThrow().header());
    assertArrayEquals(body(7), reader.block(firstPoint).orElseThrow());

    byte[] exposedHash = reader.blockByHash(hash(7)).orElseThrow().hash();
    byte[] exposedHeader = reader.blockByHash(hash(7)).orElseThrow().header();
    byte[] exposedBody = reader.block(firstPoint).orElseThrow();
    exposedHash[0] = 2;
    exposedHeader[0] = 2;
    exposedBody[0] = 2;

    assertArrayEquals(hash(7), reader.firstPoint().hash());
    assertArrayEquals(header(7), reader.blockByHash(hash(7)).orElseThrow().header());
    assertArrayEquals(body(7), reader.block(firstPoint).orElseThrow());
  }

  @Test
  void rejectsMissingSettledStoreWithoutCreatingItOrTheEventLog(@TempDir Path temporaryDirectory)
      throws Exception {
    Path lsmDir = writeManifest(temporaryDirectory, 700, hash(7));
    Path missingStore = temporaryDirectory.resolve("missing-immutable");
    Path eventLog = temporaryDirectory.resolve("events/rollback.log");

    assertThrows(
        SettledBlockReader.InvalidStoreRootException.class,
        () -> runDriver(lsmDir, missingStore, eventLog, 1));

    assertFalse(Files.exists(missingStore));
    assertFalse(Files.exists(eventLog));
  }

  @Test
  void validatesManifestTipBeforeCreatingTheEventLog(@TempDir Path temporaryDirectory)
      throws Exception {
    Path immutable = writeImmutable(temporaryDirectory, 1);
    Path lsmDir = writeManifest(temporaryDirectory, 701, hash(0));
    Path eventLog = temporaryDirectory.resolve("events/rollback.log");

    IllegalStateException failure =
        assertThrows(IllegalStateException.class, () -> runDriver(lsmDir, immutable, eventLog, 1));

    assertTrue(failure.getMessage().contains("does not match ImmutableDB block slot"));
    assertFalse(Files.exists(eventLog));
  }

  @Test
  void validatesManifestBaseBeforeCreatingTheEventLog(@TempDir Path temporaryDirectory)
      throws Exception {
    Path immutable = writeImmutable(temporaryDirectory, 1);
    Path lsmDir = writeManifest(temporaryDirectory, 0, hash(7));
    Path eventLog = temporaryDirectory.resolve("events/rollback.log");

    IllegalStateException failure =
        assertThrows(IllegalStateException.class, () -> runDriver(lsmDir, immutable, eventLog, 1));

    assertTrue(failure.getMessage().contains("is not present in"));
    assertFalse(Files.exists(eventLog));
  }

  @Test
  void validatesForwardWindowBeforeCreatingTheEventLog(@TempDir Path temporaryDirectory)
      throws Exception {
    Path immutable = writeImmutable(temporaryDirectory, 1);
    Path lsmDir = writeManifest(temporaryDirectory, 0, hash(0));
    Path eventLog = temporaryDirectory.resolve("events/rollback.log");
    List<String> before = immutableFileState(immutable);

    IllegalStateException failure =
        assertThrows(IllegalStateException.class, () -> runDriver(lsmDir, immutable, eventLog, 1));

    assertTrue(failure.getMessage().contains("required by --forward-count=1"));
    assertFalse(Files.exists(eventLog));
    assertEquals(before, immutableFileState(immutable));
  }

  @Test
  void rejectsNonPositiveForwardCountsBeforeCreatingTheEventLog(
      @TempDir Path temporaryDirectory) throws Exception {
    Path immutable = writeImmutable(temporaryDirectory, 1);
    Path lsmDir = writeManifest(temporaryDirectory, 0, hash(0));

    for (int forwardCount : List.of(0, -1)) {
      Path eventLog = temporaryDirectory.resolve("events/rollback-" + forwardCount + ".log");

      IllegalArgumentException failure =
          assertThrows(
              IllegalArgumentException.class,
              () -> runDriver(lsmDir, immutable, eventLog, forwardCount));

      assertTrue(failure.getMessage().contains("at least 1"));
      assertFalse(Files.exists(eventLog));
    }
  }

  private static SettledBlockReader.Block settledBlock(
      long blockNumber, long slot, byte[] hash, byte[] header, byte[] body) {
    return new SettledBlockReader.Block(
        blockNumber, new SettledBlockReader.Point(slot, hash), header, body);
  }

  private static Path writeImmutable(Path temporaryDirectory, int count) {
    Path immutable = temporaryDirectory.resolve("immutable");
    try (ImmutableDb db = new ImmutableDb(immutable)) {
      for (int i = 0; i < count; i++) {
        db.append(i, 100L * i, hash(i), header(i), body(i));
      }
    }
    return immutable;
  }

  private static Path writeManifest(Path temporaryDirectory, long slot, byte[] hash)
      throws IOException {
    Path lsmDir = temporaryDirectory.resolve("lsm");
    Files.createDirectories(lsmDir);
    Properties manifest = new Properties();
    manifest.setProperty("tipSlot", Long.toString(slot));
    manifest.setProperty("tipHash", HexFormat.of().formatHex(hash));
    try (var output = Files.newOutputStream(lsmDir.resolve(LsmBackendFactory.MANIFEST))) {
      manifest.store(output, "test");
    }
    return lsmDir;
  }

  private static void runDriver(Path lsmDir, Path immutable, Path eventLog, int forwardCount)
      throws Exception {
    PreviewLsmRollbackDriverMain.main(
        new String[] {
          "--lsm-dir=" + lsmDir,
          "--immutabledb=" + immutable,
          "--forward-count=" + forwardCount,
          "--event-log=" + eventLog
        });
  }

  private static List<String> immutableFileState(Path root) throws IOException {
    List<Path> files;
    try (var walk = Files.walk(root)) {
      files = walk.filter(Files::isRegularFile).sorted().toList();
    }
    List<String> state = new ArrayList<>(files.size());
    for (Path file : files) {
      state.add(
          root.relativize(file)
              + "|"
              + Files.size(file)
              + "|"
              + Files.getLastModifiedTime(file).toMillis());
    }
    return List.copyOf(state);
  }

  private static List<RollbackWindowChainReader.Block> blocks(int count) {
    List<RollbackWindowChainReader.Block> blocks = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      blocks.add(new RollbackWindowChainReader.Block(i, 100L * i, hash(i), header(i), body(i)));
    }
    return blocks;
  }

  private static byte[] hash(int i) {
    byte[] hash = new byte[32];
    hash[31] = (byte) i;
    return hash;
  }

  private static byte[] header(int i) {
    return new CborWriter().writeBytes(("hdr" + i).getBytes()).toByteArray();
  }

  private static byte[] body(int i) {
    return new CborWriter().writeBytes(("blk" + i).getBytes()).toByteArray();
  }

  private static byte[] wrapped(byte[] raw) {
    return new CborWriter().writeCborInCbor(raw).toByteArray();
  }

  private static String kind(String event) {
    String[] fields = event.split("\t");
    assertTrue(fields.length >= 2, "event line contains a kind: " + event);
    return fields[1];
  }
}
