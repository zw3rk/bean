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
package com.zw3rk.bean.network.protocols.localstatequery;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * R4/B2: the streamed answer path over loopback. A handler that answers through {@code answerTo}
 * in several writes (flushed between them, so each becomes its own mux chunk) is received as the
 * one concatenated message — the chunking the GB-scale tag-8 reply relies on. A handler without
 * a streamed form keeps the materialised {@code answer()} path byte for byte.
 */
final class LocalStateQueryStreamedLoopbackTest {

  private static final int LOCAL_STATE_QUERY = 7; // N2C mini-protocol id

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

  private MuxChannel acquire(MuxChannel channel) {
    channel.send(LocalStateQuery.acquireVolatileTip());
    assertInstanceOf(
        LocalStateQueryMessage.Acquired.class, channel.receive(LocalStateQuery::decode));
    return channel;
  }

  private void startLoopback(LocalStateQueryHandler handler) throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    Thread.ofVirtual()
        .start(
            new LocalStateQueryServer(serverMux.responderChannel(LOCAL_STATE_QUERY), handler)
                ::run);
  }

  private static void releaseAndDone(MuxChannel channel) {
    channel.send(LocalStateQuery.release());
    channel.send(LocalStateQuery.done());
  }

  /** (+) several flushed writes in answerTo arrive as the one concatenated message. */
  @Test
  @Timeout(20)
  void streamedWritesConcatenateIntoOneMessage() throws IOException {
    // One valid CBOR item (a definite byte string) split mid-payload: the two writes are
    // not item-aligned, so only true chunk concatenation reassembles it.
    byte[] payload = new byte[140000];
    Arrays.fill(payload, 0, payload.length / 2, (byte) 0x41);
    Arrays.fill(payload, payload.length / 2, payload.length, (byte) 0x42);
    byte[] body = new CborWriter().writeBytes(payload).toByteArray();
    // The full [4, result] message, as a streamed handler writes it (framing included).
    byte[] message = new byte[2 + body.length];
    message[0] = (byte) 0x82;
    message[1] = (byte) 0x04;
    System.arraycopy(body, 0, message, 2, body.length);
    byte[] first = Arrays.copyOfRange(message, 0, 70000);
    byte[] second = Arrays.copyOfRange(message, 70000, message.length);

    LocalStateQueryHandler handler =
        new LocalStateQueryHandler() {
          @Override
          public byte[] answer(byte[] queryCbor) {
            throw new UnsupportedOperationException("streamed only");
          }

          @Override
          public boolean answerTo(
              byte[] queryCbor,
              java.io.OutputStream out,
              java.util.function.BooleanSupplier connectionOpen) {
            try {
              // The full [4, result] message framing is the handler's (here: the raw bytes);
              // flush between writes so each becomes its own mux chunk.
              out.write(first);
              out.flush();
              out.write(second);
              return true;
            } catch (IOException e) {
              throw new IllegalStateException(e);
            }
          }
        };
    startLoopback(handler);

    MuxChannel channel = acquire(clientMux.channel(LOCAL_STATE_QUERY));
    channel.send(LocalStateQuery.query(new CborWriter().writeText("q").toByteArray()));
    LocalStateQueryMessage reply = channel.receive(LocalStateQuery::decode);
    assertArrayEquals(
        body, assertInstanceOf(LocalStateQueryMessage.Result.class, reply).resultCbor());
    releaseAndDone(channel);
  }

  /** (+) without a streamed form the server keeps the materialised answer() path. */
  @Test
  @Timeout(20)
  void withoutStreamedFormFallsBackToAnswer() throws IOException {
    byte[] canned = new CborWriter().writeText("materialised").toByteArray();
    startLoopback(queryCbor -> canned);

    MuxChannel channel = acquire(clientMux.channel(LOCAL_STATE_QUERY));
    byte[] q = new CborWriter().writeText("q").toByteArray();
    channel.send(LocalStateQuery.query(q));
    LocalStateQueryMessage reply = channel.receive(LocalStateQuery::decode);
    assertArrayEquals(canned, assertInstanceOf(LocalStateQueryMessage.Result.class, reply)
        .resultCbor());
    releaseAndDone(channel);
  }
}
