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

import java.util.Map;

/**
 * The reversible effect of applying one block to the UTxO: the entries it
 * {@code consumed} (each with the {@link UtxoEntry} it held, so applying the
 * diff in reverse restores them) and the entries it {@code produced}. Applying
 * removes {@code consumed} keys and adds {@code produced}; undoing does the
 * inverse. A diff is the <em>net</em> effect of the whole block, so an output
 * created and re-spent within the same block does not appear.
 */
public record LedgerDiff(
    Map<Transaction.Input, UtxoEntry> consumed, Map<Transaction.Input, UtxoEntry> produced) {

  public static final LedgerDiff EMPTY = new LedgerDiff(Map.of(), Map.of());
}
