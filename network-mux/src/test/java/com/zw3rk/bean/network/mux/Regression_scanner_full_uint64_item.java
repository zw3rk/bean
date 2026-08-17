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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (Leios-testnet respin, WP4) — {@code receiveItem()}'s lenient CBOR scanner rejected any
 * <b>value</b> argument with the top bit set ({@code 0x1B FFFFFFFFFFFFFFFF} = {@code 2^64-1},
 * negative as a signed long) as "exceeds signed 64-bit scanner bound". But for the value-only
 * majors (0 uint / 1 nint / 7 simple, and a tag number) any unsigned 64-bit argument is perfectly
 * legal CBOR that consumes no further bytes — and the live Leios wire carries exactly that: a FULL
 * 64-tx chunk bitmap in {@code MsgLeiosBlockTxsRequest}/{@code MsgLeiosBlockTxs} encodes as the
 * word64 {@code 2^64-1}. The spurious {@link MuxException} killed the receiving channel — the
 * demo-fetch responder's serve loop swallowed it as a disconnect, the requester waited forever,
 * and the EB closure pull wedged on the first ≥64-tx EB.
 *
 * <p>The bound stays for the <b>length/count</b> majors (2-5), where a {@code ≥ 2^63} length is an
 * unsatisfiable protocol bomb.
 */
final class Regression_scanner_full_uint64_item {

  private Mux muxA;
  private Mux muxB;

  private void connect() throws IOException {
    PipedInputStream aIn = new PipedInputStream(1 << 16);
    PipedInputStream bIn = new PipedInputStream(1 << 16);
    PipedOutputStream aOut = new PipedOutputStream(bIn);
    PipedOutputStream bOut = new PipedOutputStream(aIn);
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
  void deliversAnItemCarryingAFullUint64Value() throws IOException {
    connect();
    // The live shape: an indefinite bitmap map { chunk 0 => word64 2^64-1 } inside a request
    // array — the full 64-tx chunk every ≥64-tx EB closure pull sends.
    byte[] item =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(2)
            .beginIndefiniteMap()
            .writeUInt(0)
            .writeUInt(-1L) // 0x1B FFFFFFFFFFFFFFFF — unsigned 2^64-1
            .writeBreak()
            .toByteArray();
    muxA.channel(MiniProtocolId.TX_SUBMISSION2).send(item);
    byte[] got = muxB.responderChannel(MiniProtocolId.TX_SUBMISSION2).receiveItem();
    assertArrayEquals(item, got, "a full-uint64 VALUE argument must pass the lenient scan");
  }

  @Test
  @Timeout(15)
  void stillRejectsAnAbsurdLengthArgument() throws IOException {
    connect();
    // A byte string CLAIMING 2^64-1 bytes is an unsatisfiable length bomb — still rejected.
    byte[] bomb = {
      (byte) 0x5B, // bytes, 8-byte length follows
      (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF,
      (byte) 0xFF, (byte) 0xFF, (byte) 0xFF, (byte) 0xFF
    };
    muxA.channel(MiniProtocolId.TX_SUBMISSION2).send(bomb);
    assertThrows(
        MuxException.class,
        () -> muxB.responderChannel(MiniProtocolId.TX_SUBMISSION2).receiveItem(),
        "a ≥2^63 LENGTH stays rejected (protocol bomb)");
  }
}
