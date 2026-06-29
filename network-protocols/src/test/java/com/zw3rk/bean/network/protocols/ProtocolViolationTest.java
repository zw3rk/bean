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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;
import org.junit.jupiter.api.Test;

/**
 * Positive + negative tests for the structured {@link ProtocolViolation} event and its canonical log
 * line — the single shape every peer-attributable protocol violation is emitted through.
 */
final class ProtocolViolationTest {

  @Test
  void formatsTheCanonicalLogLine() {
    ProtocolViolation v =
        new ProtocolViolation(
            "inbound:/1.2.3.4:5001",
            ProtocolViolationType.HANDSHAKE_REFUSED,
            "no common version with network magic 999",
            Instant.EPOCH);
    // The owner directive: peer identity + violation type + detail, in one greppable line.
    assertEquals(
        "[violation] peer=inbound:/1.2.3.4:5001 type=HANDSHAKE_REFUSED"
            + " detail=no common version with network magic 999",
        v.logLine());
  }

  @Test
  void defaultsTheTimestampWhenOmitted() {
    Instant before = Instant.now();
    ProtocolViolation v =
        new ProtocolViolation("peer", ProtocolViolationType.MALFORMED_CBOR, "bad");
    assertNotNull(v.at());
    assertTrue(!v.at().isBefore(before), "timestamp is stamped at construction");
  }

  @Test
  void rejectsNullFields() {
    assertThrows(
        NullPointerException.class,
        () -> new ProtocolViolation(null, ProtocolViolationType.PROTOCOL_STATE, "d"));
    assertThrows(
        NullPointerException.class, () -> new ProtocolViolation("p", null, "d"));
    assertThrows(
        NullPointerException.class,
        () -> new ProtocolViolation("p", ProtocolViolationType.PROTOCOL_STATE, null));
  }
}
