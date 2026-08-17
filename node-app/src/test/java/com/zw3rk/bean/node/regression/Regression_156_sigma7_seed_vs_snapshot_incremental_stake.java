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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.node.StakeConsistencyCheck;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * σ-7, <b>seed vs fold</b>: is the UTxO half of bean's σ already wrong at the bootstrap seed, or
 * does it drift as blocks fold?
 *
 * <p>The node seeds the UTxO half of σ by re-deriving it from the persisted snapshot UTxO —
 * {@code snapshotUtxo.forEachLiveOutput(ls::seedUtxo)}, {@code
 * SnapshotLedgerStateFactory.java:231} — and never compares the result against the snapshot's own
 * {@code utxosStakeDistr}, even though {@link SnapshotLoader#loadIncrementalStakeCredMap} exists
 * and the sibling accounting path performs exactly that comparison and fails closed on mismatch
 * ({@code LedgerAccountingSnapshotSeed.seedExactUtxo}). This runs that missing comparison on the
 * producer's own inputs.
 *
 * <p><b>What each outcome means.</b>
 *
 * <ul>
 *   <li><b>Equal</b> ⇒ the seed is exact and every σ difference measured against the certified
 *       distribution ({@code Regression_156_sigma7_selffrozen_vs_certified_distribution}) entered
 *       later — during the per-block fold, at an epoch boundary, or in the reward half.
 *   <li><b>Unequal</b> ⇒ the seed itself mis-attributes stake, and the diverging credentials name
 *       the address class bean gets wrong. The per-credential deltas are printed so they can be
 *       joined straight onto the per-pool differences.
 * </ul>
 *
 * <p>Both sides are the production code paths: {@link SnapshotUtxoLsm#forEachLiveOutput} over the
 * snapshot's {@code tables} file (the exact iteration the node bootstrap uses, including the
 * {@code MemPackTxOut} address/coin decode) feeding {@link LedgerState#seedUtxo}, diffed by {@link
 * StakeConsistencyCheck#diff} (the #159 σ-exactness differ).
 *
 * <p><b>Evidence, never committed</b> — raw chain evidence stays outside the repository. {@code
 * -Dbean.evidence.dir=<dir>} holding
 * {@code boot-<slot>/state} and {@code boot-<slot>/tables} — a read-only copy of the Mithril
 * snapshot directory the producer actually bootstrapped from:
 *
 * <pre>{@code
 * rsync -a node.example.com:/srv/bean-db/db/ledger/192838212/ ~/bean-156-evidence/boot-192838212/
 * nix develop -c gradle :node-app:sigma7Measurement -Dbean.evidence.dir=$HOME/bean-156-evidence
 * }</pre>
 */
final class Regression_156_sigma7_seed_vs_snapshot_incremental_stake {

  /** Mainnet network id — fills the reconstructed header of the compact ada-only TxOut forms. */
  private static final int MAINNET = 1;

  @Test
  @DisplayName("σ-7 seed: the bootstrap UTxO seed must reproduce the snapshot's own IncrementalStake")
  void seedReproducesTheSnapshotIncrementalStake(@TempDir Path tmp) throws Exception {
    Path boot = bootDir();
    Assumptions.assumeTrue(boot != null, "no <evidence-dir>/boot-<slot>/{state,tables}");
    Path statePath = boot.resolve("state");
    Path tables = boot.resolve("tables");

    // cardano-node's own per-credential UTxO stake, as it wrote it into the snapshot.
    Map<Credential, Long> upstream =
        SnapshotLoader.loadIncrementalStakeCredMap(Files.readAllBytes(statePath));

    // bean's re-derivation, through the production seed path.
    LedgerState ledger = new LedgerState();
    long[] outputs = {0};
    try (LsmUtxoStore overlay =
        LsmUtxoStore.create(tmp.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(tables, MAINNET, null, overlay);
      utxo.forEachLiveOutput(
          (input, address, coin) -> {
            outputs[0]++;
            ledger.seedUtxo(input, address, coin);
          });
    }
    Map<Credential, Long> bean = ledger.incrementalStakeByCredential();

    StakeConsistencyCheck.Result result =
        StakeConsistencyCheck.diff(nonZero(bean), nonZero(upstream));
    System.out.printf(
        "[seed] %s: %d live outputs seeded | bean credentials=%d Σ=%d | snapshot credentials=%d"
            + " Σ=%d%n",
        boot.getFileName(),
        outputs[0],
        nonZero(bean).size(),
        sum(bean),
        nonZero(upstream).size(),
        sum(upstream));
    System.out.printf(
        "[seed] divergences=%d netDelta=%+d absDelta=%d%n",
        result.divergences().size(), result.netDelta(), result.absDelta());
    result.divergences().stream()
        .sorted((a, b) -> Long.compare(Math.abs(b.delta()), Math.abs(a.delta())))
        .limit(25)
        .forEach(
            d ->
                System.out.printf(
                    "[seed]   %s%s: bean=%d snapshot=%d Δ=%+d%n",
                    d.credential().isScript() ? "script:" : "key:",
                    java.util.HexFormat.of().formatHex(d.credential().hash()),
                    d.live(),
                    d.scan(),
                    d.delta()));

    assertTrue(outputs[0] > 1_000_000, "the snapshot UTxO table must have been scanned in full");
    assertTrue(
        result.exact(),
        "bean's bootstrap UTxO seed differs from the snapshot's own IncrementalStake in "
            + result.divergences().size()
            + " credential(s) (net "
            + result.netDelta()
            + ", abs "
            + result.absDelta()
            + " lovelace) — the UTxO half of σ is wrong before a single block folds");
  }

  /**
   * The same comparison the accounting seed performs ({@code
   * LedgerAccountingSnapshotSeed.normalize}): a credential with zero stake is the same as an absent
   * one, so an explicit zero on either side is not a divergence.
   */
  private static Map<Credential, Long> nonZero(Map<Credential, Long> values) {
    Map<Credential, Long> out = new HashMap<>(values.size());
    values.forEach(
        (c, v) -> {
          if (v != null && v != 0L) {
            out.put(c, v);
          }
        });
    return out;
  }

  private static long sum(Map<Credential, Long> values) {
    return values.values().stream().mapToLong(Long::longValue).sum();
  }

  /** The {@code boot-<slot>} directory carrying both a {@code state} and a {@code tables} file. */
  private static Path bootDir() throws IOException {
    String dir = System.getProperty("bean.evidence.dir");
    if (dir == null || dir.isBlank()) {
      return null;
    }
    Map<String, Path> candidates = new TreeMap<>();
    try (var entries = Files.list(Path.of(dir))) {
      entries
          .filter(p -> p.getFileName().toString().startsWith("boot-"))
          .filter(p -> Files.isRegularFile(p.resolve("state")))
          .filter(p -> Files.isRegularFile(p.resolve("tables")))
          .forEach(p -> candidates.put(p.getFileName().toString(), p));
    }
    return candidates.isEmpty() ? null : candidates.values().iterator().next();
  }
}
