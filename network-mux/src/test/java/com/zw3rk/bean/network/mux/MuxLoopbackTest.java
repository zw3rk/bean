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
package com.zw3rk.bean.network.mux;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.foreign.ValueLayout;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Two muxes wired back-to-back over in-memory pipes, exercising framing, routing by mini-protocol,
 * and reassembly of messages that span multiple SDUs.
 */
final class MuxLoopbackTest {

  private Mux muxA;
  private Mux muxB;

  private void connect() throws IOException {
    PipedInputStream aIn = new PipedInputStream(1 << 16);
    PipedInputStream bIn = new PipedInputStream(1 << 16);
    PipedOutputStream aOut = new PipedOutputStream(bIn); // A writes -> B reads
    PipedOutputStream bOut = new PipedOutputStream(aIn); // B writes -> A reads
    muxA = new Mux(new StreamBearer(aIn, aOut));
    muxB = new Mux(new StreamBearer(bIn, bOut));
    muxA.start();
    muxB.start();
  }

  @AfterEach
  void tearDown() {
    if (muxA != null) {
      muxA.close();
    }
    if (muxB != null) {
      muxB.close();
    }
  }

  @Test
  @Timeout(15)
  void deliversAMessageRoutedByProtocol() throws IOException {
    connect();
    muxA.channel(MiniProtocolId.CHAIN_SYNC).send(new CborWriter().writeUInt(42).toByteArray());
    long received = muxB.responderChannel(MiniProtocolId.CHAIN_SYNC).receive(CborReader::readUInt);
    assertEquals(42L, received);
  }

  @Test
  @Timeout(15)
  void deliversSeveralMessagesInOrder() throws IOException {
    connect();
    MuxChannel out = muxA.channel(MiniProtocolId.CHAIN_SYNC);
    out.send(new CborWriter().writeUInt(1).toByteArray());
    out.send(new CborWriter().writeUInt(2).toByteArray());
    out.send(new CborWriter().writeUInt(3).toByteArray());
    MuxChannel in = muxB.responderChannel(MiniProtocolId.CHAIN_SYNC);
    assertEquals(1L, in.receive(CborReader::readUInt));
    assertEquals(2L, in.receive(CborReader::readUInt));
    assertEquals(3L, in.receive(CborReader::readUInt));
  }

  @Test
  @Timeout(15)
  void reassemblesMessageSpanningMultipleSdus() throws IOException {
    connect();
    // 20000 bytes > MAX_SDU_PAYLOAD (12288), so this is split into 2 SDUs and
    // must be reassembled on the receiving side before it can be decoded.
    byte[] big = new byte[20000];
    for (int i = 0; i < big.length; i++) {
      big[i] = (byte) (i * 31 + 7);
    }
    muxA.channel(MiniProtocolId.BLOCK_FETCH).send(new CborWriter().writeBytes(big).toByteArray());
    byte[] got =
        muxB.responderChannel(MiniProtocolId.BLOCK_FETCH)
            .receive(r -> r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    assertArrayEquals(big, got);
  }

  @Test
  @Timeout(15)
  void receiveThrowsWhenPeerCloses() throws IOException {
    connect();
    muxA.close(); // peer disconnects
    assertThrows(
        MuxException.class,
        () -> muxB.responderChannel(MiniProtocolId.CHAIN_SYNC).receive(CborReader::readUInt));
  }

  @Test
  @Timeout(15)
  void concurrentChannelsDoNotMangleMessages() throws Exception {
    connect();
    int count = 50;

    MuxChannel outSync = muxA.channel(MiniProtocolId.CHAIN_SYNC);
    MuxChannel outFetch = muxA.channel(MiniProtocolId.BLOCK_FETCH);
    MuxChannel outTxSub = muxA.channel(MiniProtocolId.TX_SUBMISSION2);
    MuxChannel inSync = muxB.responderChannel(MiniProtocolId.CHAIN_SYNC);
    MuxChannel inFetch = muxB.responderChannel(MiniProtocolId.BLOCK_FETCH);
    MuxChannel inTxSub = muxB.responderChannel(MiniProtocolId.TX_SUBMISSION2);

    CountDownLatch ready = new CountDownLatch(3);
    CountDownLatch start = new CountDownLatch(1);
    var executor = Executors.newVirtualThreadPerTaskExecutor();

    try {
      Future<?> syncReader =
          executor.submit(
              () -> {
                for (int i = 0; i < count; i++) {
                  assertEquals(
                      1000L + i,
                      inSync.receive(CborReader::readUInt),
                      "ChainSync message " + i + " mangled");
                }
              });
      Future<?> fetchReader =
          executor.submit(
              () -> {
                for (int i = 0; i < count; i++) {
                  assertEquals(
                      2000L + i,
                      inFetch.receive(CborReader::readUInt),
                      "BlockFetch message " + i + " mangled");
                }
              });
      Future<?> txReader =
          executor.submit(
              () -> {
                for (int i = 0; i < count; i++) {
                  assertEquals(
                      3000L + i,
                      inTxSub.receive(CborReader::readUInt),
                      "TxSubmission2 message " + i + " mangled");
                }
              });

      Future<?> syncWriter =
          executor.submit(
              () -> {
                ready.countDown();
                await(start);
                for (int i = 0; i < count; i++) {
                  outSync.send(new CborWriter().writeUInt(1000 + i).toByteArray());
                }
              });
      Future<?> fetchWriter =
          executor.submit(
              () -> {
                ready.countDown();
                await(start);
                for (int i = 0; i < count; i++) {
                  outFetch.send(new CborWriter().writeUInt(2000 + i).toByteArray());
                }
              });
      Future<?> txWriter =
          executor.submit(
              () -> {
                ready.countDown();
                await(start);
                for (int i = 0; i < count; i++) {
                  outTxSub.send(new CborWriter().writeUInt(3000 + i).toByteArray());
                }
              });

      ready.await();
      start.countDown();
      syncWriter.get(15, TimeUnit.SECONDS);
      fetchWriter.get(15, TimeUnit.SECONDS);
      txWriter.get(15, TimeUnit.SECONDS);
      syncReader.get(15, TimeUnit.SECONDS);
      fetchReader.get(15, TimeUnit.SECONDS);
      txReader.get(15, TimeUnit.SECONDS);
    } finally {
      executor.shutdownNow();
    }
  }

  private static void await(CountDownLatch latch) {
    try {
      latch.await();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new AssertionError(e);
    }
  }
}
