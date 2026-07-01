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

import com.zw3rk.bean.cbor.CborWriter;
import java.util.List;
import java.util.concurrent.CountDownLatch;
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
