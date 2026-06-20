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
 * Regression (M8-net #31 tail-loss): a from-genesis BlockFetch worker deposited a unit's blocks
 * WITHOUT checking it got the whole range. {@code BlockFetchClient.collectBatch} returns whatever
 * the peer sent before {@code BatchDone} — a peer serving a <b>partial</b> range, or {@code
 * NoBlocks} because it lacks the range / sits on a fork, yields a <b>short/empty</b> batch with no
 * error. Depositing it stored a chain <b>GAP</b>: the next unit's first block could not link to the
 * short unit's last, so the store recorded a chain-link violation AND ~a unit's worth of blocks was
 * lost.
 *
 * <p>Measured live: a bounded {@code --max 6000000} mainnet sync finished {@code stored=5994000}
 * (exactly 6 units short) with {@code chainLinkViol=6} — six fetches that returned fewer blocks
 * than their unit's points, each a 1-unit gap. Intermittent (depends on a peer not having the
 * range), so it surfaced near tip on a long sync where it wedged the store waiting for the lost
 * {@code nextSeq}.
 *
 * <p>Fix: a fetch is complete only when the returned block count equals the unit's point count; a
 * short fetch is treated as a failure and the unit is re-queued for another peer. These tests pin
 * the pure decision; the first two cases fail against the old "deposit whatever came back".
 */
final class Regression_short_fetch_chain_gap {

  @Test
  void aShortFetchIsNotCompleteAndMustBeRetried() {
    // THE BUG: peer returned 999 of 1000 requested blocks — depositing this stores a chain gap.
    assertFalse(
        FromGenesisSync.fetchedAllBlocks(999, 1000),
        "a short range (peer lacks part of it) is an incomplete fetch — retry, don't deposit");
  }

  @Test
  void anEmptyFetchIsNotComplete() {
    // NoBlocks (peer lacks the range / is on a fork) returns 0 blocks — the worst gap (a whole
    // unit).
    assertFalse(
        FromGenesisSync.fetchedAllBlocks(0, 1000),
        "NoBlocks must be retried — depositing 0 blocks loses the whole unit");
  }

  @Test
  void aFullRangeIsComplete() {
    assertTrue(
        FromGenesisSync.fetchedAllBlocks(1000, 1000),
        "the peer delivered every requested block — a valid unit to deposit");
    assertTrue(FromGenesisSync.fetchedAllBlocks(1, 1), "a single-block unit fully delivered");
  }
}
