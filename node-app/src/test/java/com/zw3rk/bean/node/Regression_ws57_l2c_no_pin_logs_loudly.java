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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS52 L2 (c) / WS57: {@code BlockValidator.captureParentFork} falls back to the LIVE (moving) view
 * when no UTxO pin is wired -- a misconfiguration production never has ("Production always wires
 * the LSM pin today" -- see {@code SnapshotUtxoLsm.pinnedLiveView}, wired at {@code
 * SnapshotBoot.java:506}), but an async MONITOR job judged against it would be judged against
 * whatever the live view has become by the time the worker gets to it, not the parent it was
 * captured for.
 *
 * <p>An earlier version of this fix made an unpinned forward-extend MONITOR job count {@code
 * STATE_UNAVAILABLE} instead of ever building the fork. That is a stronger guarantee, but it broke
 * several pre-existing tests that deliberately drive the gate with an unpinned validator and a live
 * view that never actually moves during the test (queue-budget timing tests, and the L-A1 "shipped
 * default admits an invalid branch" characterization suite) -- there the fallback is harmless, and
 * forcing them to fail was a change to what they characterize, not a bug fix, so it was reverted
 * rather than editing those tests without approval. The fix landed here instead: the fallback still
 * happens (unchanged runtime/verdict behaviour, so nothing that already depends on it breaks), but
 * it is never SILENT -- a WARNING names the risk every time it is taken, so a production regression
 * that forgets to wire the pin is loud, not invisible.
 *
 * <p>The node's {@code System.Logger} backend ({@code BeanConsoleLogger}) is a plain console
 * logger, not {@code java.util.logging} routing (see {@code BeanLoggerFinder}); WARNING/ERROR write
 * to {@code System.err}, resolved lazily per call, so redirecting it before the call is the
 * project's own idiom for asserting on a log line (see {@code
 * Regression_follow11_selection_tick_error_surfaced}).
 */
final class Regression_ws57_l2c_no_pin_logs_loudly {

  @Test
  void capturingAnUnpinnedForkLogsAWarningNamingTheRisk() {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    BlockValidator validator = new BlockValidator(live, null, -1);
    // Deliberately no setParentUtxoPin(...).

    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    PrintStream savedErr = System.err;
    BlockValidator fork;
    try {
      System.setErr(new PrintStream(errBuf, true));
      fork = validator.captureParentFork(new LedgerPoint(100L, new byte[32]));
    } finally {
      System.setErr(savedErr);
    }

    assertNotNull(fork, "the fallback itself is unchanged: captureParentFork still builds a fork");
    String log = errBuf.toString();
    assertTrue(
        log.contains("no UTxO pin wired"),
        "captureParentFork must WARN, not stay silent, when it falls back to the live view:\n"
            + log);
  }
}
