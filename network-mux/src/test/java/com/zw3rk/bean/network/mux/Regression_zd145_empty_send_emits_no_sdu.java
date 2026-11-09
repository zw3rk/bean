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
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * ZD145: a zero-length send framed one length-0 SDU, which every receiver treats as a fatal "short
 * SDU" framing violation (NET9-1) and closes the bearer. An empty payload now sends nothing, so the
 * peer's connection survives and the next real message still arrives.
 */
final class Regression_zd145_empty_send_emits_no_sdu {

  private Mux muxA;
  private Mux muxB;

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
  void anEmptySendDoesNotKillTheReceivingBearer() throws IOException {
    PipedInputStream aIn = new PipedInputStream(1 << 16);
    PipedInputStream bIn = new PipedInputStream(1 << 16);
    PipedOutputStream aOut = new PipedOutputStream(bIn);
    PipedOutputStream bOut = new PipedOutputStream(aIn);
    muxA = new Mux(new StreamBearer(aIn, aOut));
    muxB = new Mux(new StreamBearer(bIn, bOut));
    muxA.start();
    muxB.start();
    MuxChannel out = muxA.channel(MiniProtocolId.CHAIN_SYNC);
    out.send(new byte[0]);
    out.send(new CborWriter().writeUInt(7).toByteArray());
    long got = muxB.responderChannel(MiniProtocolId.CHAIN_SYNC).receive(CborReader::readUInt);
    assertEquals(7L, got);
    assertFalse(muxB.isClosed(), "a zero-length SDU would have closed the receiver");
  }
}
