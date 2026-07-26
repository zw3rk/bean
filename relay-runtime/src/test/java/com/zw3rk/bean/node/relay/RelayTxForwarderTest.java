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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2WireSizes;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Unit tests for {@link RelayTxForwarder} — the non-validating, bounded, de-duplicated inbound-tx
 * conduit (TxConsumer in, TxProvider out). Covers the Phase-3 tx-forward half: buffer + offer,
 * dedup, malformed-drop, bounded eviction, and the event-driven {@code awaitChange}.
 */
final class RelayTxForwarderTest {

  /**
   * A minimal, decode-valid standalone tx [body, witnesses, is_valid, aux]; body {0:n} varies it.
   */
  private static byte[] tx(int n) {
    return tx(n, 0);
  }

  private static byte[] tx(int n, int payloadBytes) {
    byte[] body = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(n).toByteArray();
    if (payloadBytes > 0) {
      byte[] payload = new byte[payloadBytes];
      payload[0] = (byte) n;
      body =
          new CborWriter()
              .writeMapHeader(2)
              .writeUInt(0)
              .writeUInt(n)
              .writeUInt(1)
              .writeBytes(payload)
              .toByteArray();
    }
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0) // witness set
        .writeBool(true) // is_valid
        .writeNull() // auxiliary_data
        .toByteArray();
  }

  private static byte[] txId(int n) {
    return RelayTxForwarder.txIdOf(tx(n));
  }

  @Test
  void aReceivedTxIsBufferedAndOfferedToTheProvider() {
    RelayTxForwarder forwarder = new RelayTxForwarder(16);
    forwarder.receive(tx(1));

    assertEquals(1, forwarder.buffered());
    assertEquals(tx(1).length, forwarder.bufferedBytes());
    assertTrue(forwarder.hasTx(txId(1)));
    assertFalse(forwarder.hasTx(txId(2)));

    List<TxProvider.Entry> entries = forwarder.entriesFrom(0, 10);
    assertEquals(1, entries.size());
    assertArrayEquals(txId(1), entries.get(0).txId());
    assertArrayEquals(tx(1), entries.get(0).tx());
    assertEquals(TxSubmission2WireSizes.txWireSize(tx(1).length), entries.get(0).size());
  }

  @Test
  void aDuplicateTxIsNotBufferedTwice() {
    RelayTxForwarder forwarder = new RelayTxForwarder(16);
    forwarder.receive(tx(1));
    forwarder.receive(tx(1));
    assertEquals(1, forwarder.buffered(), "the same tx id is buffered once");
  }

  @Test
  void aMalformedTxIsDroppedNotForwarded() {
    RelayTxForwarder forwarder = new RelayTxForwarder(16);
    forwarder.receive(new byte[] {0x00}); // a bare uint — not a [body, …] envelope
    forwarder.receive(new byte[0]); // empty
    assertEquals(0, forwarder.buffered(), "undecodable txs are dropped, never forwarded upstream");
  }

  @Test
  void theBufferEvictsTheOldestWhenFull() {
    RelayTxForwarder forwarder = new RelayTxForwarder(2);
    forwarder.receive(tx(1));
    forwarder.receive(tx(2));
    forwarder.receive(tx(3)); // evicts tx(1)

    assertEquals(2, forwarder.buffered());
    assertFalse(forwarder.hasTx(txId(1)), "oldest evicted");
    assertTrue(forwarder.hasTx(txId(2)));
    assertTrue(forwarder.hasTx(txId(3)));
    List<TxProvider.Entry> entries = forwarder.entriesFrom(0, 10);
    assertArrayEquals(txId(2), entries.get(0).txId());
    assertArrayEquals(txId(3), entries.get(1).txId());
  }

  @Test
  void theByteBudgetEvictsTheOldestUntilTheNewTxFits() {
    byte[] tx1 = tx(1, 64);
    byte[] tx2 = tx(2, 64);
    byte[] tx3 = tx(3, 64);
    RelayTxForwarder forwarder = new RelayTxForwarder(16, tx1.length + tx2.length);

    forwarder.receive(tx1);
    forwarder.receive(tx2);
    forwarder.receive(tx3); // evicts tx1 by byte pressure

    assertEquals(2, forwarder.buffered());
    assertTrue(forwarder.bufferedBytes() <= tx1.length + tx2.length);
    assertFalse(forwarder.hasTx(RelayTxForwarder.txIdOf(tx1)), "oldest tx shed first");
    assertTrue(forwarder.hasTx(RelayTxForwarder.txIdOf(tx2)));
    assertTrue(forwarder.hasTx(RelayTxForwarder.txIdOf(tx3)));
  }

  @Test
  void oneTxLargerThanTheByteBudgetIsDropped() {
    byte[] large = tx(1, 128);
    RelayTxForwarder forwarder = new RelayTxForwarder(16, large.length - 1L);

    forwarder.receive(large);

    assertEquals(0, forwarder.buffered(), "oversized tx is not retained");
    assertEquals(0, forwarder.bufferedBytes());
    assertFalse(forwarder.hasTx(RelayTxForwarder.txIdOf(large)));
  }

  @Test
  void entriesFromHonoursFromIndexAndMax() {
    RelayTxForwarder forwarder = new RelayTxForwarder(16);
    forwarder.receive(tx(1));
    forwarder.receive(tx(2));
    forwarder.receive(tx(3));

    List<TxProvider.Entry> page = forwarder.entriesFrom(1, 1);
    assertEquals(1, page.size());
    assertArrayEquals(txId(2), page.get(0).txId());
  }

  @Test
  @Timeout(5)
  void awaitChangeWakesTheInstantATxArrives() throws Exception {
    RelayTxForwarder forwarder = new RelayTxForwarder(16);
    long v0 = forwarder.changeVersion();

    CompletableFuture<Void> parked =
        CompletableFuture.runAsync(() -> forwarder.awaitChange(v0, Duration.ofSeconds(4)));
    Thread.sleep(100);
    forwarder.receive(tx(1));

    parked.get(2, TimeUnit.SECONDS); // returns promptly once the version bumps
    assertTrue(forwarder.changeVersion() != v0, "the version advanced on receive");
  }
}
