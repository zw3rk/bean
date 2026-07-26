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
package com.zw3rk.bean.dex.pending;

import java.util.Arrays;
import java.util.HexFormat;

/** Minimal CIP-19 payment-credential matching needed by pending-order definitions. */
final class PendingOrderAddress {

  private PendingOrderAddress() {}

  static boolean hasPaymentCredential(byte[] address, String credentialHex) {
    if (address == null || address.length < 29) {
      return false;
    }
    int type = (address[0] & 0xFF) >>> 4;
    if (type > 7) {
      return false;
    }
    return Arrays.equals(
        Arrays.copyOfRange(address, 1, 29), HexFormat.of().parseHex(credentialHex));
  }
}
