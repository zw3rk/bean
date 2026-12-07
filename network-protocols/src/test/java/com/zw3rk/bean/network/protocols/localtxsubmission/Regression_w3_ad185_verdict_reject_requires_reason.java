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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/** AD185: {@code Verdict.reject(null)} fails at the factory; {@code accept()} keeps a null reason. */
final class Regression_w3_ad185_verdict_reject_requires_reason {

  // (-) and regression
  @Test
  void rejectWithoutAReasonFailsFast() {
    assertThrows(NullPointerException.class, () -> LocalTxSubmitHandler.Verdict.reject(null));
  }

  // (+)
  @Test
  void acceptKeepsANullReasonAndRejectKeepsItsReason() {
    LocalTxSubmitHandler.Verdict ok = LocalTxSubmitHandler.Verdict.accept();
    assertTrue(ok.accepted());
    assertNull(ok.reason());
    LocalTxSubmitHandler.Verdict no = LocalTxSubmitHandler.Verdict.reject(new byte[] {1});
    assertFalse(no.accepted());
    assertArrayEquals(new byte[] {1}, no.reason());
  }
}
