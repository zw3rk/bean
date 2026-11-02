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
package com.zw3rk.bean.network.protocols.txsubmission2;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import java.io.IOException;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * Round trips per batch for the four inbound loops: V1 serial, V1 pipelined, V2 without and V2 with
 * {@code -Dcardano.bean.txsub2.ingest.pipeline}.
 *
 * <p>The default test is deterministic: a scripted provider holds each body request unanswered
 * until it sees whether the acknowledging txid request arrives without the bodies. A pipelined loop
 * sends it in the same flight (one round trip per batch); a serial one cannot, since it waits for
 * the bodies (two). That pins the property that V2 with the flag is not a throughput regression
 * against V1 pipelined, without a wall-clock ratio.
 *
 * <p>The wall-clock intake rates over a loopback bearer with a {@link #ONE_WAY_MS} ms one-way delay
 * are a measurement, run only with {@code BEAN_PERF=1} in the environment.
 */
final class TxSubmission2InboundThroughputTest {

  private static final int TXS = 400;
  private static final long ONE_WAY_MS = 10;

  private final List<Mux> muxes = new ArrayList<>();

  @AfterEach
  void tearDown() {
    muxes.forEach(Mux::close);
  }

  /** An output stream that delivers each write {@link #ONE_WAY_MS} ms later, in order. */
  private static final class Delayed extends OutputStream {
    private record Chunk(long dueNanos, byte[] bytes) {}

    private final LinkedBlockingQueue<Chunk> queue = new LinkedBlockingQueue<>();

    Delayed(PipedOutputStream sink) {
      Thread.ofVirtual()
          .start(
              () -> {
                try {
                  while (true) {
                    Chunk c = queue.take();
                    long wait = c.dueNanos() - System.nanoTime();
                    if (wait > 0) {
                      TimeUnit.NANOSECONDS.sleep(wait);
                    }
                    sink.write(c.bytes());
                    sink.flush();
                  }
                } catch (InterruptedException | IOException closed) {
                  // the test is over
                }
              });
    }

    @Override
    public void write(int b) {
      write(new byte[] {(byte) b}, 0, 1);
    }

    @Override
    public void write(byte[] b, int off, int len) {
      queue.add(
          new Chunk(
              System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ONE_WAY_MS),
              Arrays.copyOfRange(b, off, off + len)));
    }
  }

  private static byte[] tx(int n) {
    byte[] body = new CborWriter().writeMapHeader(1).writeUInt(0).writeUInt(n).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] txId(byte[] tx) {
    CborReader reader = new CborReader(MemorySegment.ofArray(tx));
    reader.readArrayHeader();
    return Blake2b.hash256(reader.readRawItem().toArray(ValueLayout.JAVA_BYTE));
  }

  /** Transactions per second for one loop. */
  private double rate(TxInboundLogic logic, boolean pipeline) throws Exception {
    List<TxProvider.Entry> pool = new ArrayList<>();
    for (int i = 0; i < TXS; i++) {
      byte[] tx = tx(i);
      pool.add(new TxProvider.Entry(txId(tx), TxSubmission2.advertisedTxSize(tx.length), tx));
    }
    TxProvider provider =
        (from, max) -> pool.subList(Math.min(from, pool.size()), Math.min(from + max, pool.size()));
    CountDownLatch all = new CountDownLatch(TXS);
    TxConsumer consumer =
        new TxConsumer() {
          @Override
          public boolean hasTx(byte[] txId) {
            return false;
          }

          @Override
          public void receive(byte[] tx) {
            all.countDown();
          }

          @Override
          public Verdict admit(byte[] tx) {
            all.countDown();
            return Verdict.ACCEPTED;
          }
        };
    PipedInputStream clientIn = new PipedInputStream(1 << 20);
    PipedInputStream serverIn = new PipedInputStream(1 << 20);
    Mux client = new Mux(new StreamBearer(clientIn, new Delayed(new PipedOutputStream(serverIn))));
    Mux server = new Mux(new StreamBearer(serverIn, new Delayed(new PipedOutputStream(clientIn))));
    muxes.add(client);
    muxes.add(server);
    client.start();
    server.start();
    long start = System.nanoTime();
    Thread.ofVirtual()
        .start(
            new TxSubmission2Server(
                    server.responderChannel(MiniProtocolId.TX_SUBMISSION2),
                    consumer,
                    "bench",
                    ProtocolViolationLog.counting(v -> {}),
                    new TxIngestActivity(System::nanoTime),
                    TxSubmission2Server.IdlePolicy.defaults(),
                    () -> {},
                    pipeline,
                    logic)
                ::run);
    Thread.ofVirtual()
        .start(
            new TxSubmission2Client(
                    client.channel(MiniProtocolId.TX_SUBMISSION2),
                    provider,
                    () -> TxSubmission2.CONWAY_ERA)
                ::run);
    assertTrue(all.await(60, TimeUnit.SECONDS), "all txs pulled");
    double seconds = (System.nanoTime() - start) / 1e9;
    return TXS / seconds;
  }

  private static TxInboundLogic v2() {
    TxInboundV2Policy p = TxInboundV2Policy.defaults().withInitDelayNanos(0);
    return new TxInboundLogic(
        TxSubmissionLogicVersion.V2,
        new TxInboundV2Registry(p, System::nanoTime, 5, l -> false),
        0);
  }

  /** What the scripted provider saw: body requests, and those the next txid request overtook. */
  private record Flights(int bodyRequests, int overtaken) {}

  /**
   * Pull {@code n} novel txs through a provider that, on each body request, waits up to 300 ms for
   * another request before answering it.
   */
  private Flights flights(TxInboundLogic logic, boolean pipeline, int n) throws Exception {
    List<byte[]> txs = new ArrayList<>();
    java.util.Map<String, byte[]> byId = new java.util.HashMap<>();
    for (int i = 0; i < n; i++) {
      byte[] tx = tx(i);
      txs.add(tx);
      byId.put(java.util.HexFormat.of().formatHex(txId(tx)), tx);
    }
    CountDownLatch all = new CountDownLatch(n);
    TxConsumer consumer =
        new TxConsumer() {
          @Override
          public boolean hasTx(byte[] txId) {
            return false;
          }

          @Override
          public void receive(byte[] tx) {
            all.countDown();
          }

          @Override
          public Verdict admit(byte[] tx) {
            all.countDown();
            return Verdict.ACCEPTED;
          }
        };
    PipedInputStream clientIn = new PipedInputStream(1 << 20);
    PipedInputStream serverIn = new PipedInputStream(1 << 20);
    Mux client = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    Mux server = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    muxes.add(client);
    muxes.add(server);
    client.start();
    server.start();
    Thread.ofVirtual()
        .start(
            new TxSubmission2Server(
                    server.responderChannel(MiniProtocolId.TX_SUBMISSION2),
                    consumer,
                    "flights",
                    ProtocolViolationLog.counting(v -> {}),
                    new TxIngestActivity(System::nanoTime),
                    TxSubmission2Server.IdlePolicy.defaults(),
                    () -> {},
                    pipeline,
                    logic)
                ::run);
    var provider = client.channel(MiniProtocolId.TX_SUBMISSION2);
    provider.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    int cursor = 0;
    int bodyRequests = 0;
    int overtaken = 0;
    TxSubmission2Message pending = null;
    while (all.getCount() > 0) {
      TxSubmission2Message m =
          pending != null ? pending : provider.receive(TxSubmission2::decode, 10_000_000_000L);
      pending = null;
      if (m instanceof TxSubmission2Message.RequestTxIds r) {
        int k = Math.min(r.reqNo(), n - cursor);
        if (k == 0 && r.blocking()) {
          break; // nothing left: hold the blocking request, as a quiet provider does
        }
        List<TxSubmission2Message.TxIdAndSize> ids = new ArrayList<>();
        for (int i = 0; i < k; i++) {
          byte[] tx = txs.get(cursor++);
          ids.add(
              new TxSubmission2Message.TxIdAndSize(
                  txId(tx), TxSubmission2.advertisedTxSize(tx.length)));
        }
        provider.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxIds(ids)));
      } else if (m instanceof TxSubmission2Message.RequestTxs r) {
        bodyRequests++;
        try {
          pending = provider.receive(TxSubmission2::decode, 300_000_000L);
          if (pending instanceof TxSubmission2Message.RequestTxIds) {
            overtaken++; // the acknowledging request came without waiting for the bodies
          }
        } catch (com.zw3rk.bean.network.mux.MuxException waitedForTheBodies) {
          // nothing more: the loop waits for this reply first
        }
        List<byte[]> bodies = new ArrayList<>();
        for (byte[] id : r.txIds()) {
          bodies.add(byId.get(java.util.HexFormat.of().formatHex(id)));
        }
        provider.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(bodies)));
      }
    }
    assertTrue(all.await(10, TimeUnit.SECONDS), "all txs pulled");
    return new Flights(bodyRequests, overtaken);
  }

  @Test
  @Timeout(120)
  void pipelinedLoopsSendTheAcknowledgementWithTheBodyRequestSerialLoopsDoNot() throws Exception {
    int n = 50; // five 10-txid batches
    Flights v1Pipelined = flights(TxInboundLogic.v1(), true, n);
    Flights v2Pipelined = flights(v2(), true, n);
    Flights v1Serial = flights(TxInboundLogic.v1(), false, n);
    Flights v2Serial = flights(v2(), false, n);
    System.out.printf(
        "[txsub-flights] body requests / overtaken by the next txid request: V1 pipelined %s,"
            + " V2 pipelined %s, V1 serial %s, V2 %s%n",
        v1Pipelined, v2Pipelined, v1Serial, v2Serial);
    assertEquals(new Flights(5, 5), v1Pipelined, "one round trip per batch");
    assertEquals(v1Pipelined, v2Pipelined, "V2 with the flag pipelines exactly as V1 does");
    assertEquals(new Flights(5, 0), v1Serial, "two round trips per batch");
    assertEquals(new Flights(5, 0), v2Serial, "upstream's rule: acknowledge once resolved");
  }

  @Test
  @Timeout(240)
  @EnabledIfEnvironmentVariable(named = "BEAN_PERF", matches = "1")
  void intakeRatesOverADelayedLoopback() throws Exception {
    double v1Serial = rate(TxInboundLogic.v1(), false);
    double v1Pipelined = rate(TxInboundLogic.v1(), true);
    double v2 = rate(v2(), false);
    double v2Pipelined = rate(v2(), true);
    System.out.printf(
        "[txsub-intake] %d txs, %d ms one-way: V1 serial %.0f tx/s, V1 pipelined %.0f tx/s,"
            + " V2 %.0f tx/s, V2 pipelined %.0f tx/s%n",
        TXS, ONE_WAY_MS, v1Serial, v1Pipelined, v2, v2Pipelined);
  }
}
