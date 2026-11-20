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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/** {@code cardano-bean query-tip}: the reply decoding, and a real round trip over a socket. */
class NodeTipQueryMainTest {

  @Test
  void decodesATipAndTheOrigin() {
    byte[] hash = new byte[32];
    hash[0] = (byte) 0xab;
    byte[] point =
        new CborWriter().writeArrayHeader(2).writeUInt(12345).writeBytes(hash).toByteArray();
    byte[] blockNo = new CborWriter().writeArrayHeader(2).writeUInt(1).writeUInt(678).toByteArray();
    assertEquals(
        "N2C_TIP slot=12345 block=678 hash=ab" + "00".repeat(31),
        NodeTipQueryMain.decode(point, blockNo).line());

    byte[] originPoint = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] originBlock = new CborWriter().writeArrayHeader(1).writeUInt(0).toByteArray();
    assertEquals("N2C_TIP origin", NodeTipQueryMain.decode(originPoint, originBlock).line());
  }

  @Test
  void refusesAPointWithoutABlockNumber() {
    byte[] point =
        new CborWriter().writeArrayHeader(2).writeUInt(1).writeBytes(new byte[32]).toByteArray();
    byte[] originBlock = new CborWriter().writeArrayHeader(1).writeUInt(0).toByteArray();
    assertThrows(IllegalStateException.class, () -> NodeTipQueryMain.decode(point, originBlock));
  }

  @Test
  @Timeout(30)
  void queriesTheLocalN2cServerOverItsSocket() throws Exception {
    // A short path: Unix socket paths are length-limited (~104 bytes), so avoid a deep temp dir.
    Path socket = Path.of("/tmp", "cb-tip-" + System.nanoTime() + ".sock");
    try (NodeToClientServer server =
        new NodeToClientServer(
            socket, 2, Mempool.witnessesValid(1 << 20), new LocalStateQueryDispatcher(2))) {
      server.start();
      assertEquals("N2C_TIP origin", NodeTipQueryMain.query(socket, 2).line());
    }
  }
}
