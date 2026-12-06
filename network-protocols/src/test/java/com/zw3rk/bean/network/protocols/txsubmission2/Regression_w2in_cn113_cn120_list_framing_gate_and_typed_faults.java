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
package com.zw3rk.bean.network.protocols.txsubmission2;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * CN113 (COUNT_FIRST gate, default off): definite-length RequestTxs/ReplyTxIds/ReplyTxs lists are
 * admitted and counted; with the gate on they are refused as the reference's {@code
 * decodeListLenIndef} does. CN120: the V1 inbound faults are typed subclasses.
 */
final class Regression_w2in_cn113_cn120_list_framing_gate_and_typed_faults {

  /** [2, []] with a definite empty list (0x80). */
  private static final byte[] DEFINITE_REQUEST_TXS = {(byte) 0x82, 0x02, (byte) 0x80};

  /** [2, [_ ]] with an indefinite empty list (9f ff). */
  private static final byte[] INDEFINITE_REQUEST_TXS = {
    (byte) 0x82, 0x02, (byte) 0x9f, (byte) 0xff
  };

  @AfterEach
  void clearGate() {
    System.clearProperty(TxSubmission2.INDEFINITE_ONLY_ENFORCE_PROPERTY);
  }

  private static TxSubmission2Message decode(byte[] wire) {
    return TxSubmission2.decode(new CborReader(MemorySegment.ofArray(wire)));
  }

  @Test
  void gateOffAdmitsAndCountsADefiniteList() {
    // CN113 (+) default-off: still admitted, counted
    long before = TxSubmission2.definiteListDisagreements();
    assertTrue(decode(DEFINITE_REQUEST_TXS) instanceof TxSubmission2Message.RequestTxs);
    assertEquals(before + 1, TxSubmission2.definiteListDisagreements());
  }

  @Test
  void gateOnRefusesADefiniteListButAdmitsAnIndefiniteOne() {
    // CN113 (-) enabled: definite refused; (+) indefinite accepted, not counted
    System.setProperty(TxSubmission2.INDEFINITE_ONLY_ENFORCE_PROPERTY, "true");
    assertThrows(ProtocolException.class, () -> decode(DEFINITE_REQUEST_TXS));
    long before = TxSubmission2.definiteListDisagreements();
    assertDoesNotThrow(() -> decode(INDEFINITE_REQUEST_TXS));
    assertEquals(before, TxSubmission2.definiteListDisagreements());
  }

  @Test
  void v1FaultsAreTyped() {
    // CN120: reference ProtocolErrorTxIdsNotRequested for txid replies...
    assertThrows(
        TxSubmission2Server.TxIdsNotRequestedException.class,
        () -> TxSubmission2Server.checkOfferedTxIds(true, 0));
    assertThrows(
        TxSubmission2Server.TxIdsNotRequestedException.class,
        () -> TxSubmission2Server.checkOfferedTxIds(false, TxSubmission2Server.MAX_UNACKED + 1));
    // ... and every typed fault is still a ProtocolException (existing catches keep working).
    assertTrue(
        ProtocolException.class.isAssignableFrom(TxSubmission2Server.TxNotRequestedException.class));
    assertDoesNotThrow(() -> TxSubmission2Server.checkOfferedTxIds(true, 1));
  }
}
