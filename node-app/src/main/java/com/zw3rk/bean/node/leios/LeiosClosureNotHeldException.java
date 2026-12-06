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

/**
 * A certifying Ranking Block was NOT applied because the closure of the Endorser Block it certifies
 * is not available (CN26 / CN55, OWNER ruling 2026-12-06, superseding the 2026-10-14 body-only
 * ruling).
 *
 * <p>Upstream never applies a certifying block without its closure: the ledger apply resolves the
 * certified Endorser Block first and a block it cannot resolve is not applied ({@code
 * Forker.hs:507-555}, {@code applyEndorserBlockIfCertified}; the ChainDB only hands the ledger a
 * block whose closure it holds). This is the HOLD, not a verdict: the block is not invalid. The
 * follow path treats it as any failed apply (the chain store and the sinks roll back to the parent,
 * the block is fetched again) so the same block is judged anew once the closure has been obtained,
 * which the repair queue keeps working on.
 */
public final class LeiosClosureNotHeldException extends RuntimeException {

  public LeiosClosureNotHeldException(String message) {
    super(message);
  }
}
