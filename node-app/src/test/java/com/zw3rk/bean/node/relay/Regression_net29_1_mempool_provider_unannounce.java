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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * NET29-1 (provider side): {@link MempoolTxProvider#unannounce} withdraws an id the serve round
 * could not fit in its reply, so the next round re-announces it instead of letting it sit in the
 * announced set — already claimed fully served — forever.
 */
final class Regression_net29_1_mempool_provider_unannounce {

  // Two minimal standalone Conway txs (distinct inputs → distinct txids), from cardano-cli
  // `transaction build-raw` (1 dummy input, 1 output, empty witness set).
  private static final byte[] TX1 =
      HexFormat.of()
          .parseHex(
              "84a300d9010281825820000000000000000000000000000000000000000000000000000000000000"
                  + "000000018182581d601faeec190a498f3f9fe91511c9e76b12c07d7d4f25184d536304397"
                  + "91a000f42400200a0f5f6");
  private static final byte[] TX2 =
      HexFormat.of()
          .parseHex(
              "84a300d9010281825820111111111111111111111111111111111111111111111111111111111111"
                  + "111100018182581d601faeec190a498f3f9fe91511c9e76b12c07d7d4f25184d536304397"
                  + "91a000f42400200a0f5f6");

  @Test
  void unannouncedIdIsReAnnouncedOnTheNextRound() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    Mempool.Tx t1 = Mempool.Tx.decode(TX1);
    Mempool.Tx t2 = Mempool.Tx.decode(TX2);
    mempool.add(t1);
    mempool.add(t2);
    MempoolTxProvider provider = MempoolTxProvider.unsafeAllowRelaxed(mempool);

    List<TxProvider.Entry> first = provider.entriesFrom(0, 10);
    assertEquals(2, first.size(), "both txs announced");
    assertEquals(0, provider.entriesFrom(0, 10).size(), "nothing new while all are announced");

    // The serve round truncated t2's body out of its reply: withdraw it.
    provider.unannounce(t2.transaction().txId());

    List<TxProvider.Entry> again = provider.entriesFrom(0, 10);
    assertEquals(1, again.size(), "the withdrawn id is re-announced on the next round");
    assertArrayEquals(t2.transaction().txId(), again.get(0).txId());
    assertEquals(
        0, provider.entriesFrom(0, 10).size(), "and only once — the dedup set still holds");
  }

  @Test
  void unannounceOfUnknownIdStillResetsTheFastPath() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    Mempool.Tx t1 = Mempool.Tx.decode(TX1);
    mempool.add(t1);
    MempoolTxProvider provider = MempoolTxProvider.unsafeAllowRelaxed(mempool);

    assertEquals(1, provider.entriesFrom(0, 10).size());
    assertEquals(0, provider.entriesFrom(0, 10).size(), "claimed fully served");
    provider.unannounce(new byte[32]);
    // A rescan happens (no short-circuit on the stale version); t1 stays deduplicated.
    assertEquals(0, provider.entriesFrom(0, 10).size());
  }
}
