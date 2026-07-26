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

import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.util.Optional;

/** A protocol's owner-neutral pending-order address matcher and intent decoder. */
public interface DexOrderDef {

  Dex dex();

  /** Whether the raw CIP-19 address belongs to this protocol's supported order script. */
  boolean isOrderAddress(byte[] address);

  /**
   * Decode a normalized swap intent from the immutable output pieces.
   *
   * <p>Empty means the datum is absent/malformed, the order is not a supported swap, or required
   * protocol context is not current and unambiguous.
   */
  Optional<DexOrderIntent> decodeOrderIntent(MultiAsset value, long coin, byte[] inlineDatum);
}
