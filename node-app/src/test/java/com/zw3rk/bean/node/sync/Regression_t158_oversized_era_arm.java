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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.node.mithril.ImmutableChunkInfo;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * T158 — an oversized era tag ({@code (1L << 32) + 7}) is rejected at the sync sites instead of
 * narrowing {@code long} to {@code int} and aliasing era 7. All four sites read the arm as a wide
 * {@code long} first and refuse anything outside arms 0–8 (Dijkstra) in their own error contract.
 */
final class Regression_t158_oversized_era_arm {

  /** {@code [array(2), uint((1L << 32) + 7)]} — narrows to 7 (Conway) if read as an int. */
  private static byte[] oversizedArmBlock() {
    return new CborWriter().writeArrayHeader(2).writeUInt((1L << 32) + 7).toByteArray();
  }

  @Test
  void headerHashOfRejectsTheOversizedArm() {
    assertThrows(
        IllegalArgumentException.class, () -> ChainStore.headerHashOf(oversizedArmBlock()));
  }

  @Test
  void decodeMetaRejectsTheOversizedArm(@TempDir java.nio.file.Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("immutable"))) {
      ChainStore store = new ChainStore(new MultiEraReplay(2_000_000L), db);
      assertThrows(ProtocolException.class, () -> store.decodeBatch(List.of(oversizedArmBlock())));
    }
  }

  @Test
  void storedSegwitBlockMetaRejectsTheOversizedArm() {
    assertThrows(ProtocolException.class, () -> StoredSegwitBlockMeta.decode(oversizedArmBlock()));
  }

  @Test
  void immutableBlockRejectsTheOversizedArm() {
    assertThrows(
        ProtocolException.class,
        () ->
            CertifiedChunkStore.immutableBlock(
                oversizedArmBlock(), new ImmutableChunkInfo(21_600, true)));
  }
}
