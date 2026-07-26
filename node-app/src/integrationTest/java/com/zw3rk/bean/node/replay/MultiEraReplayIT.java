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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * The unified multi-era validating replay ({@link MultiEraReplay}) over real <b>mainnet</b>
 * (genesis-sync goal #5): one value-carrying pass that, per transaction, validates the vkey
 * witnesses <em>and</em> checks ADA value conservation while applying the UTxO transition. This is
 * the integration of the components verified piecewise by {@code MultiEraWitnessIT} and {@code
 * MultiEraConservationIT}, exercised together through the production engine.
 *
 * <p>Contiguous chunk windows make within-window outputs resolvable; the assertion is that across
 * the windows there are <b>zero witness violations and zero conservation violations</b>.
 *
 * <p>Opt-in: needs {@code -Dcardano.bean.mainnet.immutable=<dir>}; run with {@code
 * -Dcardano.bean.test.maxHeap=6g}. Override windows with {@code
 * -Dcardano.bean.mainnet.replay.windows=from-to,…}.
 */
final class MultiEraReplayIT {

  private static final long MAINNET_KEY_DEPOSIT = 2_000_000L;
  // Small era-spanning windows: Ed25519 witness verification dominates, so keep the default opt-in
  // run quick (Shelley, Babbage, Conway). Widen via -Dcardano.bean.mainnet.replay.windows for a soak.
  private static final String DEFAULT_WINDOWS = "210-217,3500-3507,6500-6507";

  @Test
  void validatesWitnessesAndConservationInOnePass() throws IOException {
    Path immutable = Path.of(System.getProperty("cardano.bean.mainnet.immutable", "/nonexistent"));
    Assumptions.assumeTrue(
        Files.isDirectory(immutable),
        "mainnet immutable DB not present (set -Dcardano.bean.mainnet.immutable=<dir>)");

    String windows = System.getProperty("cardano.bean.mainnet.replay.windows", DEFAULT_WINDOWS);
    long totalApplied = 0;
    long totalConservationChecked = 0;
    long witnessViolations = 0;
    long conservationViolations = 0;

    for (String window : windows.split(",")) {
      String[] fromTo = window.trim().split("-");
      int from = Integer.parseInt(fromTo[0].trim());
      int to = Integer.parseInt(fromTo[1].trim());
      MultiEraReplay replay = new MultiEraReplay(MAINNET_KEY_DEPOSIT);
      for (int c = from; c <= to; c++) {
        Path chunk = immutable.resolve(String.format("%05d.chunk", c));
        if (!Files.isRegularFile(chunk)) {
          continue;
        }
        for (ImmutableChunk.Block blk : ImmutableChunk.blocks(Files.readAllBytes(chunk))) {
          if (blk.eraTag() >= 2) {
            replay.applyBlock(blk.raw());
          }
        }
      }
      totalApplied += replay.txApplied();
      totalConservationChecked += replay.conservationChecked();
      witnessViolations += replay.witnessViolations();
      conservationViolations += replay.conservationViolations();
    }

    System.out.printf(
        "[multi-era-replay] applied=%d conservationChecked=%d witnessViolations=%d"
            + " conservationViolations=%d%n",
        totalApplied, totalConservationChecked, witnessViolations, conservationViolations);
    assertTrue(totalApplied > 0, "the windows must apply transactions");
    assertTrue(totalConservationChecked > 0, "some transactions must be conservation-checked");
    assertEquals(0, witnessViolations, "every applied tx's vkey witnesses must verify");
    assertEquals(0, conservationViolations, "every resolvable tx must conserve value");
  }
}
