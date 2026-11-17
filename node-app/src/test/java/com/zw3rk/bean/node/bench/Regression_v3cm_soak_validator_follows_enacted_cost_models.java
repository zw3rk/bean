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
package com.zw3rk.bean.node.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ScriptPurposePlan;
import com.zw3rk.bean.node.NativeCrypto;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * V3CM: the monitored soak must judge each epoch under the parameters its own governance enacted.
 *
 * <p>{@link MonitoredRuleSoakMain} built its {@code BlockValidator} from the snapshot's array and
 * never handed it to the governance it composed: {@code ReplayGovernance.snapshotBoot} passed no
 * validator to {@code buildGovernance} or {@code buildRatifyMonitor}, so the RATIFY monitor's enact
 * sink updated only the served state. Preview enacted a 251 to 297 PlutusV3 cost-model growth at
 * the epoch-736 boundary; the soak then hashed every V3 transaction's language view with the stale
 * 251 vector and reported a {@code script_data_hash} mismatch on transactions every Haskell node
 * accepted. Upstream judges each block under the ledger state's {@code curPParams}, which EPOCH
 * replaces at the boundary (cardano-ledger {@code a8202cd7f3} {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:327}).
 *
 * <p>Real-data gate: the preview epoch-646 Mithril snapshot and its immutable chunks from 12939
 * through 14726 (the epoch-736 boundary plus its first three PlutusV3 transactions, slots 63616305,
 * 63616344 and 63616459). Every block before the boundary is clean, so a validator that follows the
 * enacted parameters reports zero phase-1 divergences.
 *
 * <p>About 40 minutes, so it is not part of {@code :node-app:test}: run it with {@code make
 * soak-regression V3CM_SNAPSHOT=<snap646 dir> V3CM_CHUNKS=<dir with 12939.chunk..14726.chunk>}
 * ({@code :node-app:soakRegression -Dbean.v3cm.snapshot=… -Dbean.v3cm.chunks=…}). Without both
 * properties it self-skips.
 */
final class Regression_v3cm_soak_validator_follows_enacted_cost_models {

  private static final int FIRST_CHUNK = 12939;
  private static final int LAST_CHUNK = 14726;

  @Test
  @Timeout(value = 120, unit = TimeUnit.MINUTES) // replays ~90 epochs of preview
  void theSoakJudgesEpoch736UnderTheEnacted297ValueV3CostModel(@TempDir Path tmp) throws Exception {
    String snapshotDir = System.getProperty("bean.v3cm.snapshot");
    String chunkDir = System.getProperty("bean.v3cm.chunks");
    Assumptions.assumeTrue(
        snapshotDir != null && chunkDir != null,
        "set -Dbean.v3cm.snapshot and -Dbean.v3cm.chunks to run this real-data gate");
    Path snapshot = Path.of(snapshotDir);
    Path allChunks = Path.of(chunkDir);
    assertTrue(Files.isRegularFile(snapshot.resolve("state")), "missing " + snapshot);

    Path chunks = Files.createDirectories(tmp.resolve("chunks"));
    for (int c = FIRST_CHUNK; c <= LAST_CHUNK; c++) {
      Path src = allChunks.resolve(c + ".chunk");
      assertTrue(Files.isRegularFile(src), "missing " + src);
      Files.createSymbolicLink(chunks.resolve(c + ".chunk"), src);
    }

    // What MonitoredRuleSoakMain.main does before run().
    System.setProperty(ScriptPurposePlan.COUNT_PROPERTY, "true");
    NativeCrypto.requireLibsodiumEd25519();
    NativeCrypto.installLibsodiumBlake2b();

    Path out = tmp.resolve("report.json");
    MonitoredRuleSoakMain.run(snapshot, chunks, "preview", out, tmp.resolve("work"));

    String report = Files.readString(out);
    Matcher m = Pattern.compile("\"phase1Divergences\":(\\d+)").matcher(report);
    assertTrue(m.find(), "no phase1Divergences in " + report);
    assertEquals(
        0L,
        Long.parseLong(m.group(1)),
        "phase-1 divergences on blocks every Haskell node accepted (the first epoch-736 PlutusV3"
            + " transactions, hashed under the snapshot's 251-value V3 cost model): "
            + report);
  }
}
