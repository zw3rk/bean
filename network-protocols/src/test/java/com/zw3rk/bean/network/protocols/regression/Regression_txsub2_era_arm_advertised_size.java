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
package com.zw3rk.bean.network.protocols.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (observed live, mainnet cutover 2026-07-19): stock cardano-node relays advertise
 * a transaction's {@code SizeInBytes} counting the <b>HardFork era arm</b> {@code [eraIndex,
 * #6.24(bstr .cbor tx)]} — 2 bytes more (array header + small-int era index) than bean's model
 * {@code txWireSize = innerLen + tag-24 overhead}, which deliberately excludes the arm (see
 * {@code TxSubmission2.txWireSize}'s #127 note). All three mainnet relays (cardano-node
 * 10.7/11.0) produced the identical delta — e.g. advertised 1766 = 2 (era arm) + 2 (tag 0xd818)
 * + 3 (bstr header) + 1759 (tx) vs bean's computed 1764 — and bean's byte-exact equality check
 * raised {@code PROTOCOL_STATE} and ended the responder, churning every inbound relay session
 * on the block producer (mempool intake + forged-block diffusion path).
 *
 * <p>The fix (owner call, 2026-07-19: STRICT — no tolerance band) accepted exactly the TWO
 * known-correct accountings — bean's ledger model and the stock node's era-arm-inclusive form (+2).
 * HC20 (OWNER 2026-11-16) supersedes the strict posture with upstream V2's band: the returned size
 * ({@code TxSubmission2.advertisedTxSize}, the era-arm-inclusive form) may differ from the
 * advertised one by at most 32 bytes, so both forms stay accepted and only a delta beyond 32 is a
 * violation ({@code Regression_hc20_txsub2_v1_bare_size_accounting} pins both boundaries). The txid
 * binding stays the hard anti-spoof reject throughout.
 */
final class Regression_txsub2_era_arm_advertised_size {

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  // A Conway transaction: the 4-element [body, witness_set, is_valid, auxiliary_data/null].
  private static byte[] conwayTx(int n) {
    byte[] body = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(n).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] bodyHash(byte[] tx) {
    CborReader r = new CborReader(MemorySegment.ofArray(tx));
    r.readArrayHeader();
    return Blake2b.hash256(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
  }

  private record Pulled(List<byte[]> received, CountDownLatch latch, Thread server) {}

  /** Loopback: provider advertises {@code advertisedSize} for the tx; returns what got through. */
  private Pulled pull(byte[] tx, long advertisedSize, ProtocolViolationLog violations)
      throws IOException {
    TxProvider.Entry entry = new TxProvider.Entry(bodyHash(tx), advertisedSize, tx);
    TxProvider provider = (fromIndex, max) -> fromIndex == 0 ? List.of(entry) : List.of();

    List<byte[]> received = new CopyOnWriteArrayList<>();
    CountDownLatch latch = new CountDownLatch(1);
    TxConsumer consumer =
        new TxConsumer() {
          @Override
          public boolean hasTx(byte[] txId) {
            return false;
          }

          @Override
          public void receive(byte[] gotTx) {
            received.add(gotTx);
            latch.countDown();
          }
        };

    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();

    Thread server =
        Thread.ofVirtual()
            .start(
                new TxSubmission2Server(
                        serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
                        consumer,
                        "test-peer",
                        violations)
                    ::run);
    Thread.ofVirtual()
        .start(
            new TxSubmission2Client(
                    clientMux.channel(MiniProtocolId.TX_SUBMISSION2),
                    provider,
                    () -> TxSubmission2.CONWAY_ERA)
                ::run);
    return new Pulled(received, latch, server);
  }

  /**
   * The live defect: the stock cardano-node era-arm-inclusive size (+2) must be accepted exactly —
   * no violation recorded, tx admitted, responder alive.
   */
  @Test
  @Timeout(20)
  void eraArmInclusiveAdvertisedSizeIsAcceptedSilently() throws Exception {
    byte[] tx = conwayTx(1);
    List<ProtocolViolation> flagged = new CopyOnWriteArrayList<>();
    Pulled p = pull(tx, TxSubmission2.txWireSize(tx.length) + 2, ProtocolViolationLog.counting(flagged::add));

    assertTrue(
        p.latch().await(10, TimeUnit.SECONDS),
        "a stock cardano-node's era-arm-inclusive advertised size (+2) must be accepted");
    assertArrayEquals(tx, p.received().get(0));
    assertTrue(p.server().isAlive(), "the responder keeps pulling (no disconnect)");
    assertEquals(0, flagged.size(), "the known stock accounting is not even flagged");
  }

  /**
   * A delta beyond upstream's 32-byte band stays a violation. HC20 (OWNER 2026-11-16): this used
   * to pin {@code txWireSize + 30} as a violation under the strict 2026-07-19 posture; that size is
   * 28 above the returned size and now accepted, so the case is one byte past the band instead.
   */
  @Test
  @Timeout(20)
  void aDeltaBeyondTheToleranceIsStillAViolation() throws Exception {
    byte[] tx = conwayTx(3);
    List<ProtocolViolation> flagged = new CopyOnWriteArrayList<>();
    Pulled p =
        pull(
            tx,
            TxSubmission2.advertisedTxSize(tx.length) + 33,
            ProtocolViolationLog.counting(flagged::add));

    assertFalse(p.latch().await(2, TimeUnit.SECONDS), "a delta beyond 32 is not admitted");
    assertTrue(p.received().isEmpty());
    assertTrue(flagged.size() >= 1, "the violation is recorded against the peer");
  }
}
