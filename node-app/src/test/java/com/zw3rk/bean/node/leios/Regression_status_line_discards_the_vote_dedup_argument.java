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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferBook;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosVoteDedupGate;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The vote-dedup counters were rendered into the status line as an ARGUMENT with no matching {@code
 * %s} in the format string, and {@link String#format} discards a surplus argument in silence — no
 * exception, no warning. So {@code vote-dedup:} never once printed, and "the counter never showed
 * up" was read as possible evidence that the gate was not firing, when in fact the gate was working
 * and the instrument was simply not connected.
 *
 * <p>That matters more than a missing word in a log line: the dedup gate is the thing that stops
 * ~13 intake links re-broadcasting every vote 13 times, and it is the only place the duplication is
 * counted. An instrument nobody can read is not an instrument.
 *
 * <p>Pinned here: every optional fragment of the status line renders, in order, with the LAST one —
 * the one a miscount silently swallows — asserted by name.
 */
final class Regression_status_line_discards_the_vote_dedup_argument {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4);

  private static byte[] poolId() {
    byte[] a = new byte[28];
    java.util.Arrays.fill(a, (byte) 0xA1);
    return a;
  }

  private static LeiosProducerService service() {
    byte[] pool = poolId();
    Mempool mempool = new Mempool(Map.of(), null, -1, 1 << 20);
    return LeiosProducerService.build(
            0,
            LeiosTestStake.DEVNET_EPOCHS,
            LeiosTestStake.keyed(List.of(new PoolStake(pool, 1000))),
            LeiosTestStake.operators(List.of(pool)),
            List.of(pool),
            PARAMS,
            mempool,
            new LeiosProducerStore())
        .orElseThrow();
  }

  @Test
  @Timeout(60)
  @DisplayName("(+) the wired vote-dedup gate renders its counters on the status line")
  void theVoteDedupFragmentRenders() {
    LeiosProducerService svc = service();
    svc.setVoteDedupGate(new LeiosVoteDedupGate(LeiosVoteDedupGate.DEFAULT_CAPACITY));
    String status = svc.status();
    assertTrue(
        status.contains("vote-dedup: seen=0 dropped=0"),
        "the gate is wired, so its counters must reach the log: " + status);
  }

  @Test
  @Timeout(60)
  @DisplayName("(-) the fragment BEFORE it must not be displaced — a miscount shifts everything")
  void theFragmentsBeforeItStillRender() {
    // The failure mode is positional: String.format binds argument i to placeholder i, so a
    // missing placeholder silently drops the LAST argument while everything before it still
    // looks right. Assert both ends so a future fix that adds the placeholder in the WRONG place
    // (shifting the offer-book fragment onto the dedup slot) fails here rather than in production.
    LeiosProducerService svc = service();
    svc.setOfferBook(new LeiosOfferBook());
    svc.setVoteDedupGate(new LeiosVoteDedupGate(LeiosVoteDedupGate.DEFAULT_CAPACITY));
    String status = svc.status();
    assertTrue(status.contains("offer-book:"), "the offer-book fragment still renders: " + status);
    assertTrue(status.contains("vote-dedup:"), "and the dedup fragment after it: " + status);
    assertTrue(
        status.indexOf("offer-book:") < status.indexOf("vote-dedup:"),
        "in the order the arguments are passed: " + status);
  }

  @Test
  @Timeout(60)
  @DisplayName("(-) an unwired gate still omits the fragment entirely")
  void anUnwiredGateOmitsTheFragment() {
    assertTrue(!service().status().contains("vote-dedup:"), "null gate ⇒ no fragment");
  }
}
