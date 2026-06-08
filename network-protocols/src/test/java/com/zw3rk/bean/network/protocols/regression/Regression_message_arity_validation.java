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

import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import com.zw3rk.bean.network.protocols.handshake.Handshake;
import com.zw3rk.bean.network.protocols.handshake.HandshakeException;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression for codebase-review finding H-9 — message <em>arity</em> not validated, so a frame
 * with the wrong number of elements is silently mis-read and the stream desyncs (the same failure
 * class as the indefinite-array bug). Each decoder must reject a count that does not match the
 * shape it expects, rather than reading a fixed prefix and leaving (or over-reading) the rest.
 */
final class Regression_message_arity_validation {

  private static CborReader reader(String hex) {
    return new CborReader(MemorySegment.ofArray(HexFormat.of().parseHex(hex.replace(" ", ""))));
  }

  @Test
  void readPointRejectsArityOtherThanZeroOrTwo() {
    // [uint, bstr, uint] — a 3-element "point": must reject, not read 2 and leave the third.
    assertThrows(ProtocolException.class, () -> ChainSync.readPoint(reader("83 00 40 00")));
  }

  @Test
  void readTipRejectsWrongArity() {
    // RollBackward [3, origin, tip] where tip is a 3-element array [origin, blockNo, extra].
    assertThrows(ProtocolException.class, () -> ChainSync.decode(reader("83 03 80 83 80 00 00")));
  }

  @Test
  void decodeProposalRejectsWrongArity() {
    // [0, {}, extra] — a 3-element MsgProposeVersions (should be 2).
    assertThrows(HandshakeException.class, () -> Handshake.decodeProposal(reader("83 00 a0 00")));
  }

  @Test
  void decodeAcceptRejectsWrongArity() {
    // [1, 13] — MsgAcceptVersion with arity 2 (missing versionData; should be 3).
    assertThrows(HandshakeException.class, () -> Handshake.decodeResponse(reader("82 01 0d")));
  }
}
