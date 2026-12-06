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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Ingress framing guards: a bearer restricted to one mini-protocol set rejects an SDU naming a
 * protocol from the other direction (MUX-A2), and rejects an SDU whose declared length exceeds the
 * protocol's reassembly cap before allocating its payload (MUX-A1). Both are fatal framing
 * violations that tear the connection down — observable as the channel closing.
 */
final class MuxProtocolGuardTest {

  /** A bearer that serves one crafted frame, then blocks until close (an idle peer). */
  private static final class OneFrameBearer implements MuxBearer {
    private final byte[] data;
    private int pos;
    private final CountDownLatch closed = new CountDownLatch(1);

    OneFrameBearer(byte[] data) {
      this.data = data;
    }

    @Override
    public void readFully(byte[] dst, int off, int len) {
      if (pos + len > data.length) {
        try {
          closed.await();
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
        throw new MuxException("bearer drained");
      }
      System.arraycopy(data, pos, dst, off, len);
      pos += len;
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {}

    @Override
    public void close() {
      closed.countDown();
    }

    boolean isClosed() {
      return closed.getCount() == 0;
    }

    /**
     * Await the close instead of sampling it: {@code Mux}'s ingress-teardown {@code finally} block
     * closes each channel (unblocking a parked {@code receive}) BEFORE it closes the bearer, both
     * on the mux-ingress thread, so a caller unblocked by the channel failure can race ahead of the
     * bearer close that follows it.
     */
    boolean awaitClosed(long timeout, TimeUnit unit) throws InterruptedException {
      return closed.await(timeout, unit);
    }
  }

  private static final class RecordingWriteBearer implements MuxBearer {
    private final List<Integer> writeSizes = new ArrayList<>();

    @Override
    public void readFully(byte[] dst, int off, int len) {
      throw new MuxException("not reading");
    }

    @Override
    public void writeFully(byte[] src, int off, int len) {
      writeSizes.add(len);
    }

    @Override
    public void close() {}
  }

  private static Mux n2nMuxServing(int protocolId, int sduLength) {
    // Just the 8-byte SDU header: the ingress guards fire before the payload is read.
    byte[] header = new SduHeader(0, protocolId, false, sduLength).encode();
    return new Mux(new OneFrameBearer(header), 0, Mux.N2N_PROTOCOLS);
  }

  private static Mux n2nMuxServing(int protocolId, byte[] payload) {
    byte[] header = new SduHeader(0, protocolId, false, payload.length).encode();
    byte[] frame = new byte[header.length + payload.length];
    System.arraycopy(header, 0, frame, 0, header.length);
    System.arraycopy(payload, 0, frame, header.length, payload.length);
    return new Mux(new OneFrameBearer(frame), 0, Mux.N2N_PROTOCOLS);
  }

  @Test
  @Timeout(10)
  void n2cProtocolOnAnN2nBearerIsRejected() {
    // Protocol 5 (LocalChainSync) is an N2C id — invalid on an N2N bearer (MUX-A2).
    Mux mux = n2nMuxServing(5, 4);
    MuxChannel ch = mux.channel(MiniProtocolId.CHAIN_SYNC); // any channel, to observe teardown
    mux.start();
    assertThrows(MuxException.class, () -> ch.receive(r -> r.readUInt()));
  }

  @Test
  @Timeout(10)
  void overCapSduIsRejectedBeforeAllocation() {
    // KeepAlive (id 8) is a valid N2N id, but its reassembly cap is 1408; a 2000-byte SDU exceeds
    // it and must be rejected at the framing layer (MUX-A1), not allocated.
    Mux mux = n2nMuxServing(MiniProtocolId.KEEP_ALIVE.number(), 2000);
    MuxChannel ch = mux.channel(MiniProtocolId.KEEP_ALIVE);
    mux.start();
    assertThrows(MuxException.class, () -> ch.receive(r -> r.readUInt()));
  }

  @Test
  @Timeout(10)
  void unassignedProtocolStillRejected() {
    // The existing MUX-1 guard: an unassigned id outside 0..10 and 16..19 is rejected.
    byte[] header = new SduHeader(0, 99, false, 4).encode();
    Mux mux = new Mux(new OneFrameBearer(header)); // null allow-set: known + Leios range applies
    MuxChannel ch = mux.channel(MiniProtocolId.CHAIN_SYNC);
    mux.start();
    assertThrows(MuxException.class, () -> ch.receive(r -> r.readUInt()));
  }

  @Test
  @Timeout(10)
  void ingressViolationClosesTheUnderlyingBearer() throws InterruptedException {
    byte[] header = new SduHeader(0, 99, false, 4).encode();
    OneFrameBearer bearer = new OneFrameBearer(header);
    Mux mux = new Mux(bearer);
    MuxChannel ch = mux.channel(MiniProtocolId.CHAIN_SYNC);
    mux.start();

    assertThrows(MuxException.class, () -> ch.receive(r -> r.readUInt()));

    // ch.receive() above is unblocked by Mux's ingress-teardown finally block closing the channel,
    // a step BEFORE that same finally block closes the bearer (both on the mux-ingress thread) —
    // so isClosed() sampled right here can still read false. Await the close (well inside the 10 s
    // test timeout) rather than race it.
    assertTrue(
        bearer.awaitClosed(5, TimeUnit.SECONDS), "ingress teardown must close the bearer/socket");
  }

  @Test
  @Timeout(10)
  void largeEgressMessageIsFramedOneSduAtATime() {
    RecordingWriteBearer bearer = new RecordingWriteBearer();
    Mux mux = new Mux(bearer, 0);
    byte[] payload = new byte[Mux.MAX_SDU_PAYLOAD * 2 + 7];

    mux.channel(MiniProtocolId.BLOCK_FETCH).send(payload);

    assertEquals(3, bearer.writeSizes.size(), "payload is split into three SDU writes");
    for (int size : bearer.writeSizes) {
      assertTrue(
          size <= SduHeader.SIZE + Mux.MAX_SDU_PAYLOAD,
          "transient egress frame must stay bounded by one SDU");
    }
    assertEquals(
        payload.length + 3 * SduHeader.SIZE,
        bearer.writeSizes.stream().mapToInt(Integer::intValue).sum(),
        "wire bytes are unchanged");
  }

  @Test
  @Timeout(10)
  void lenientReceiveItemRejectsDepthBomb() {
    MuxChannel channel = new Mux(new OneFrameBearer(new byte[0])).channel(16);
    byte[] nested = new byte[600];
    Arrays.fill(nested, 0, nested.length - 1, (byte) 0x81); // array[1] nested many times
    nested[nested.length - 1] = 0x00;
    channel.deliver(nested, 0, nested.length);

    assertThrows(MuxException.class, channel::receiveItem);
  }

  @Test
  @Timeout(10)
  void lenientReceiveItemRejectsOverflowLengthArgument() {
    MuxChannel channel = new Mux(new OneFrameBearer(new byte[0])).channel(16);
    byte[] hugeByteString = new byte[] {0x5b, -1, -1, -1, -1, -1, -1, -1, -1};
    channel.deliver(hugeByteString, 0, hugeByteString.length);

    assertThrows(MuxException.class, channel::receiveItem);
  }

  @Test
  @Timeout(10)
  void provisionalLeiosProtocolsAreAcceptedOnN2nBearer() {
    for (MiniProtocolId protocol :
        List.of(
            MiniProtocolId.LEIOS_ANNOUNCE,
            MiniProtocolId.LEIOS_BLOCK_NOTIFY,
            MiniProtocolId.LEIOS_FETCH,
            MiniProtocolId.LEIOS_VOTES)) {
      Mux mux =
          n2nMuxServing(
              protocol.number(), new CborWriter().writeUInt(protocol.number()).toByteArray());
      try {
        MuxChannel ch = mux.responderChannel(protocol);
        mux.start();
        long received = ch.receive(r -> r.readUInt());
        assertEquals(protocol.number(), received, protocol.name());
      } finally {
        mux.close();
      }
    }
  }

  private static Mux muxServing(int protocolId, byte[] payload, Set<Integer> allowed) {
    byte[] header = new SduHeader(0, protocolId, false, payload.length).encode();
    byte[] frame = new byte[header.length + payload.length];
    System.arraycopy(header, 0, frame, 0, header.length);
    System.arraycopy(payload, 0, frame, header.length, payload.length);
    return new Mux(new OneFrameBearer(frame), 0, allowed);
  }

  /** CN37 (+): every reference-registered id is still carried by the base set. */
  @Test
  @Timeout(10)
  void baseN2nSetStillCarriesTheReferenceProtocols() {
    for (MiniProtocolId protocol :
        List.of(
            MiniProtocolId.CHAIN_SYNC,
            MiniProtocolId.BLOCK_FETCH,
            MiniProtocolId.TX_SUBMISSION2,
            MiniProtocolId.KEEP_ALIVE,
            MiniProtocolId.PEER_SHARING)) {
      Mux mux =
          muxServing(
              protocol.number(),
              new CborWriter().writeUInt(protocol.number()).toByteArray(),
              Mux.N2N_BASE_PROTOCOLS);
      try {
        MuxChannel ch = mux.responderChannel(protocol);
        mux.start();
        long received = ch.receive(r -> r.readUInt());
        assertEquals(protocol.number(), received, protocol.name());
      } finally {
        mux.close();
      }
    }
    assertEquals(Set.of(0, 2, 3, 4, 8, 10), Mux.N2N_BASE_PROTOCOLS);
  }

  /** CN37 (-, regression): Leios/Peras ids 16-19 on a base-set bearer tear it down. */
  @Test
  @Timeout(10)
  void leiosIdsOnABaseN2nBearerTearItDown() {
    for (int id : List.of(16, 17, 18, 19)) {
      Mux mux = muxServing(id, new byte[] {1, 2, 3, 4}, Mux.N2N_BASE_PROTOCOLS);
      try {
        MuxChannel ch = mux.channel(MiniProtocolId.CHAIN_SYNC);
        mux.start();
        assertThrows(MuxException.class, () -> ch.receive(r -> r.readUInt()), "id " + id);
      } finally {
        mux.close();
      }
    }
  }

  /** CN37: the negotiated set drops peer-sharing unless negotiated and adds 18/19 only on Leios. */
  @Test
  void negotiatedSetFollowsTheWiring() {
    assertEquals(Set.of(0, 2, 3, 4, 8), Mux.n2nProtocols(false, false));
    assertEquals(Set.of(0, 2, 3, 4, 8, 10), Mux.n2nProtocols(true, false));
    assertEquals(Set.of(0, 2, 3, 4, 8, 18, 19), Mux.n2nProtocols(false, true));
  }

  @Test
  @Timeout(10)
  void gapBeforeLeiosRangeStillRejected() {
    byte[] header = new SduHeader(0, 15, false, 4).encode();
    Mux mux = new Mux(new OneFrameBearer(header));
    MuxChannel ch = mux.channel(MiniProtocolId.CHAIN_SYNC);
    mux.start();
    assertThrows(MuxException.class, () -> ch.receive(r -> r.readUInt()));
  }
}
