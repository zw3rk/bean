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

import com.zw3rk.bean.diagnostics.UtxoDiagnostics;
import java.nio.file.Path;

/**
 * On-demand operator surface for the no-gap-invariant health check (#75): without starting the
 * node, compare the persisted UTxO-overlay point against the durable chain-store tip and print the
 * verdict. Exits {@code 0} when the invariant holds (overlay ≤ chain-store tip) and {@code 1} when
 * it is violated (overlay AHEAD of the chain store — {@code query utxo} may be gapped).
 *
 * <p>Cheap: it reads the overlay's small checkpoint file and opens the immutable chain store
 * read-only (the index sidecar gives its tip without a full scan); no UTxO scan. Driven by {@code
 * make utxo-health} (DB_DIR=&lt;dir&gt;).
 *
 * <p>Reads exactly the two persisted positions the running node would resume from:
 *
 * <ul>
 *   <li>{@code <db>/utxo-overlay-lsm-point} — the overlay checkpoint ({@code [version, [slot,
 *       hash]]}, written by {@code SnapshotUtxoLsm.checkpoint});
 *   <li>{@code <db>/immutable} — the settled (durable) chain store; its tip is the chain position a
 *       restart can rely on (the volatile &lt;k fragment is in-memory and lost on a restart).
 * </ul>
 */
public final class UtxoHealthMain {

  private UtxoHealthMain() {}

  public static void main(String[] args) throws Exception {
    Path dbDir = null;
    for (int i = 0; i < args.length - 1; i++) {
      if (args[i].equals("--db-dir")) {
        dbDir = Path.of(args[i + 1]);
      }
    }
    if (dbDir == null) {
      System.err.println("usage: utxo-health --db-dir <db/<network> directory>");
      System.exit(2);
      return;
    }

    UtxoDiagnostics health = UtxoDiagnostics.inspect(dbDir);
    System.out.println(health.message());
    if (health.isInvariantViolated()) {
      System.out.println(
          "  → fix: the running follower realigns + re-applies the window automatically (#74); a"
              + " clean re-sync (wipe "
              + dbDir
              + " and resync) also restores a complete view.");
    }
    System.exit(health.isInvariantViolated() ? 1 : 0);
  }
}
