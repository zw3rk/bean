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

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.bench.StageTimer;
import com.zw3rk.bean.node.perf.jfr.BlockAdoptionEvents;
import com.zw3rk.bean.observability.jfr.BeanEventNames;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Proves the block-lifecycle events fire on the adopt path with a single joining {@code blockHash}
 * and in the right order (lode/plan/live-performance-framework.md §8 A3). The two offline-drivable
 * seams are exercised: {@link NodeFollower#validateFetchedBlock} (emits {@code bean.block.Fetched})
 * then {@link NodeFollower#adoptDecodedBlock}, whose append reaches the chain store's adoption seam
 * (emits {@code bean.block.Adopted}; the store carries the observer {@link
 * FullNodeMain#openChainDb} installs). Noticed/Requested sit on the network-driven follow loop and
 * are covered by the live integration tests.
 */
final class BlockLifecycleEventsTest {

  @Test
  void fetchedThenAdoptedFireForOneBlockInOrder(@TempDir Path dir) throws Exception {
    byte[] header =
        BlockFixtures.conwayHeader(7, 4, BlockFixtures.bodyHashOf(BlockFixtures.EMPTY_BODY));
    byte[] raw = BlockFixtures.conwayBlock(header, BlockFixtures.EMPTY_BODY);
    BlockView view = BlockView.decode(raw);
    byte[] expectedHash = view.headerHash();
    Point point = Point.at(view.header().slot(), expectedHash);

    Path jfr = Files.createTempFile("bean-a3", ".jfr");
    List<RecordedEvent> evs;
    try (Recording r = new Recording();
        ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      // The production adoption seam (FullNodeMain#openChainDb) emits Adopted.
      chainDb.adoptionObserver(BlockAdoptionEvents.observer(0L));
      r.enable(BeanEventNames.BLOCK_FETCHED);
      r.enable(BeanEventNames.BLOCK_ADOPTED);
      r.start();
      NodeFollower.DecodedBlock decoded =
          NodeFollower.validateFetchedBlock(raw, expectedHash, point);
      NodeFollower.adoptDecodedBlock(chainDb, null, null, null, header, decoded, StageTimer.NOOP);
      r.stop();
      r.dump(jfr);
      evs = RecordingFile.readAllEvents(jfr);
    } finally {
      Files.deleteIfExists(jfr);
    }

    String hash = HexFormat.of().formatHex(expectedHash);
    RecordedEvent fetched = find(evs, BeanEventNames.BLOCK_FETCHED);
    RecordedEvent adopted = find(evs, BeanEventNames.BLOCK_ADOPTED);

    assertEquals(hash, fetched.getString("blockHash"));
    assertEquals(raw.length, fetched.getInt("blockBytes"));
    assertEquals(hash, adopted.getString("blockHash"), "the same block joins both events");
    assertEquals(view.header().slot(), adopted.getLong("slot"));
    assertEquals(view.header().blockNo(), adopted.getLong("blockNo"));
    assertFalse(
        fetched.getStartTime().isAfter(adopted.getStartTime()),
        "Fetched is emitted before Adopted (timeline order)");
  }

  /**
   * A5 of the de-static plan: the magic-aware overloads — the ones the live follow path
   * (NodeFollower.flushBatch) actually calls — must attribute their emitted events to the caller's
   * network, not leave {@code networkMagic} at the Java default (indistinguishable from a
   * deliberate "unattributed" 0).
   */
  @Test
  void networkMagicPropagatesThroughTheMagicAwareOverloads(@TempDir Path dir) throws Exception {
    byte[] header =
        BlockFixtures.conwayHeader(7, 4, BlockFixtures.bodyHashOf(BlockFixtures.EMPTY_BODY));
    byte[] raw = BlockFixtures.conwayBlock(header, BlockFixtures.EMPTY_BODY);
    BlockView view = BlockView.decode(raw);
    Point point = Point.at(view.header().slot(), view.headerHash());
    long previewMagic = 2L;

    Path jfr = Files.createTempFile("bean-a5", ".jfr");
    List<RecordedEvent> evs;
    try (Recording r = new Recording();
        ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      // The production adoption seam (FullNodeMain#openChainDb) emits Adopted.
      chainDb.adoptionObserver(BlockAdoptionEvents.observer(previewMagic));
      r.enable(BeanEventNames.BLOCK_FETCHED);
      r.enable(BeanEventNames.BLOCK_ADOPTED);
      r.start();
      NodeFollower.DecodedBlock decoded =
          NodeFollower.validateFetchedBlock(previewMagic, raw, view.header(), point);
      NodeFollower.adoptDecodedBlock(
          previewMagic, chainDb, null, null, null, header, decoded, StageTimer.NOOP);
      r.stop();
      r.dump(jfr);
      evs = RecordingFile.readAllEvents(jfr);
    } finally {
      Files.deleteIfExists(jfr);
    }

    RecordedEvent fetched = find(evs, BeanEventNames.BLOCK_FETCHED);
    RecordedEvent adopted = find(evs, BeanEventNames.BLOCK_ADOPTED);
    assertEquals(
        previewMagic, fetched.getLong("networkMagic"), "Fetched carries the caller's magic");
    assertEquals(
        previewMagic, adopted.getLong("networkMagic"), "Adopted carries the caller's magic");
  }

  /**
   * Negative: the pre-A5 overloads (every existing caller — tests, and the offline replay bench)
   * must stay at 0 (unattributed), never silently pick up some other value.
   */
  @Test
  void theNoMagicOverloadsStayUnattributed(@TempDir Path dir) throws Exception {
    byte[] header =
        BlockFixtures.conwayHeader(7, 4, BlockFixtures.bodyHashOf(BlockFixtures.EMPTY_BODY));
    byte[] raw = BlockFixtures.conwayBlock(header, BlockFixtures.EMPTY_BODY);
    BlockView view = BlockView.decode(raw);
    byte[] expectedHash = view.headerHash();
    Point point = Point.at(view.header().slot(), expectedHash);

    Path jfr = Files.createTempFile("bean-a5-unattributed", ".jfr");
    List<RecordedEvent> evs;
    try (Recording r = new Recording();
        ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      // The production adoption seam (FullNodeMain#openChainDb) emits Adopted.
      chainDb.adoptionObserver(BlockAdoptionEvents.observer(0L));
      r.enable(BeanEventNames.BLOCK_FETCHED);
      r.enable(BeanEventNames.BLOCK_ADOPTED);
      r.start();
      NodeFollower.DecodedBlock decoded =
          NodeFollower.validateFetchedBlock(raw, expectedHash, point);
      NodeFollower.adoptDecodedBlock(chainDb, null, null, null, header, decoded, StageTimer.NOOP);
      r.stop();
      r.dump(jfr);
      evs = RecordingFile.readAllEvents(jfr);
    } finally {
      Files.deleteIfExists(jfr);
    }

    assertEquals(0L, find(evs, BeanEventNames.BLOCK_FETCHED).getLong("networkMagic"));
    assertEquals(0L, find(evs, BeanEventNames.BLOCK_ADOPTED).getLong("networkMagic"));
  }

  private static RecordedEvent find(List<RecordedEvent> evs, String name) {
    return evs.stream()
        .filter(e -> e.getEventType().getName().equals(name))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no " + name + " event recorded"));
  }
}
