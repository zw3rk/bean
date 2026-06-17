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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.bench.StageTimer;
import com.zw3rk.bean.node.perf.jfr.BeanEventNames;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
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
 * then {@link NodeFollower#adoptDecodedBlock} (emits {@code bean.block.Adopted}). Noticed/Requested
 * sit on the network-driven follow loop and are covered by the live integration tests.
 */
final class BlockLifecycleEventsTest {

  @Test
  void fetchedThenAdoptedFireForOneBlockInOrder(@TempDir Path dir) throws Exception {
    byte[] header = conwayHeader(7, 4, bodyHashOf(EMPTY_BODY));
    byte[] raw = conwayBlock(header, EMPTY_BODY);
    BlockView view = BlockView.decode(raw);
    byte[] expectedHash = view.headerHash();
    Point point = Point.at(view.header().slot(), expectedHash);

    Path jfr = Files.createTempFile("bean-a3", ".jfr");
    List<RecordedEvent> evs;
    try (Recording r = new Recording();
        ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      r.enable(BeanEventNames.BLOCK_FETCHED);
      r.enable(BeanEventNames.BLOCK_ADOPTED);
      r.start();
      NodeFollower.DecodedBlock decoded = NodeFollower.validateFetchedBlock(raw, expectedHash, point);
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

  private static RecordedEvent find(List<RecordedEvent> evs, String name) {
    return evs.stream()
        .filter(e -> e.getEventType().getName().equals(name))
        .findFirst()
        .orElseThrow(() -> new AssertionError("no " + name + " event recorded"));
  }

  // --- block synthesis (mirrors NodeFollowerTest's builders; a genesis-linking empty Conway block) ---

  private static final List<byte[]> EMPTY_BODY =
      List.of(
          new byte[] {(byte) 0x80}, // transaction_bodies = []
          new byte[] {(byte) 0x80}, // transaction_witness_sets = []
          new byte[] {(byte) 0xA0}, // auxiliary_data_set = {}
          new byte[] {(byte) 0x80}); // invalid_transactions = []

  private static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    for (int i = 0; i < segments.size(); i++) {
      System.arraycopy(Blake2b.hash256(segments.get(i)), 0, concat, i * 32, 32);
    }
    return Blake2b.hash256(concat);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] conwayHeader(long slot, long bodySize, byte[] bodyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1) // 0 block_number
        .writeUInt(slot) // 1 slot
        .writeNull() // 2 prev_hash
        .writeBytes(filled(32, 0x11)) // 3 issuer_vkey
        .writeBytes(filled(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44)) // 5 vrf_cert
        .writeUInt(bodySize) // 6 block_body_size
        .writeBytes(bodyHash) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66)) // 8 operational_cert
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0) // 9 [protocol_version]
        .writeBytes(filled(448, 0x77)) // body_signature
        .toByteArray();
  }

  private static byte[] conwayBlock(byte[] header, List<byte[]> segments) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(1 + segments.size())
            .writeEncoded(header);
    for (byte[] seg : segments) {
      w.writeEncoded(seg);
    }
    return w.toByteArray();
  }
}
