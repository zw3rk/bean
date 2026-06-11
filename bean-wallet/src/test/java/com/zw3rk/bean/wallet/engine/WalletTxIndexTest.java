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
package com.zw3rk.bean.wallet.engine;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.wallet.state.MempoolView;
import com.zw3rk.bean.wallet.state.TxHistory;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The persistent wallet index: CBOR round trip and on-disk load/save. */
final class WalletTxIndexTest {

  private static TxHistory sample() {
    // An incoming receive and an outgoing send (negative net, a foreign output) — exercises signed
    // net, foreign outputs, multiple accounts, inputs, and the known-values map.
    TxHistory.Tx incoming =
        new TxHistory.Tx(
            "aa11",
            100,
            170_000,
            5_000_000,
            Set.of(0),
            List.of("bb22#0"),
            List.of(new MempoolView.Out("aa11#0", "60aabb", 5_000_000, true)));
    TxHistory.Tx outgoing =
        new TxHistory.Tx(
            "cc33",
            101,
            165_985,
            -5_165_985,
            Set.of(0, 1),
            List.of("aa11#0"),
            List.of(
                new MempoolView.Out("cc33#0", "60ccdd", 5_000_000, false),
                new MempoolView.Out("cc33#1", "60eeff", 9_834_015, true)));
    return new TxHistory(
        101,
        List.of(outgoing, incoming), // newest first
        Map.of("aa11#0", 5_000_000L, "cc33#1", 9_834_015L));
  }

  @Test
  void roundTripsThroughCbor() {
    TxHistory original = sample();
    TxHistory back = WalletTxIndex.decode(WalletTxIndex.encode(original));
    assertEquals(original, back, "encode then decode must reproduce the history exactly");
  }

  @Test
  void emptyHistoryRoundTrips() {
    TxHistory back = WalletTxIndex.decode(WalletTxIndex.encode(TxHistory.EMPTY));
    assertEquals(TxHistory.EMPTY, back);
  }

  @Test
  void savesAndLoadsFromDisk(@TempDir Path dir) {
    Path file = dir.resolve("index").resolve("preview-fingerprint.cbor");
    TxHistory original = sample();
    WalletTxIndex.save(file, original);
    assertEquals(original, WalletTxIndex.load(file), "what we save is what we load");
  }

  @Test
  void missingFileLoadsEmpty(@TempDir Path dir) {
    assertEquals(TxHistory.EMPTY, WalletTxIndex.load(dir.resolve("nope.cbor")));
  }
}
