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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * HC21 (owner decision 2026-11-18): a malformed point in {@code MsgAcquire} / {@code MsgReAcquire}
 * is a decode failure that ends the connection, as upstream, not a {@code MsgFailure}.
 *
 * <p>Upstream: the LocalStateQuery codec decodes the point inside the message decoder
 * (ouroboros-network 34831d6 {@code protocols/lib/.../LocalStateQuery/Codec.hs:150-153, 175-177});
 * the node passes {@code decodePoint (decodeRawHash p)} (ouroboros-consensus 0ce94ef21 {@code
 * ouroboros-consensus-diffusion/.../Network/NodeToClient.hs:219}). {@code decodePoint} accepts a
 * definite list of length 0 (Origin) or 2 ({@code [slot, hash]}), anything else fails "invalid tag"
 * ({@code api/lib/Ouroboros/Network/Block.hs:417-427}); the slot is a {@code Word64}; {@code
 * decodeRawHash} fails "hash has unexpected size" unless the bytes are exactly the hash size ({@code
 * Block/Abstract.hs:307-314}), 32 for the Cardano block (the first era's, {@code
 * HardFork/Combinator/Abstract/CanHardFork.hs:43-56}). cborg's list-length and bytes decoders take
 * only definite lengths. The failure is a {@code DecoderFailure} ({@code
 * framework/lib/Ouroboros/Network/Driver/Simple.hs:171}); a mini-protocol exception marks the mux
 * Failed and rethrows ({@code network-mux/src/Network/Mux.hs:518-525}), which ends the connection.
 */
final class Regression_hc21_malformed_acquire_point_ends_the_connection {

  private static final int LOCAL_STATE_QUERY = 7;

  private Mux clientMux;
  private Mux serverMux;

  @AfterEach
  void tearDown() {
    if (clientMux != null) clientMux.close();
    if (serverMux != null) serverMux.close();
  }

  private static LocalStateQueryMessage decode(byte[] bytes) {
    return LocalStateQuery.decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  private static byte[] point(long slot, int hashLength) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(slot)
        .writeBytes(new byte[hashLength])
        .toByteArray();
  }

  /** Points upstream's {@code decodePoint (decodeRawHash p)} rejects. */
  private static List<byte[]> malformedPoints() {
    return List.of(
        new CborWriter().writeUInt(7).toByteArray(), // not a list
        new CborWriter().writeArrayHeader(1).writeUInt(7).toByteArray(), // length 1
        new CborWriter()
            .writeArrayHeader(3)
            .writeUInt(7)
            .writeBytes(new byte[32])
            .writeUInt(0)
            .toByteArray(), // length 3
        point(7, 31), // short hash
        point(7, 33), // long hash
        point(7, 0), // empty hash
        new CborWriter()
            .writeArrayHeader(2)
            .writeInt(-1)
            .writeBytes(new byte[32])
            .toByteArray(), // negative slot
        new CborWriter()
            .writeArrayHeader(2)
            .writeText("7")
            .writeBytes(new byte[32])
            .toByteArray(), // slot as text
        new CborWriter().writeArrayHeader(2).writeUInt(7).writeText("h").toByteArray(), // text hash
        new CborWriter()
            .beginIndefiniteArray()
            .writeUInt(7)
            .writeBytes(new byte[32])
            .writeBreak()
            .toByteArray(), // indefinite list
        new CborWriter().beginIndefiniteArray().writeBreak().toByteArray(), // indefinite Origin
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(7)
            .writeEncoded(
                java.util.HexFormat.of()
                    .parseHex("5f50" + "00".repeat(16) + "50" + "00".repeat(16) + "ff"))
            .toByteArray()); // indefinite byte string of 32 bytes
  }

  @Test
  void aMalformedPointIsADecodeFailureInAcquireAndReAcquire() {
    for (byte[] p : malformedPoints()) {
      assertThrows(ProtocolException.class, () -> decode(LocalStateQuery.acquire(p)));
      assertThrows(ProtocolException.class, () -> decode(LocalStateQuery.reAcquire(p)));
    }
  }

  @Test
  void wellFormedPointsStillDecode() {
    for (byte[] p :
        List.of(
            new CborWriter().writeArrayHeader(0).toByteArray(),
            point(0, 32),
            point(124_675_212L, 32),
            point(-1L, 32))) { // slot 2^64 - 1, a valid Word64
      assertArrayEquals(
          p,
          assertInstanceOf(LocalStateQueryMessage.Acquire.class, decode(LocalStateQuery.acquire(p)))
              .pointCbor());
      assertArrayEquals(
          p,
          assertInstanceOf(
                  LocalStateQueryMessage.ReAcquire.class, decode(LocalStateQuery.reAcquire(p)))
              .pointCbor());
    }
  }

  @Test
  @Timeout(20)
  void theServerEndsTheConnectionWithoutAskingTheHandler() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();
    AtomicInteger asked = new AtomicInteger();
    LocalStateQueryHandler handler =
        new LocalStateQueryHandler() {
          @Override
          public byte[] answer(byte[] queryCbor) {
            return new CborWriter().writeUInt(0).toByteArray();
          }

          @Override
          public AcquireOutcome acquire(byte[] pointCbor) {
            asked.incrementAndGet();
            return AcquireOutcome.POINT_NOT_ON_CHAIN;
          }
        };
    Thread server =
        Thread.ofVirtual()
            .start(
                new LocalStateQueryServer(serverMux.responderChannel(LOCAL_STATE_QUERY), handler)
                    ::run);
    MuxChannel ch = clientMux.channel(LOCAL_STATE_QUERY);
    ch.send(LocalStateQuery.acquire(point(7, 31)));
    try {
      server.join(java.time.Duration.ofSeconds(15));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
    assertTrue(serverMux.isClosed(), "a malformed point ends the whole connection");
    assertTrue(asked.get() == 0, "the handler never sees a malformed point");
  }
}
