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

import java.util.List;

/**
 * The deposit-relevant summary of a transaction's certificates (key 4) plus the ordered {@code
 * certs} list (certificates in transaction order) that the Plutus V3 {@code TxInfo.txInfoTxCerts}
 * and {@code Certifying} script purpose need (B4).
 *
 * <ul>
 *   <li>Stake key registration/deregistration (tags 0/1) move {@code keyDeposit}; a valid tx always
 *       moves it (you cannot register twice or deregister an unregistered key), so it is
 *       deterministic given the protocol parameter.
 *   <li>Conway reg/unreg and DRep certs (7/8/11/12/13/16/17) carry an explicit deposit/refund coin
 *       — always determinable.
 *   <li>Pool registration (tag 3) charges {@code poolDeposit} only on the <em>first</em>
 *       registration; a re-registration charges nothing. Which it is depends on the registered-pool
 *       set (not tracked here), so a tx with a pool registration is excluded from the conservation
 *       check.
 * </ul>
 */
public record Certificates(
    int keyRegistrations,
    int keyDeregistrations,
    boolean poolRegistration,
    long explicitDeposits,
    long explicitRefunds,
    List<Cert> certs) {

  public Certificates {
    certs = List.copyOf(certs);
  }

  public static final Certificates NONE = new Certificates(0, 0, false, 0, 0, List.of());

  /** The deposit summary without the modelled cert list (e.g. synthetic test certificates). */
  public Certificates(
      int keyRegistrations,
      int keyDeregistrations,
      boolean poolRegistration,
      long explicitDeposits,
      long explicitRefunds) {
    this(
        keyRegistrations,
        keyDeregistrations,
        poolRegistration,
        explicitDeposits,
        explicitRefunds,
        List.of());
  }

  public boolean isEmpty() {
    return keyRegistrations == 0
        && keyDeregistrations == 0
        && !poolRegistration
        && explicitDeposits == 0
        && explicitRefunds == 0
        && certs.isEmpty();
  }
}
