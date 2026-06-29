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
package com.zw3rk.bean.network.protocols;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborException;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * A representative wired violation point: the shared N2N responder-violation helper must emit a
 * structured {@link ProtocolViolation} carrying the peer identity and a violation type, so an
 * adversarial peer's out-of-protocol / malformed message is attributable (and the peer de-peerable).
 */
final class RespondersViolationTest {

  @Test
  void endOnViolationEmitsAStructuredEventWithThePeer() {
    AtomicReference<ProtocolViolation> seen = new AtomicReference<>();
    ProtocolViolationLog log = ProtocolViolationLog.counting(seen::set);

    Responders.endOnViolation(
        log,
        "in /9.9.9.9:3001",
        "chain-sync",
        new ProtocolException("MsgRollForward in the Idle state"));

    ProtocolViolation v = seen.get();
    assertEquals("in /9.9.9.9:3001", v.peer());
    assertEquals(ProtocolViolationType.PROTOCOL_STATE, v.type());
    // The protocol name and the underlying reason both survive into the detail.
    assertEquals(
        "chain-sync: MsgRollForward in the Idle state", v.detail());
    assertEquals(1, log.count(ProtocolViolationType.PROTOCOL_STATE));
  }

  @Test
  void aCborExceptionIsClassifiedAsMalformed() {
    // A decode failure from the untrusted peer surfaces as MALFORMED_CBOR, not a state violation.
    AtomicReference<ProtocolViolation> seen = new AtomicReference<>();
    ProtocolViolationLog log = ProtocolViolationLog.counting(seen::set);

    Responders.endOnViolation(
        log, "in /9.9.9.9:3001", "block-fetch", new CborException("reserved major-7"));

    assertEquals(ProtocolViolationType.MALFORMED_CBOR, seen.get().type());
  }
}
