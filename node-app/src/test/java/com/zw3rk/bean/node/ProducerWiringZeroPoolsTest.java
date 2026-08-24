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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.forge.PoolKeys;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * DEF-5 escalation (owner decision 2026-08-24): a {@code --producer} configured with pool key
 * dirs that ALL fail to load must fail hard, not degrade into a silent, healthy-looking follower
 * — a configured producer that cannot forge is an incident the supervisor must restart/alert on,
 * not a quiet mode change logged at WARNING.
 *
 * <p>{@code startBlockProducer} itself is not a drivable seam for this: reaching its pool-start
 * loop requires a full {@code ProducerSpec} — a real {@code ChainDb}, {@code NetworkTarget},
 * {@code HeaderMonitor}, {@code LedgerStateTracker}, {@code Mempool}, {@code BlockSink}, and ~25
 * more collaborators — none of which any existing test in this module constructs (every other
 * {@code ProducerWiringTest} case below exercises an extracted static helper, not the full wiring
 * entry point). So this test drives the narrowest real seam instead: it first grounds the failure
 * mode with the ACTUAL {@link PoolKeys#loadFrom} call the loop makes per key dir (an empty {@code
 * @TempDir} has none of the required {@code kes.skey}/{@code vrf.skey}/{@code opcert.cert} files,
 * so it throws exactly as it would inside the loop's per-pool try/catch), then exercises the
 * extracted post-loop condition helper {@link ProducerWiring#requireStartedPools} the loop calls
 * with the resulting {@code started == 0} count — the minimal seam the fix adds.
 */
final class ProducerWiringZeroPoolsTest {

  @Test
  void anEmptyKeyDirFailsToLoadExactlyAsThePoolStartLoopWouldObserve(@TempDir Path emptyDir) {
    // Grounding: this is the per-pool failure the loop's `catch (Exception e)` isolates — an empty
    // dir has none of the three required secrets, so PoolKeys.loadFrom throws IOException and the
    // loop's `started` counter is never incremented for it.
    assertThrows(IOException.class, () -> PoolKeys.loadFrom(emptyDir));
  }

  @Test
  void zeroStartedPoolsWithConfiguredKeyDirsThrowsNamingTheCondition(
      @TempDir Path badDirOne, @TempDir Path badDirTwo) {
    // RED (pre-fix): requireStartedPools does not exist / the loop never escalates — a configured
    // --producer with 2 unusable pool key dirs silently degrades to a healthy-looking follower.
    // GREEN (post-fix): every dir in the loop failed (started == 0) with a non-empty keyDirs list
    // ⇒ throws, naming the pool-dir count and refusing the silent-follower degrade.
    List<Path> keyDirs = List.of(badDirOne, badDirTwo);

    IllegalStateException thrown =
        assertThrows(
            IllegalStateException.class, () -> ProducerWiring.requireStartedPools(0, keyDirs));

    assertTrue(
        thrown.getMessage().contains("--producer"),
        "names --producer as the configured, now-unusable feature");
    assertTrue(
        thrown.getMessage().contains("2 pool key dir(s)"),
        "names the exact configured pool-dir count: " + thrown.getMessage());
    assertTrue(
        thrown.getMessage().contains("ZERO pools could be started"),
        "names the observed condition: " + thrown.getMessage());
    assertTrue(
        thrown.getMessage().toLowerCase(java.util.Locale.ROOT).contains("silent"),
        "explains why this is an incident, not a quiet degrade: " + thrown.getMessage());
  }

  @Test
  void atLeastOneStartedPoolNeverThrowsEvenWithOtherBadDirsPresent(@TempDir Path badDir) {
    // Per-pool isolation (DEF-5: KEEP-BROAD) must survive the escalation: one good pool among bad
    // ones is still a healthy, running producer — never escalated.
    assertDoesNotThrow(() -> ProducerWiring.requireStartedPools(1, List.of(badDir, badDir)));
  }

  @Test
  void noConfiguredKeyDirsNeverThrows() {
    // The legitimate "no --producer" precondition (defensive here; startBlockProducer never
    // actually reaches the loop with an empty keyDirs — an empty poolKeysDirs is defaulted to a
    // single wallet dir first) must not be conflated with the all-failed case.
    assertDoesNotThrow(() -> ProducerWiring.requireStartedPools(0, List.of()));
  }
}
