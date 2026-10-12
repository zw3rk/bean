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
import static org.junit.jupiter.api.Assertions.assertNull;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Workstream FS-W4b: the catch-up parity harness is the only caller of the settled ledger
 * checkpointer of its composition.
 *
 * <p>{@code SettledLedgerCheckpointer} is not thread-safe. The node calls {@code advance} from one
 * place, the periodic {@code overlay-checkpoint} loop (every 60 s). The harness calls it from its
 * main thread at every digest point, and it used to do so while that loop of the booted composition
 * could call it too: two threads folding one settled pair and writing one bundle. A run of the real
 * mainnet span takes far longer than 60 s, so the loop did tick during it.
 *
 * <p>The composition now gives the checkpointer a holder the loop does not read. This test pins
 * that: the composition has a checkpointer, and the loop's holder is empty.
 */
final class Regression_fs_w3_parity_harness_checkpointer_driver {

  @Test
  void thePeriodicLoopOfTheCompositionCannotReachTheSettledLedgerCheckpointer(@TempDir Path dir)
      throws Exception {
    String saved = System.getProperty("cardano.bean.ledger.checkpoint");
    System.setProperty("cardano.bean.ledger.checkpoint", "true");
    try (CatchUpParityComposition comp = ParityFixtures.boot(dir).get()) {
      assertNotNull(
          comp.ledgerCheckpointer(), "the checkpoint mode is on: there is a checkpointer");
      assertNull(
          comp.periodicLoopLedgerCheckpointer(),
          "the overlay-checkpoint loop must not reach the checkpointer the harness drives");
    } finally {
      if (saved == null) {
        System.clearProperty("cardano.bean.ledger.checkpoint");
      } else {
        System.setProperty("cardano.bean.ledger.checkpoint", saved);
      }
    }
  }
}
