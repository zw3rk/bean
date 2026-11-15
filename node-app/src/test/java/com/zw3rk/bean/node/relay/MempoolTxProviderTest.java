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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link MempoolTxProvider} must announce a transaction submitted <em>after</em> an earlier one has
 * drained from the mempool — even though the snapshot has re-indexed. Regression for the magic-164
 * pool-registration run where the 2nd tx of a sequence was silently never diffused: the provider
 * used a positional cursor into a draining snapshot, so after tx#1 landed (snapshot emptied) the
 * cursor pointed past tx#2 (now at index 0) and tx#2 was never announced. A tx that originates here
 * (an N2C submission) is never re-learned from a block, so this skip lost it permanently.
 */
final class MempoolTxProviderTest {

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
  void announcesATxSubmittedAfterAnEarlierOneDrained() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    Mempool.Tx t1 = Mempool.Tx.decode(TX1);
    Mempool.Tx t2 = Mempool.Tx.decode(TX2);
    MempoolTxProvider provider = MempoolTxProvider.unsafeAllowRelaxed(mempool);

    mempool.add(t1);
    List<TxProvider.Entry> first = provider.entriesFrom(0, 10);
    assertEquals(1, first.size(), "t1 is announced");
    assertArrayEquals(t1.transaction().txId(), first.get(0).txId());

    // t1 lands in a block → drained; t2 is submitted afterwards (now snapshot index 0). The cursor
    // the consumer next passes (1, advanced past t1) is now stale relative to the re-indexed
    // snapshot.
    mempool.remove(List.of(t1.transaction().txId()));
    mempool.add(t2);

    List<TxProvider.Entry> after = provider.entriesFrom(1, 10);
    assertEquals(1, after.size(), "t2 (submitted after t1 drained) must still be announced");
    assertArrayEquals(t2.transaction().txId(), after.get(0).txId());
  }

  @Test
  void doesNotReAnnounceATxAlreadyAnnounced() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    Mempool.Tx t1 = Mempool.Tx.decode(TX1);
    MempoolTxProvider provider = MempoolTxProvider.unsafeAllowRelaxed(mempool);

    mempool.add(t1);
    assertEquals(1, provider.entriesFrom(0, 10).size(), "first announce");
    assertEquals(
        0, provider.entriesFrom(0, 10).size(), "not re-announced while still in the mempool");
  }

  @Test
  void relaxedMempoolIsNotAnnouncedByDefault() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    Mempool.Tx t1 = Mempool.Tx.decode(TX1);
    assertTrue(mempool.add(t1), "relaxed mempool can hold witness-valid txs");
    MempoolTxProvider provider = new MempoolTxProvider(mempool);

    List<TxProvider.Entry> entries = provider.entriesFrom(0, 10);

    assertTrue(entries.isEmpty(), "relaxed snapshot-less contents are not safe to diffuse");
    assertEquals(1, mempool.size(), "the diffusion gate does not mutate the mempool");
  }

  @Test
  void fullValidationMempoolIsAnnouncedByDefault() {
    Mempool.Tx t1 = Mempool.Tx.decode(standaloneTx(filled(32, 0x0A), 5_000));
    Mempool mempool = fullValidationMempoolWith(t1);
    MempoolTxProvider provider = new MempoolTxProvider(mempool);

    List<TxProvider.Entry> entries = provider.entriesFrom(0, 10);

    assertEquals(1, entries.size(), "full-validation contents are safe to diffuse");
    assertArrayEquals(t1.transaction().txId(), entries.get(0).txId());
  }

  private static Mempool fullValidationMempoolWith(Mempool.Tx tx) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (Transaction.Input input : tx.transaction().inputs()) {
      tip.put(input, UtxoEntry.ofCoin(5_000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    assertTrue(mempool.add(tx), "fixture tx must pass full validation");
    return mempool;
  }

  private static byte[] standaloneTx(byte[] inputId, long coin) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(coin)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
