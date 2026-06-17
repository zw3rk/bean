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

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.node.forge.PoolKeys;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Compute bean's <b>leadership schedule</b> for an epoch the way the producer does — for every
 * slot, {@link BlockForge#evaluateVrf} the slot VRF against the epoch nonce η, then {@link
 * BlockForge#isLeader} against the pool's relative stake σ — and print the leader slots. Used to
 * <b>cross-check against {@code cardano-cli query leadership-schedule}</b>: bean and the node must
 * produce the identical slot set (validating bean's nonce decode, the {@code candidate ⭒
 * lastEpochBlock} next-epoch nonce, the σ rotation, the VRF evaluation, and the leader threshold).
 *
 * <p>Computes the <em>next</em> epoch after the snapshot ({@code η = nonces.nextEpochNonce()},
 * {@code σ = distributionOf(mark)}). Inputs via {@code -Dcardano.bean.sched.snapshot=<state>} and
 * {@code -Dcardano.bean.sched.pools=<dir,dir,…>}; needs {@code -Dcardano.bean.libsodium.path}.
 * Skipped if the snapshot is absent.
 */
final class LeadershipScheduleIT {

  private static final HexFormat HEX = HexFormat.of();
  private static final long PREVIEW_EPOCH_LEN = 86_400L;

  @Test
  @Timeout(600)
  void computeLeadershipScheduleForBeanPools() throws Exception {
    Path state = Path.of(System.getProperty("cardano.bean.sched.snapshot", "db/preview/db/ledger"));
    Assumptions.assumeTrue(Files.isRegularFile(state), "snapshot state not present: " + state);
    byte[] s = Files.readAllBytes(state);

    long snapEpoch = SnapshotLoader.loadEpoch(s);
    long target = snapEpoch + 1; // the snapshot's mark + nextEpochNonce govern the NEXT epoch
    byte[] eta =
        SnapshotLoader.loadNonces(s).nextEpochNonce().value(); // η(target) = candidate ⭒ lab
    StakeSnapshot mark = SnapshotLoader.loadStakeSnapshot(s, 0); // mark → σ(target)
    // σ(target) = each pool's frozen stake in the mark over the total active stake. Use the mark's
    // own per-pool aggregation directly — the nesPd/set distribution only lists pools active in the
    // SNAPSHOT epoch, so pools that activate in `target` (e.g. fresh delegations) would be missing.
    Map<String, Long> markByPool = mark.stakeByPool();
    long totalActive = markByPool.values().stream().mapToLong(Long::longValue).sum();

    long from = target * PREVIEW_EPOCH_LEN; // linear Preview epoch schedule
    long to = (target + 1) * PREVIEW_EPOCH_LEN;
    Ratio f = Ratio.of(1, 20); // active-slot coefficient

    System.out.printf(
        "%n=== bean leadership schedule: epoch %d  η=%s…  slots [%d, %d) ===%n",
        target, HEX.formatHex(eta).substring(0, 16), from, to);

    String pools = System.getProperty("cardano.bean.sched.pools", "");
    Assumptions.assumeTrue(!pools.isBlank(), "set -Dcardano.bean.sched.pools=<dir,dir,…>");
    for (String d : pools.split(",")) {
      Path dir = Path.of(d.trim());
      if (!Files.isDirectory(dir)) {
        continue;
      }
      PoolKeys k = PoolKeys.loadFrom(dir);
      String poolId = HEX.formatHex(Blake2b.hash224(k.coldVerificationKey()));
      long stake = markByPool.getOrDefault(poolId, 0L);
      if (stake == 0) {
        System.out.printf(
            "%-12s pool %s…  σ=0 → 0 leader slots%n", dir.getFileName(), poolId.substring(0, 12));
        continue;
      }
      Ratio sigma = Ratio.of(stake, totalActive);
      List<Long> slots = new ArrayList<>();
      for (long slot = from; slot < to; slot++) {
        BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, eta, k.vrfSecretKey());
        if (BlockForge.isLeader(cert, sigma, f)) {
          slots.add(slot);
        }
      }
      System.out.printf(
          "%-12s pool %s…  σ=%d/%d  → %d leader slot(s): %s%n",
          dir.getFileName(), poolId.substring(0, 12), stake, totalActive, slots.size(), slots);
    }
  }
}
