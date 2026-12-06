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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.SealPolicy;
import com.zw3rk.bean.storage.StorageException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * CN68: the production settled verifier names every era's parent hash, so a scanning open refuses a
 * record whose parent is not the preceding record's hash (upstream {@code checkIfHashesLineUp}).
 */
final class Regression_cn68_settled_open_checks_header_linkage {

  private static final byte[] ZERO = new byte[32];

  /** A Byron ns8 header {@code [0, [[tag, 0], #6.24(header)]]}; tag 0 is an EBB, 1 a main block. */
  private static byte[] byron(int tag, byte[] prev, long block) {
    CborWriter hdr = new CborWriter();
    hdr.writeArrayHeader(5).writeUInt(764824073L).writeBytes(prev).writeUInt(0);
    if (tag == 0) {
      hdr.writeArrayHeader(2).writeUInt(0).writeArrayHeader(1).writeUInt(block);
    } else {
      hdr.writeArrayHeader(4).writeArrayHeader(2).writeUInt(0).writeUInt(block);
      hdr.writeUInt(0).writeArrayHeader(1).writeUInt(block).writeUInt(0);
    }
    hdr.writeUInt(0);
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(0);
    w.writeArrayHeader(2).writeArrayHeader(2).writeUInt(tag).writeUInt(0);
    w.writeCborInCbor(hdr.toByteArray());
    return w.toByteArray();
  }

  /** A Conway ns8 header {@code [6, #6.24([[block, slot, prev, ...], sig])]}. */
  private static byte[] conway(byte[] prev, long block, long slot) {
    CborWriter hdr = new CborWriter();
    hdr.writeArrayHeader(2).writeArrayHeader(4).writeUInt(block).writeUInt(slot);
    if (prev == null) {
      hdr.writeNull();
    } else {
      hdr.writeBytes(prev);
    }
    hdr.writeUInt(0).writeBytes(new byte[0]);
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(6).writeCborInCbor(hdr.toByteArray());
    return w.toByteArray();
  }

  private static EraHeaderPoint point(byte[] ns8) {
    return EraHeaderPoint.fromNs8Header(ns8, 21_600L);
  }

  /** Write EBB -> main -> Conway, the third naming {@code conwayPrev} (null = the true parent). */
  private static void writeChain(Path store, int brokenAt) {
    byte[] ebb = byron(0, ZERO, 0);
    byte[] main =
        byron(1, brokenAt == 1 ? new byte[] {9, 9, 9} : point(ebb).headerHash(), 1);
    byte[] cw =
        conway(brokenAt == 2 ? new byte[32] : point(main).headerHash(), 2, 100);
    try (ImmutableDb db = new ImmutableDb(store, new SealPolicy(1 << 20, 0, 0))) {
      byte[] body = new byte[] {(byte) 0x82, 1, 0};
      db.append(0, 1, point(ebb).headerHash(), ebb, body);
      db.append(1, 2, point(main).headerHash(), main, body);
      db.append(2, 100, point(cw).headerHash(), cw, body);
    }
  }

  private static void scanOpen(Path store) throws Exception {
    Files.deleteIfExists(store.resolve("index"));
    new ImmutableDb(store, new SealPolicy(1 << 20, 0, 0), FullNodeMain.settledContentVerifier())
        .close();
  }

  /** CN68 (+): parent hashes decode for Byron EBB/main and segwit; the first block has none. */
  @Test
  void parentHashIsNamedForEveryEra() {
    byte[] prev = new byte[32];
    java.util.Arrays.fill(prev, (byte) 7);
    assertArrayEquals(prev, SettledHeaderLinkage.parentHashOf(byron(0, prev, 0)));
    assertArrayEquals(prev, SettledHeaderLinkage.parentHashOf(byron(1, prev, 1)));
    assertArrayEquals(prev, SettledHeaderLinkage.parentHashOf(conway(prev, 5, 50)));
    assertNull(SettledHeaderLinkage.parentHashOf(conway(null, 0, 0)));
    assertTrue(FullNodeMain.settledContentVerifier().linksHeaders());
  }

  /** CN68 (+): a correctly linked Byron + Conway chain opens through the scan. */
  @Test
  void aLinkedChainOpensThroughTheScan(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    writeChain(store, -1);
    scanOpen(store);
    try (ImmutableDb db = new ImmutableDb(store)) {
      assertEquals(3, db.size());
    }
  }

  /** CN68 (-, regression): a Byron main block with a foreign parent refuses the open. */
  @Test
  void aBrokenByronLinkRefusesTheOpen(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    writeChain(store, 1);
    StorageException e = assertThrows(StorageException.class, () -> scanOpen(store));
    assertTrue(e.getMessage().contains("chain linkage broken"), e.getMessage());
  }

  /** CN68 (-, regression): a Conway block with a foreign parent refuses the open. */
  @Test
  void aBrokenConwayLinkRefusesTheOpen(@TempDir Path dir) throws Exception {
    Path store = dir.resolve("immutable");
    writeChain(store, 2);
    StorageException e = assertThrows(StorageException.class, () -> scanOpen(store));
    assertTrue(e.getMessage().contains("chain linkage broken"), e.getMessage());
  }
}
