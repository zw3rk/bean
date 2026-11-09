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
package com.zw3rk.bean.node.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD172: the harness's {@code GetUTxOByTxIn} reply emitted a duplicate map key when the request
 * repeated a txin; the production reply is a map and answers it once. (+) one txin gives one entry.
 * (-) the same txin twice still gives one entry.
 */
final class Regression_zd172_harness_utxo_reply_has_unique_keys {

  private static final byte[] TX_ID = new byte[32];

  private static byte[] request(int copies) {
    CborWriter w = new CborWriter().writeTag(258).writeArrayHeader(copies);
    for (int i = 0; i < copies; i++) {
      w.writeArrayHeader(2).writeBytes(TX_ID).writeUInt(0);
    }
    return w.toByteArray();
  }

  private static long entries(DeployGateHarnessMain.StoreQueryState state, int copies) {
    byte[] reply = state.utxoByTxInCbor(request(copies));
    return new CborReader(MemorySegment.ofArray(reply)).readMapHeader();
  }

  @Test
  void aRepeatedTxInIsAnsweredOnce(@TempDir Path dir) throws Exception {
    try (RawUtxoStore store =
        RawUtxoStore.build(
            dir.resolve("u"),
            List.of(new RawUtxoStore.Entry(TX_ID, 0, new byte[] {0x01})).iterator())) {
      DeployGateHarnessMain.StoreQueryState state =
          new DeployGateHarnessMain.StoreQueryState(store, 1L, Map.of());
      assertEquals(1, entries(state, 1));
      assertEquals(1, entries(state, 2));
    }
  }
}
