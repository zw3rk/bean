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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ChainExtension;
import com.zw3rk.bean.storage.ImmutableDb;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** ADR-03: normal follow checks exact context before any stateful header validation. */
final class Regression_adr03_node_follower_context {

  private static byte[] filled(int length, int value) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static BlockHeader header(long blockNo, long slot, byte[] prevHash) {
    byte[] raw = new byte[] {(byte) blockNo, (byte) slot, 0x55};
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        blockNo,
        slot,
        prevHash,
        filled(28, 0x11),
        filled(64, 0x22),
        1L,
        filled(32, 0x33),
        0L,
        9L,
        0L,
        raw);
  }

  @Test
  void gapIsRejectedBeforeStateOrStoreMutationAndExactChildAndReplayStayLive(
      @TempDir java.nio.file.Path dir) {
    byte[] anchorHash = filled(32, 0x44);
    try (ChainDb db =
        new ChainDb(
            new ImmutableDb(dir.resolve("immutable")),
            100,
            new ChainExtension.Parent(40, 400, anchorHash),
            true)) {
      AtomicInteger statefulChecks = new AtomicInteger();
      BlockHeader gap = header(42, 401, anchorHash);

      assertThrows(
          ProtocolException.class,
          () ->
              NodeFollower.validateContextBeforeHeaderState(
                  db, gap, statefulChecks::incrementAndGet));
      assertEquals(0, statefulChecks.get(), "nonce/op-cert/header state is untouched");
      assertTrue(db.tip().isEmpty(), "ChainDb and downstream sinks have not been reached");

      BlockHeader exact = header(41, 401, anchorHash);
      NodeFollower.validateContextBeforeHeaderState(db, exact, statefulChecks::incrementAndGet);
      assertEquals(1, statefulChecks.get(), "N+1 reaches stateful validation");
      assertTrue(
          db.addBlock(
              new ChainDb.Block(
                  exact.blockNo(),
                  exact.slot(),
                  exact.headerHash(),
                  exact.prevHash(),
                  exact.rawHeader(),
                  new byte[] {0x01})));

      NodeFollower.validateContextBeforeHeaderState(db, exact, statefulChecks::incrementAndGet);
      assertEquals(2, statefulChecks.get(), "idempotent replay of a stored block remains live");
      assertEquals(41, db.tip().orElseThrow().blockNo());
      assertTrue(Arrays.equals(Blake2b.hash256(exact.rawHeader()), exact.headerHash()));
    }
  }
}
