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
package com.zw3rk.bean.node.checkpoint;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.node.LedgerCheckpointRealDbSoak;
import org.junit.jupiter.api.Test;

/**
 * The #157 offline real-ImmutableDb VERIFY soak, wired as a CI-gated regression: it runs the full
 * {@link LedgerCheckpointRealDbSoak} against a <b>real settled ImmutableDb</b> + Mithril snapshot
 * the operator points it at, and requires <b>exit code 0</b> — 0 σ+gov divergence across every
 * settled epoch boundary (fresh-fold ≡ restore-then-fold, including the incremental-UTxO-stake
 * re-derivation that live VERIFY never exercises). This is the load-bearing σ gate for the
 * VERIFY→TRUST flip.
 *
 * <p><b>Gated on {@code -Dsoak.immutabledb}</b> (forwarded to the test JVM by the {@code soak.}
 * prefix in {@code cardano-bean.java-conventions.gradle.kts}). Absent ⇒ the test is
 * <em>skipped</em>, so offline CI / {@code make test} never needs a large db. To run it:
 *
 * <pre>
 *   nix develop -c gradle :node-app:integrationTest \
 *     --tests "com.zw3rk.bean.node.checkpoint.Regression_157_realdb_verify_soak" \
 *     -Dsoak.immutabledb=/path/to/db/preprod/immutable \
 *     -Dsoak.snapshot=/path/to/mithril/snapshot-dir \
 *     -Dsoak.network=preprod --offline --console=plain --rerun-tasks
 * </pre>
 *
 * A large preprod db can hold millions of live UTxO outputs; bump the test heap with {@code
 * -Dcardano.bean.test.maxHeap=8g} (honoured by the java-conventions test task). The equivalent
 * standalone (non-test) invocation is the {@code :node-app:ledgerCheckpointRealDbSoak} run task.
 */
final class Regression_157_realdb_verify_soak {

  @Test
  void realDbFreshFoldEqualsResumeFoldZeroDivergence() throws Exception {
    String db = System.getProperty("soak.immutabledb");
    String snapshot = System.getProperty("soak.snapshot");
    assumeTrue(
        db != null && !db.isBlank(),
        "set -Dsoak.immutabledb=<path to db/<net>/immutable> to run the #157 real-db VERIFY soak");
    assumeTrue(
        snapshot != null && !snapshot.isBlank(),
        "set -Dsoak.snapshot=<Mithril snapshot dir with state+tables> to run the soak");

    // runFromProperties reads the -Dsoak.* inputs and returns the soak's exit code:
    // 0 = clean (0 divergence), 1 = a σ/gov DIVERGENCE was found, 2 = setup error.
    int exit = LedgerCheckpointRealDbSoak.runFromProperties();
    assertEquals(
        0,
        exit,
        "the real-db VERIFY soak must be byte-exact (fresh-fold ≡ resume-fold) at every settled"
            + " epoch boundary — a non-zero exit means a σ/gov divergence (exit 1) or a setup"
            + " problem (exit 2); see the soak log above");
  }
}
