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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Client;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Server;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (TD-1 / #181): the N2N {@code tx-diffuse} thread that pushes bean's mempool to a peer
 * ({@link TxSubmission2Client#run}, started per-connection by {@code N2nDuplex.start}) must NOT die
 * on one peer's <b>bearer-write</b> failure.
 *
 * <p>Live symptom on the leios producer (magic 164): a valid pool-registration tx was accepted into
 * the mempool over N2C, but the diffusion thread had already crashed —
 *
 * <pre>[uncaught] thread tx-diffuse died: MuxException: bearer write failed (on inbound:/10.2.0.1)
 * </pre>
 *
 * — when the flapping WG-forwarder link ({@code 10.2.0.1}) dropped mid-write. {@link
 * TxSubmission2Client#run} caught a {@link MuxException} on the <em>receive</em> side but left the
 * three {@code channel.send(...)} calls (Init / ReplyTxIds / ReplyTxs) unguarded, so a write
 * failure propagated out uncaught and killed the thread. With the single {@code --target} follow
 * that one thread <em>is</em> the producer's diffusion path, so the tx never reached a Musashi
 * forger.
 *
 * <p>The fix is transport-failure isolation, per peer, with no change to diffusion semantics: a
 * {@link MuxException} (the peer's bearer/mux is gone) ends only <em>that</em> peer's diffusion
 * loop cleanly — exactly as the receive side already did — while every other peer keeps being
 * served.
 *
 * <p>RED against the pre-fix code: the write to the dead peer throws a {@code MuxException} out of
 * {@code run()}, which the thread's uncaught-exception handler records — {@link
 * #oneDeadPeersBearerWriteDoesNotKillDiffusionToTheOthers} then fails its {@code
 * assertNull(uncaught)}.
 */
final class Regression_txdiffuse_peer_write_failure_isolated {

  private final List<Mux> muxes = new CopyOnWriteArrayList<>();

  @AfterEach
  void tearDown() {
    for (Mux mux : muxes) {
      mux.close();
    }
  }

  /** A minimal Conway tx: {@code [body, witness_set, is_valid, auxiliary_data]}. */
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

  /** The txid is Blake2b-256 over the first array element (the transaction body). */
  private static byte[] bodyHash(byte[] tx) {
    CborReader r = new CborReader(MemorySegment.ofArray(tx));
    r.readArrayHeader();
    return Blake2b.hash256(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
  }

  private static TxConsumer recording(List<byte[]> received, CountDownLatch pulled) {
    return new TxConsumer() {
      @Override
      public boolean hasTx(byte[] txId) {
        return false; // never already-have, so every advertised tx is requested
      }

      @Override
      public void receive(byte[] tx) {
        received.add(tx);
        pulled.countDown();
      }
    };
  }

  /** An input stream that blocks until closed — a peer that never speaks back. */
  private static InputStream blockingUntilClosed() {
    return new InputStream() {
      private boolean closed = false;

      @Override
      public synchronized int read() {
        while (!closed) {
          try {
            wait(200);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return -1;
          }
        }
        return -1;
      }

      @Override
      public int read(byte[] b, int off, int len) {
        int c = read();
        return c < 0 ? -1 : 0;
      }

      @Override
      public synchronized void close() {
        closed = true;
        notifyAll();
      }
    };
  }

  /** An output stream whose every write fails — a dead/flapping bearer link (the WG forwarder). */
  private static OutputStream alwaysFailingWrites() {
    return new OutputStream() {
      @Override
      public void write(int b) throws IOException {
        throw new IOException("simulated dead peer link (WG flap)");
      }

      @Override
      public void write(byte[] b, int off, int len) throws IOException {
        throw new IOException("simulated dead peer link (WG flap)");
      }
    };
  }

  /**
   * Start a healthy loopback peer: a real {@link TxSubmission2Server} (consumer) pulls our mempool
   * from a {@link TxSubmission2Client} (provider) over an in-memory duplex bearer. Returns the
   * provider (diffuse) thread so the test can assert it stays alive.
   */
  private Thread startHealthyPeer(TxProvider provider, List<byte[]> received, CountDownLatch pulled)
      throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    Mux clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    Mux serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    muxes.add(clientMux);
    muxes.add(serverMux);
    clientMux.start();
    serverMux.start();

    Thread.ofVirtual()
        .name("serve-txsub")
        .start(
            new TxSubmission2Server(
                    serverMux.responderChannel(MiniProtocolId.TX_SUBMISSION2),
                    recording(received, pulled))
                ::run);
    return Thread.ofVirtual()
        .name("tx-diffuse-healthy")
        .start(
            new TxSubmission2Client(clientMux.channel(MiniProtocolId.TX_SUBMISSION2), provider)
                ::run);
  }

  @Test
  @Timeout(30)
  void oneDeadPeersBearerWriteDoesNotKillDiffusionToTheOthers()
      throws IOException, InterruptedException {
    byte[] tx = conwayTx(42);
    TxProvider.Entry entry =
        new TxProvider.Entry(bodyHash(tx), TxSubmission2.txWireSize(tx.length), tx);
    // A pure, stateless provider: index 0 offers the one mempool tx. Shared safely across peers
    // (each client carries its own cursor), exactly as MempoolTxProvider is in production.
    TxProvider provider = (fromIndex, max) -> fromIndex == 0 ? List.of(entry) : List.of();

    // Two healthy peers that must keep receiving the diffused tx.
    List<List<byte[]>> receivedPerPeer = new ArrayList<>();
    List<CountDownLatch> pulledPerPeer = new ArrayList<>();
    List<Thread> healthyDiffuseThreads = new ArrayList<>();
    for (int i = 0; i < 2; i++) {
      List<byte[]> received = new CopyOnWriteArrayList<>();
      CountDownLatch pulled = new CountDownLatch(1);
      receivedPerPeer.add(received);
      pulledPerPeer.add(pulled);
      healthyDiffuseThreads.add(startHealthyPeer(provider, received, pulled));
    }

    // The failing peer: its bearer write throws immediately (the flapping 10.2.0.1 link). run()'s
    // first act is channel.send(Init), so the write fails at once. We capture whatever escapes the
    // diffuse thread — pre-fix, an uncaught MuxException("bearer write failed").
    Mux failingMux = new Mux(new StreamBearer(blockingUntilClosed(), alwaysFailingWrites()));
    muxes.add(failingMux);
    failingMux.start();
    AtomicReference<Throwable> uncaught = new AtomicReference<>();
    Thread badDiffuse =
        Thread.ofVirtual()
            .unstarted(
                new TxSubmission2Client(failingMux.channel(MiniProtocolId.TX_SUBMISSION2), provider)
                    ::run);
    badDiffuse.setName("tx-diffuse-dead-peer");
    badDiffuse.setUncaughtExceptionHandler((t, e) -> uncaught.set(e));
    badDiffuse.start();

    // (b) the failing peer is dropped: its diffusion loop ends (the bearer is gone)...
    badDiffuse.join(TimeUnit.SECONDS.toMillis(10));
    assertFalse(badDiffuse.isAlive(), "the dead-peer diffusion loop must terminate, not hang");
    // (a) ...cleanly — a bearer-write failure must NOT surface as an uncaught exception that kills
    // the thread. This is the assertion that is RED before the fix.
    assertNull(
        uncaught.get(),
        "a peer's bearer-write failure must not kill tx-diffuse with an uncaught exception");

    // (c) the OTHER peers still receive the diffused tx...
    for (int i = 0; i < pulledPerPeer.size(); i++) {
      assertTrue(
          pulledPerPeer.get(i).await(15, TimeUnit.SECONDS),
          "healthy peer " + i + " must still be served the mempool tx");
      assertArrayEquals(
          tx, receivedPerPeer.get(i).get(0), "healthy peer " + i + " receives the exact tx bytes");
    }
    // ...and their diffuse threads survive (they hold the reply open for further mempool txs).
    for (int i = 0; i < healthyDiffuseThreads.size(); i++) {
      assertTrue(
          healthyDiffuseThreads.get(i).isAlive(),
          "healthy peer " + i + " diffusion thread must stay alive after serving");
    }
  }
}
