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
package com.zw3rk.bean.network.protocols.api;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.network.protocols.ProtocolViolationType;
import org.junit.jupiter.api.Test;

/**
 * ZD41: a refused handshake is a {@code HANDSHAKE_REFUSED} violation. The facade used {@code
 * ViolationKind.valueOf(type.name())}, which threw for it (and for HEADER_CRYPTO), so the genuine
 * event was lost and replaced by a bogus PROTOCOL_STATE one.
 */
final class Regression_zd41_every_violation_type_has_a_facade_kind {

  @Test
  void handshakeRefusedKeepsItsOwnKind() {
    assertEquals(
        N2nResponderSession.ViolationKind.HANDSHAKE_REFUSED,
        InboundN2nListener.violationKind(ProtocolViolationType.HANDSHAKE_REFUSED));
  }

  @Test
  void everyInternalTypeMapsToTheSameNamedKind() {
    for (ProtocolViolationType type : ProtocolViolationType.values()) {
      N2nResponderSession.ViolationKind kind =
          assertDoesNotThrow(() -> InboundN2nListener.violationKind(type), type.name());
      assertEquals(type.name(), kind.name());
    }
  }
}
