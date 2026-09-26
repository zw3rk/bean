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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * N-SDU (2026-09-18 review, Medium): the SDU read deadline was split and could not interrupt a
 * blocked read. {@link StreamBearer} gave each of the two {@code readFully} calls (header, then
 * payload) its own 60 s budget, and checked it only <em>before</em> each {@code in.read} — so a
 * read blocked on a silent peer ran until {@code SO_TIMEOUT} (135 s outbound; never on an N2C Unix
 * stream, which ignores it). ouroboros-network ({@code Network.Mux.Bearer.Socket.readSocket})
 * waits for the first header byte without a limit, then gives the rest of the header and the whole
 * payload ONE {@code sduTimeout} (30 s), enforced by {@code timeout}, which interrupts the read.
 *
 * <p>Each test runs a real loopback TCP pair with no {@code SO_TIMEOUT}, so a blocked read stays
 * blocked unless the mux itself interrupts it. The deadline is shortened to {@value #DEADLINE_MS}
 * ms.
 */
final class Regression_n_sdu_one_interruptible_deadline {

  private static final int DEADLINE_MS = 300;

  /** A complete MsgKeepAlive ({@code [0, 42]}), the payload the peer sends on mini-protocol 8. */
  private static final byte[] PAYLOAD = {(byte) 0x82, 0x00, 0x18, 0x2a};

  private ServerSocket listener;
  private Socket local;
  private Socket peer;
  private Mux mux;

  @BeforeEach
  void connect() throws IOException {
    listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
    peer = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
    local = listener.accept();
    mux =
        new Mux(new StreamBearer(local.getInputStream(), local.getOutputStream()))
            .sduReadTimeoutMillis(DEADLINE_MS);
    mux.start();
  }

  @AfterEach
  void close() throws IOException {
    mux.close();
    peer.close();
    local.close();
    listener.close();
  }

  private static byte[] header(int length) {
    return new SduHeader(0, MiniProtocolId.KEEP_ALIVE.number(), false, length).encode();
  }

  private void send(byte[] bytes, int off, int len) throws IOException {
    OutputStream out = peer.getOutputStream();
    out.write(bytes, off, len);
    out.flush();
  }

  /** Blocks until the channel yields an item or the mux tears the bearer down (then throws). */
  private byte[] nextItem() {
    return mux.responderChannel(MiniProtocolId.KEEP_ALIVE).receiveItem();
  }

  /** (−) One header byte, then silence: the blocked read must be interrupted at the deadline. */
  @Test
  @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void aReadBlockedMidHeaderIsInterruptedAtTheDeadline() throws IOException {
    send(header(PAYLOAD.length), 0, 1);
    assertThrows(MuxException.class, this::nextItem, "a stalled SDU header must close the bearer");
    assertTrue(mux.isClosed());
  }

  /** (−) A whole header and half the payload, then silence: the payload read is interrupted too. */
  @Test
  @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void aReadBlockedMidPayloadIsInterruptedAtTheDeadline() throws IOException {
    send(header(PAYLOAD.length), 0, SduHeader.SIZE);
    send(PAYLOAD, 0, 2);
    assertThrows(MuxException.class, this::nextItem, "a stalled SDU payload must close the bearer");
    assertTrue(mux.isClosed());
  }

  /**
   * (−) Header and payload share ONE deadline: each part arrives within it, but the SDU as a whole
   * does not. The late last chunk must not be delivered. The peer's pauses only lengthen the SDU,
   * so scheduling delay cannot turn this into a pass.
   */
  @Test
  @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void headerAndPayloadShareOneDeadline() throws Exception {
    byte[] header = header(PAYLOAD.length);
    int pause = DEADLINE_MS * 7 / 10;
    Thread dribbler =
        Thread.ofVirtual()
            .start(
                () -> {
                  try {
                    send(header, 0, 1);
                    Thread.sleep(pause);
                    send(header, 1, SduHeader.SIZE - 1);
                    Thread.sleep(pause);
                    send(PAYLOAD, 0, PAYLOAD.length);
                  } catch (IOException | InterruptedException closed) {
                    // the mux closed the bearer, as it should
                  }
                });
    assertThrows(
        MuxException.class, this::nextItem, "an SDU that overruns the deadline must not arrive");
    dribbler.join();
  }

  /** (+) Idle time between SDUs is not SDU time: a quiet bearer stays open, and SDUs flow. */
  @Test
  @Timeout(value = 20, threadMode = Timeout.ThreadMode.SEPARATE_THREAD)
  void idleBetweenSdusIsNotCharged() throws Exception {
    byte[] sdu = new byte[SduHeader.SIZE + PAYLOAD.length];
    System.arraycopy(header(PAYLOAD.length), 0, sdu, 0, SduHeader.SIZE);
    System.arraycopy(PAYLOAD, 0, sdu, SduHeader.SIZE, PAYLOAD.length);
    send(sdu, 0, sdu.length);
    assertArrayEquals(PAYLOAD, nextItem());
    Thread.sleep(3L * DEADLINE_MS); // idle for three deadlines: waiting for a header is free
    assertFalse(mux.isClosed(), "an idle bearer must not be closed by the SDU deadline");
    send(sdu, 0, sdu.length);
    assertArrayEquals(PAYLOAD, nextItem());
  }
}
