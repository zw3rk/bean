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
 * HC20: the V1 ingest loop accepted a returned tx only when the advertised size was bean's model
 * ({@code txWireSize}) or the stock node's era-arm-inclusive form. amaru advertises the bare
 * standalone-tx CBOR length ({@code to_cbor(tx).len()}, {@code
 * amaru-mempool/src/strategies/in_memory_mempool.rs:77}), 3-7 bytes below both, so the first body
 * from an amaru peer ended ingest from it for good. Also: V1 requested a txid once per
 * announcement; a re-advertised id is now requested once.
 *
 * <p>OWNER 2026-11-16 (supersedes the 2026-07-19 "no tolerance band" call): V1 now judges the size
 * as upstream V2 and amaru do. The returned size is the {@code GenTx (HardForkBlock xs)} {@code
 * txWireSize} of the body ({@code TxSubmission2.advertisedTxSize}: tag-24 wrapper + 2-byte era arm;
 * ouroboros-consensus 0ce94ef21 {@code HardFork/Combinator/Mempool.hs:312-324}, passed as {@code
 * txSize} at {@code Network/NodeToNode.hs:352-360}), and it may differ from the advertised size by
 * at most {@code const_MAX_TX_SIZE_DISCREPANCY} = 32 bytes, either sign, inclusive
 * (ouroboros-network 1.2.0.0 {@code Inbound/V2/Types.hs:102-103}, {@code V2.hs:423-431}; amaru
 * 0c2cc7be2 {@code tx_submission/responder.rs:45-47, 650-671}). The three former exact forms all
 * sit inside that band.
 */
final class Regression_hc20_txsub2_v1_bare_size_accounting {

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

  /**
   * A Conway tx whose body carries a 64-byte filler (key 7), so that the advertised size can sit 33
   * bytes below the returned size without going negative.
   */
  private static byte[] paddedConwayTx(int n) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeUInt(n)
            .writeUInt(7)
            .writeBytes(new byte[64])
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** The returned size upstream measures: the HardFork {@code GenTx} wire size of the body. */
  private static long returnedSize(byte[] tx) {
    return TxSubmission2.advertisedTxSize(tx.length);
  }

