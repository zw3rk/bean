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
package com.zw3rk.bean.network.protocols.localtxsubmission;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.Test;

/**
 * Golden wire bytes for the Node-to-Client codecs, pinning them to the CDDL (handshake-node-to-
 * client.cddl, local-tx-submission.cddl) so the format a real client such as {@code cardano-cli}
 * speaks cannot drift unnoticed. N2C version numbers carry bit 15 (0x8000 | v); version data is
 * {@code [networkMagic, query]}.
 */
final class NodeToClientCodecTest {

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  @Test
  void handshakeProposeAndAcceptBytes() {
    // propose {V16 => [magic 2, query false]} = [0, {32784: [2, false]}]
    // 82 00            array(2), 0 (MsgProposeVersions)
    // a1               map(1)
    // 19 80 10         32784 (0x8000 | 16)
    // 82 02 f4         [2, false]
    assertArrayEquals(
        hex("82 00 a1 19 80 10 82 02 f4"), NodeToClientHandshake.proposeVersions(2, 16, 16));

    // accept V16 with magic 2 = [1, 32784, [2, false]]
    assertArrayEquals(hex("83 01 19 80 10 82 02 f4"), NodeToClientHandshake.acceptVersion(16, 2));

    // round-trip: decoding an accept recovers the version (flag stripped) and magic
    NodeToClientHandshake.Result accepted =
        NodeToClientHandshake.decodeResponse(
            new CborReader(MemorySegment.ofArray(NodeToClientHandshake.acceptVersion(20, 2))));
    org.junit.jupiter.api.Assertions.assertTrue(accepted.accepted());
    org.junit.jupiter.api.Assertions.assertEquals(20, accepted.version());
    org.junit.jupiter.api.Assertions.assertEquals(2, accepted.networkMagic());
  }

  @Test
  void localTxSubmissionMessageBytes() {
    // msgSubmitTx [0, tx]; the tx item (here a 1-byte CBOR uint 0x07) is appended verbatim
    assertArrayEquals(hex("82 00 07"), LocalTxSubmission.submitTx(hex("07")));
    assertArrayEquals(hex("81 01"), LocalTxSubmission.acceptTx()); // msgAcceptTx [1]
    assertArrayEquals(hex("82 02 f6"), LocalTxSubmission.rejectTx(hex("f6"))); // [2, null]
    assertArrayEquals(hex("81 03"), LocalTxSubmission.done()); // msgDone [3]
  }

  @Test
  void decodesSubmitAndDone() {
    assertInstanceOf(
        LocalTxSubmissionMessage.SubmitTx.class,
        LocalTxSubmission.decode(new CborReader(MemorySegment.ofArray(hex("82 00 07")))));
    assertInstanceOf(
        LocalTxSubmissionMessage.Done.class,
        LocalTxSubmission.decode(new CborReader(MemorySegment.ofArray(hex("81 03")))));
    assertInstanceOf(
        LocalTxSubmissionMessage.AcceptTx.class,
        LocalTxSubmission.decode(new CborReader(MemorySegment.ofArray(hex("81 01")))));
  }
}
