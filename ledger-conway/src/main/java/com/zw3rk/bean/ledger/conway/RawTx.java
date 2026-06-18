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
package com.zw3rk.bean.ledger.conway;

/**
 * A transaction ready for block inclusion, as the raw CBOR of its three parts plus its phase-2
 * validity flag. The forge splices these bytes verbatim — it never re-encodes — so a block body is
 * byte-exact regardless of how the transaction was decoded for validation. {@code auxiliaryData} is
 * {@code null} when the transaction carries none.
 */
public record RawTx(byte[] body, byte[] witnessSet, byte[] auxiliaryData, boolean valid) {

  /**
   * Defensively copies the raw-CBOR arrays so the record cannot be mutated through a retained
   * reference to a constructor argument. {@code auxiliaryData} may be {@code null}.
   *
   * <p><b>Note:</b> the generated accessors return the internal arrays by reference — callers (e.g.
   * the forge, which splices {@link #body()}/{@link #witnessSet()} into a block body) must treat
   * them as read-only.
   */
  public RawTx {
    body = body.clone();
    witnessSet = witnessSet.clone();
    auxiliaryData = auxiliaryData == null ? null : auxiliaryData.clone();
  }
}
