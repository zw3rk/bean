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
package com.zw3rk.bean.node.sync.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.sync.FromGenesisSync;
import org.junit.jupiter.api.Test;

/**
 * Regression (turbo-p2p Fix B): the head-of-line hedge re-fetched a stuck unit on a second worker,
 * but when the losing worker (the slow original, or a worker that polled a hedge duplicate
 * lingering in the queue) later deposited a seq the store had <b>already applied</b>, {@code
 * putIfAbsent} re-added it to the reorder buffer as an <b>orphan</b> — never drained (it is {@code
 * < nextSeq}) yet holding the block bytes. Measured live: the reorder buffer piled to ~1460 (≫ the
 * 194 in-flight cap), a memory leak heading for OOM.
 *
 * <p>Fix: a stored-seq watermark — a unit is deposited only if it is the <b>first finisher</b> of a
 * <b>not-yet-stored</b> seq (and stale hedge duplicates are skipped at poll time). These tests pin
 * the pure decision; the first case fails against the buggy unconditional {@code putIfAbsent}.
 */
final class Regression_hedge_orphan_reorder {

  @Test
  void aStaleHedgeDepositForAnAlreadyStoredUnitIsRejected() {
    // THE BUG: a late finisher (firstFinisher=true) deposits seq 5, but the store already applied
    // through seq 10 — the buggy code re-added seq 5 to the reorder buffer as a never-drained
    // orphan.
    assertFalse(
        FromGenesisSync.acceptDeposit(true, 5L, 10L),
        "a deposit for an already-stored seq must be dropped — no reorder-buffer orphan");
    assertTrue(FromGenesisSync.alreadyStored(5L, 10L), "seq 5 < storedSeq 10 ⇒ already stored");
  }

  @Test
  void theFirstFinisherOfANotYetStoredUnitIsAccepted() {
    assertTrue(
        FromGenesisSync.acceptDeposit(true, 10L, 10L),
        "first finisher of the next-to-store seq ⇒ deposit");
    assertTrue(
        FromGenesisSync.acceptDeposit(true, 42L, 10L), "first finisher of a later seq ⇒ deposit");
    assertFalse(FromGenesisSync.alreadyStored(10L, 10L), "seq == storedSeq is the next to store");
  }

  @Test
  void aHedgeLoserIsRejected() {
    // The hedge winner already removed assigned[seq], so the loser is not the first finisher.
    assertFalse(
        FromGenesisSync.acceptDeposit(false, 10L, 10L), "a hedge loser must not double-deposit");
    // And a loser whose seq is also already stored is doubly rejected.
    assertFalse(FromGenesisSync.acceptDeposit(false, 5L, 10L));
  }
}