  private static byte[] bodyHash(byte[] tx) {
    CborReader r = new CborReader(MemorySegment.ofArray(tx));
    r.readArrayHeader();
    return Blake2b.hash256(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
  }

  private record Pulled(List<byte[]> received, CountDownLatch latch, Thread server) {}

  /** Loopback: the provider announces {@code entries} once; returns what the consumer admitted. */
  private Pulled pull(List<TxProvider.Entry> entries, ProtocolViolationLog violations)
      throws IOException {
    TxProvider provider = (fromIndex, max) -> fromIndex == 0 ? entries : List.of();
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

  private static TxProvider.Entry entry(byte[] tx, long advertised) {
    return new TxProvider.Entry(bodyHash(tx), advertised, tx);
  }

  /** (−) amaru's bare-length accounting is accepted: admitted, not flagged, responder alive. */
  @Test
  @Timeout(20)
  void amaruBareLengthIsAccepted() throws Exception {
    byte[] tx = conwayTx(1);
    List<ProtocolViolation> flagged = new CopyOnWriteArrayList<>();
    Pulled p = pull(List.of(entry(tx, tx.length)), ProtocolViolationLog.counting(flagged::add));
    assertTrue(p.latch().await(10, TimeUnit.SECONDS), "the bare-length advertisement is honest");
    assertArrayEquals(tx, p.received().get(0));
    assertTrue(p.server().isAlive(), "ingest from the peer continues");
    assertEquals(0, flagged.size());
  }

  /** Admitted, not flagged, responder alive. */
  private void assertAccepted(byte[] tx, long advertised) throws Exception {
    List<ProtocolViolation> flagged = new CopyOnWriteArrayList<>();
    Pulled p = pull(List.of(entry(tx, advertised)), ProtocolViolationLog.counting(flagged::add));
    assertTrue(
        p.latch().await(10, TimeUnit.SECONDS),
        "advertised " + advertised + " vs returned " + returnedSize(tx) + " is within 32");
    assertArrayEquals(tx, p.received().get(0));
    assertTrue(p.server().isAlive(), "ingest from the peer continues");
    assertEquals(0, flagged.size());
  }

  /** Not admitted, and the violation is recorded against the peer. */
  private void assertRefused(byte[] tx, long advertised) throws Exception {
    List<ProtocolViolation> flagged = new CopyOnWriteArrayList<>();
    Pulled p = pull(List.of(entry(tx, advertised)), ProtocolViolationLog.counting(flagged::add));
    assertFalse(
        p.latch().await(2, TimeUnit.SECONDS),
        "advertised " + advertised + " vs returned " + returnedSize(tx) + " is beyond 32");
    assertTrue(p.received().isEmpty());
    p.server().join(5_000);
    assertTrue(flagged.size() >= 1, "the violation is recorded against the peer");
  }

  /** (−) The upper boundary: returned + 32 is accepted (upstream's {@code <=}). */
  @Test
  @Timeout(20)
  void advertisedThirtyTwoAboveIsAccepted() throws Exception {
    byte[] tx = paddedConwayTx(10);
    assertAccepted(tx, returnedSize(tx) + 32);
  }

  /** (−) The lower boundary: returned − 32 is accepted. */
  @Test
  @Timeout(20)
  void advertisedThirtyTwoBelowIsAccepted() throws Exception {
    byte[] tx = paddedConwayTx(11);
    assertAccepted(tx, returnedSize(tx) - 32);
  }

  /**
   * CN39 (OWNER 2026-12-06, supersedes HC20 for V1): upstream V1 checks no size, so returned + 33
   * is accepted on the V1 loop. The band stays on the V2 inbound only.
   */
  @Test
  @Timeout(20)
  void advertisedThirtyThreeAboveIsAcceptedOnV1() throws Exception {
    byte[] tx = paddedConwayTx(12);
    assertAccepted(tx, returnedSize(tx) + 33);
  }

  /** CN39: returned - 33 is likewise accepted on V1; a wildly wrong size too (no size check). */
  @Test
  @Timeout(20)
  void advertisedThirtyThreeBelowAndWildSizesAreAcceptedOnV1() throws Exception {
    byte[] tx = paddedConwayTx(13);
    assertAccepted(tx, returnedSize(tx) - 33);
    byte[] tx2 = paddedConwayTx(16);
    assertAccepted(tx2, 5_000);
  }

  /** CN39 (-): the txid binding stays the hard reject on V1 — a wrong body is still a violation. */
  @Test
  @Timeout(20)
  void aWrongTxidBodyIsStillRefusedOnV1() throws Exception {
    byte[] advertisedTx = paddedConwayTx(17);
    byte[] other = paddedConwayTx(18);
    List<ProtocolViolation> flagged = new CopyOnWriteArrayList<>();
    TxProvider.Entry spoof = new TxProvider.Entry(bodyHash(advertisedTx), returnedSize(other), other);
    Pulled p = pull(List.of(spoof), ProtocolViolationLog.counting(flagged::add));
    assertFalse(p.latch().await(2, TimeUnit.SECONDS), "a spoofed body is not admitted");
    assertTrue(p.received().isEmpty());
    p.server().join(5_000);
    assertTrue(flagged.size() >= 1, "the violation is recorded against the peer");
  }

  /** (+) Former exact form: bean's per-era model (the #127 ledger accounting). */
  @Test
  @Timeout(20)
  void perEraWireSizeIsStillAccepted() throws Exception {
    byte[] tx = paddedConwayTx(14);
    assertAccepted(tx, TxSubmission2.txWireSize(tx.length));
  }

  /** (+) Former exact form: the stock node's era-arm-inclusive size, the returned size itself. */
  @Test
  @Timeout(20)
  void eraArmInclusiveWireSizeIsStillAccepted() throws Exception {
    byte[] tx = paddedConwayTx(15);
    assertAccepted(tx, TxSubmission2.txWireSize(tx.length) + 2);
  }

  /** (+) A txid announced twice in one window is requested — and admitted — once. */
  @Test
  @Timeout(20)
  void aReAdvertisedTxidIsRequestedOnce() throws Exception {
    byte[] tx = conwayTx(3);
    TxProvider.Entry e = entry(tx, TxSubmission2.txWireSize(tx.length));
    List<ProtocolViolation> flagged = new CopyOnWriteArrayList<>();
    Pulled p = pull(List.of(e, e), ProtocolViolationLog.counting(flagged::add));
    assertTrue(p.latch().await(10, TimeUnit.SECONDS));
    Thread.sleep(500); // a second (duplicate) body would arrive in the same reply
    assertEquals(1, p.received().size(), "one request, one body");
    assertEquals(0, flagged.size());
  }
}
