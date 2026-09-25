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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;

/**
 * The one tag-19 proof-of-possession predicate every ledger path in this process binds: Gate B
 * ({@code LedgerHandleTxApplier}'s {@code DijkstraLedgerValidator}) and, through {@link
 * #installProcessWide()}, every {@code LedgerValidator} — mempool admission, block apply, forge
 * retention, dry-run. One method, so the paths cannot disagree about which proofs verify.
 */
public final class LeiosPopVerifier {

  private LeiosPopVerifier() {}

  /** Whether {@code blsPop} is a valid proof of possession for {@code blsPubKey}. */
  public static boolean verifies(byte[] blsPubKey, byte[] blsPop) {
    return BlsVote.verifyPossessionProof(blsPubKey, blsPop);
  }

  /** Install {@link #verifies} as the process-wide verifier. Call once at boot. */
  public static void installProcessWide() {
    LeiosKeyRegistrationRule.install(LeiosPopVerifier::verifies);
  }
}
