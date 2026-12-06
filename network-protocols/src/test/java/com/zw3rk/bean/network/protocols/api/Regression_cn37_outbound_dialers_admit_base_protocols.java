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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.Mux;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** CN37: outbound dialers that speak no Leios wire must not admit ids 16-19 on their bearer. */
final class Regression_cn37_outbound_dialers_admit_base_protocols {

  /** CN37 (+): the capture dialer still carries every reference protocol it uses. */
  @Test
  void captureDialerCarriesTheReferenceProtocols() {
    Set<Integer> ids = OutboundN2nCaptureTransport.DIAL_PROTOCOLS;
    for (int id : new int[] {0, 2, 3, 4, 8, 10}) {
      assertTrue(ids.contains(id), "id " + id);
    }
  }

  /** CN37 (-, regression): no Leios/Peras id is admitted, so a peer sending one is torn down. */
  @Test
  void captureDialerRefusesLeiosIds() {
    for (int id = 16; id <= 19; id++) {
      assertFalse(OutboundN2nCaptureTransport.DIAL_PROTOCOLS.contains(id), "id " + id);
    }
    assertEquals(Mux.N2N_BASE_PROTOCOLS, OutboundN2nCaptureTransport.DIAL_PROTOCOLS);
  }
}
