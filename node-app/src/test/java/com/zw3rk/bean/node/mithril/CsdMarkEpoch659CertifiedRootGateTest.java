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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpoint;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointStore;
import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>H1 — the hard gate plan §3/REVIEW H1 require before any {@code CsdStakeSource} or {@code
 * CsdMessageBuilder} code is written</b> ({@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md} §3 "MW2"; {@code
 * lode/research/mithril/2026-10-04-full-signer-plan-review.md} H1).
 *
 * <p>Claim under test: bean's own {@code mark} stake snapshot, self-frozen at the boundary into
 * epoch 659, equals — value for value, pool for pool — the published mainnet {@code
 * CardanoStakeDistribution} artifact for epoch 658 ({@code mainnet-csd-658.json}, 2,673 pools), and
 * the Mithril MMR root computed over that distribution equals the sealed certificate's {@code
 * cardano_stake_distribution_merkle_root} ({@code 64cf7a69…}).
 *
 * <p><b>Why this needs data this workstream cannot produce offline.</b> The published side ({@code
 * mainnet-csd-658.json} + {@code mainnet-cert-csd-658.json}) is already saved and is already proven
 * internally consistent (the plan's {@code mmr_check.py}: the MMR root of the 2,673-pool
 * distribution reproduces the certificate's {@code cardano_stake_distribution_merkle_root}
 * exactly). What is missing is bean's OWN side: a real {@code mark} snapshot bean itself froze from
 * live mainnet chain data at the epoch-658→659 boundary. There is no such fixture committed to this
 * repository (bean's own synthetic-ground-truth test, {@link
 * BeanMithrilChainObserverSigmaEquivalenceTest}, is explicitly NOT this — see its class javadoc: a
 * live/real-chain comparison "needs a live … node"), no mainnet-synced {@code LedgerState}
 * reachable from this sandbox (the primary checkout's {@code node-app/db} is a symlink to an
 * external volume that is not mounted here), and reproducing one from genesis would mean folding
 * ~14M mainnet blocks (232.8 GB decompressed) — explicitly {@code MW4}'s separate, off-box,
 * owner-gated backfill, not an offline unit-test fixture.
 *
 * <p>The one artifact that actually carries bean's own real mark is the {@code ledger-checkpoint}
 * node-1 (the live mainnet producer) already writes in production — exactly the mechanism {@code
 * Regression_156_sigma7_selffrozen_vs_certified_distribution} uses for the same class of gate at
 * epochs 644-648. That checkpoint is raw chain evidence and is, by the same established convention,
 * never committed to the repository; it is supplied through {@code -Dbean.evidence.dir=<dir>},
 * which this test reads exactly like that regression does. <b>This test is therefore a real,
 * runnable gate, not a stub</b> — it is simply gated on data only the repository owner can supply
 * (see the directory layout below), per the hard rule in the implementation plan: "if the gate
 * cannot be built from data available offline … STOP … do not write the builder."
 *
 * <p><b>Assembling {@code -Dbean.evidence.dir=<dir>}:</b>
 *
 * <pre>{@code
 * mkdir -p <dir>/mithril-csd
 * # already saved by an earlier read-only aggregator fetch — copy as-is, same JSON shape
 * # {epoch, hash, certificate_hash, stake_distribution} this test (and the σ-7 regression) expect:
 * cp .../scratchpad/grok/data/mithril/mainnet-csd-658.json      <dir>/mithril-csd/epoch-658.json
 * cp .../scratchpad/grok/data/mithril/mainnet-cert-csd-658.json <dir>/mithril-csd/cert-658.json
 * # THE MISSING PIECE — node-1's own self-frozen mark, owner-supplied:
 * rsync -a node-1:/srv/bean-db/node/ledger-checkpoint <dir>/ledger-checkpoint
 * nix develop -c gradle :node-app:test --tests CsdMarkEpoch659CertifiedRootGateTest \
 *   -Dbean.evidence.dir=<dir>
 * }</pre>
 *
 * <p><b>Open question for the owner, independent of data availability:</b> node-1's deployed binary
 * was, as of the last certified measurement on file ({@code
 * lode/research/consensus/sigma7-certified-measurement.md} §8), the 2026-07-19 bundle — predating
 * the σ-7 fix ({@code 01c9c4e36}, 2026-08-10, "emit each live outRef once when seeding stake",
 * confirmed an ancestor of this branch's HEAD). That measurement proved bean's live self-frozen
 * mark wrong by +0.14%..+0.32% at epochs 644-648 from exactly this mechanism, attributable to named
 * pools. The fix prevents new double-counts at seed time but, per that document, a double-count
 * once seeded is permanent for the run — so whether epoch 659's checkpoint is clean depends on
 * whether node-1 was restarted onto a fresh bootstrap AFTER the fix landed, not merely on which
 * source tree it was built from. Confirm that before trusting a green result here.
 */
final class CsdMarkEpoch659CertifiedRootGateTest {

  private static final long GATE_EPOCH = 659;
  private static final long CSD_ARTIFACT_EPOCH = 658;
  private static final String EXPECTED_ROOT =
      "64cf7a69368fd8f2a0b1327d7bfe1f7db29ebffdebc2e2387671ba0e6062835b";
  private static final int EXPECTED_POOL_COUNT = 2673;

  @Test
  @DisplayName(
      "H1: bean's mark for epoch 659 == mainnet-csd-658.json, root == certificate 64cf7a69…")
  void markEquals658AndRootMatchesCertificate() throws IOException {
    Path dir = evidenceDir();
    Assumptions.assumeTrue(
        dir != null,
        "no -Dbean.evidence.dir — H1 cannot be evaluated offline: bean's own mark snapshot for"
            + " epoch 659 is not reconstructable from any data committed to this repository or"
            + " reachable from this sandbox (see class javadoc). STOP per the plan's hard gate;"
            + " do not write CsdStakeSource/CsdMessageBuilder until this is green.");

    Optional<LedgerCheckpoint> loaded = LedgerCheckpointStore.load(dir);
    Assumptions.assumeTrue(
        loaded.isPresent(),
        "no valid <evidence-dir>/ledger-checkpoint (magic, container version and sha256 trailer"
            + " are all checked) — this is the one artifact that carries bean's own real mark;"
            + " without it there is nothing on bean's side to compare");

    LedgerState.Snapshot snapshot = LedgerStateCheckpointCodec.decode(loaded.get().sigma());
    LedgerState.Snapshot.Snapshots snaps =
        snapshot
            .snapshots()
            .orElseThrow(() -> new AssertionError("the checkpoint carries no stake snapshots"));
    System.out.printf(
        "[H1] checkpoint settled point slot %d, currentEpoch %d%n",
        loaded.get().settledPoint().slotNo(), snaps.currentEpoch());
    Assumptions.assumeTrue(
        snaps.currentEpoch() == GATE_EPOCH,
        "the supplied checkpoint is for currentEpoch "
            + snaps.currentEpoch()
            + "; H1 is pinned to epoch "
            + GATE_EPOCH
            + " (mark at this boundary == CSD("
            + CSD_ARTIFACT_EPOCH
            + "), the E ↦ E+2 rotation law) — supply node-1's checkpoint from that boundary");

    // Bean's own mark, hex pool id -> lovelace, upstream's `mark > 0` filter applied (pallas
    // chain_observer/pallas_observer.rs:213-235; StakeSnapshot.stakeByPool sums per-pool stake
    // but does not itself drop a pool whose sum happens to be zero).
    StakeSnapshot markSnapshot = snaps.mark();
    Map<String, Long> beanMarkHex = new TreeMap<>();
    markSnapshot
        .stakeByPool()
        .forEach(
            (poolHex, stake) -> {
              if (stake > 0) {
                beanMarkHex.put(poolHex, stake);
              }
            });

    Published published = loadPublished(dir, CSD_ARTIFACT_EPOCH);
    String certRoot = loadCertificateRoot(dir, CSD_ARTIFACT_EPOCH);

    System.out.printf(
        "[H1] bean mark(%d): pools=%d total=%d | published CSD(%d): pools=%d total=%d%n",
        GATE_EPOCH,
        beanMarkHex.size(),
        total(beanMarkHex.values()),
        CSD_ARTIFACT_EPOCH,
        published.byBech32().size(),
        total(published.byBech32().values()));

    assertEquals(
        EXPECTED_POOL_COUNT,
        published.byBech32().size(),
        "the published fixture itself no longer has 2,673 pools — re-fetch mainnet-csd-658.json"
            + " before trusting anything below");

    // --- 1. value-for-value, pool-for-pool, keyed by hex so both sides compare on the same axis.
    Map<String, Long> publishedHex = new TreeMap<>();
    for (Map.Entry<String, Long> e : published.byBech32().entrySet()) {
      String hex =
          PoolIdBech32.toPoolIdHex(e.getKey())
              .orElseThrow(() -> new AssertionError("undecodable pool id " + e.getKey()));
      publishedHex.put(hex, e.getValue());
    }
    Set<String> allPools = new HashSet<>(beanMarkHex.keySet());
    allPools.addAll(publishedHex.keySet());
    List<String> mismatches = new ArrayList<>();
    for (String pool : allPools) {
      Long bean = beanMarkHex.get(pool);
      Long csd = publishedHex.get(pool);
      if (!java.util.Objects.equals(bean, csd)) {
        mismatches.add(
            pool
                + ": bean mark("
                + GATE_EPOCH
                + ")="
                + bean
                + " published CSD("
                + CSD_ARTIFACT_EPOCH
                + ")="
                + csd);
      }
    }
    mismatches.sort(String::compareTo);
    assertTrue(
        mismatches.isEmpty(),
        "H1 RED: "
            + mismatches.size()
            + " of "
            + allPools.size()
            + " pool(s) differ between bean's self-frozen mark and the published distribution"
            + " (pool: bean amount vs published amount):\n"
            + String.join("\n", mismatches.subList(0, Math.min(20, mismatches.size()))));

    // --- 2. the MMR root, computed two ways, must both equal the sealed certificate's root.
    // 2a. sanity: the root re-derived from the PUBLISHED distribution alone must reproduce the
    // certificate (re-proves the plan's offline mmr_check.py result inside this JVM, so a mismatch
    // below is never blamed on this test's own leaf-encoding bug).
    String publishedRoot = computeRoot(published.byBech32());
    assertEquals(
        certRoot,
        publishedRoot,
        "the published distribution's own MMR root does not reproduce the certificate — the fixture"
            + " or this test's leaf encoding is wrong; nothing below is meaningful until this"
            + " passes");

    // 2b. the actual claim: bean's own mark, re-keyed to bech32, must produce the same root.
    Map<String, Long> beanMarkBech32 = new TreeMap<>();
    beanMarkHex.forEach((hex, stake) -> beanMarkBech32.put(PoolIdBech32.toBech32(hex), stake));
    String beanRoot = computeRoot(beanMarkBech32);
    assertEquals(
        certRoot,
        beanRoot,
        "H1 RED: the MMR root over bean's own mark("
            + GATE_EPOCH
            + ") does not equal the sealed certificate root "
            + certRoot
            + " (bean computed "
            + beanRoot
            + ")");
  }

  // --- the published side: already saved, offline, proven self-consistent -----------------------

  private record Published(long epoch, String certificateHash, Map<String, Long> byBech32) {}

  /**
   * Reads {@code <dir>/mithril-csd/epoch-<E>.json}, the exact shape {@code mainnet-csd-E.json} is
   * saved in.
   */
  private static Published loadPublished(Path dir, long epoch) throws IOException {
    Path file = dir.resolve("mithril-csd").resolve("epoch-" + epoch + ".json");
    Object parsed = DiagnosticsJson.parse(Files.readString(file));
    if (!(parsed instanceof Map<?, ?> root)) {
      throw new AssertionError("not a JSON object: " + file);
    }
    long declared = ((Number) root.get("epoch")).longValue();
    if (declared != epoch) {
      throw new AssertionError(file + " declares epoch " + declared + ", expected " + epoch);
    }
    if (!(root.get("stake_distribution") instanceof Map<?, ?> sd) || sd.isEmpty()) {
      throw new AssertionError(file + " carries no stake_distribution");
    }
    Map<String, Long> byBech32 = new TreeMap<>();
    for (Map.Entry<?, ?> e : sd.entrySet()) {
      byBech32.put((String) e.getKey(), ((Number) e.getValue()).longValue());
    }
    return new Published(epoch, (String) root.get("certificate_hash"), byBech32);
  }

  /**
   * Reads {@code <dir>/mithril-csd/cert-<E>.json}, the saved {@code mainnet-cert-csd-E.json} shape.
   */
  private static String loadCertificateRoot(Path dir, long epoch) throws IOException {
    Path file = dir.resolve("mithril-csd").resolve("cert-" + epoch + ".json");
    Object parsed = DiagnosticsJson.parse(Files.readString(file));
    if (!(parsed instanceof Map<?, ?> root)) {
      throw new AssertionError("not a JSON object: " + file);
    }
    if (!(root.get("protocol_message") instanceof Map<?, ?> pm)
        || !(pm.get("message_parts") instanceof Map<?, ?> parts)
        || !(parts.get("cardano_stake_distribution_merkle_root") instanceof String rootHex)) {
      throw new AssertionError(file + " carries no cardano_stake_distribution_merkle_root");
    }
    return rootHex;
  }

  /**
   * The Mithril leaf encoding for a {@code CardanoStakeDistribution}: UTF-8 {@code
   * "{pool_bech32}{stake}"}, inserted in {@code BTreeMap<PartyId,Stake>} order — byte order of the
   * bech32 {@code pool1…} string, which is plain {@link String#compareTo} order for this charset
   * ({@code mithril-common/src/signable_builder/cardano_stake_distribution.rs:24-36,54-62}).
   */
  private static String computeRoot(Map<String, Long> byBech32) {
    List<String> ordered = new ArrayList<>(byBech32.keySet());
    ordered.sort(String::compareTo);
    List<byte[]> leaves = new ArrayList<>(ordered.size());
    for (String bech32 : ordered) {
      String leaf = bech32 + byBech32.get(bech32);
      leaves.add(leaf.getBytes(java.nio.charset.StandardCharsets.UTF_8));
    }
    return HexFormat.of().formatHex(MithrilMmr.computeRoot(leaves));
  }

  private static long total(Iterable<Long> values) {
    long sum = 0;
    for (long v : values) {
      sum += v;
    }
    return sum;
  }

  private static Path evidenceDir() {
    String dir = System.getProperty("bean.evidence.dir");
    return dir == null || dir.isBlank() ? null : Path.of(dir);
  }
}
