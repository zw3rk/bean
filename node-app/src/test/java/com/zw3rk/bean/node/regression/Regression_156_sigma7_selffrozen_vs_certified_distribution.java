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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpoint;
import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointStore;
import com.zw3rk.bean.diagnostics.internal.json.DiagnosticsJson;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.StakeSnapshots;
import com.zw3rk.bean.node.mithril.PoolIdBech32;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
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
 * σ-7, measured against an <b>independent, Mithril-certified oracle</b> instead of against bean's
 * own chain: per pool, does the σ bean <em>froze itself</em> equal the σ cardano-node froze?
 *
 * <p><b>Why this replaces the header-corpus measurement.</b> The previous σ-7 measurement counted
 * "canonical headers bean's σ would reject" over a copy of bean's own ImmutableDb. An adversarial
 * review showed that number rests on unestablished canonicality (the corpus is bean's own chain,
 * and part of it was admitted while {@code -Dcardano.bean.peer.leadership.off=true} was set), and
 * that a miss there is not attributable to σ alone — {@code LeaderElection}, the header/record
 * parser, the checkpoint parser, and a checkpoint/segment fork mismatch are all in that path. This
 * measurement removes every one of them: it reads <b>no headers at all</b>, runs <b>no leader
 * election</b>, and compares two per-pool lovelace maps. A difference here is σ, or it is nothing.
 *
 * <p><b>The oracle.</b> Mithril's aggregator publishes a per-epoch {@code CardanoStakeDistribution}
 * artifact — the Cardano stake distribution as its own cardano-node computed it, sealed by an STM
 * multi-signature of the mainnet SPO set (the certificate's {@code signed_entity_type} is {@code
 * {"CardanoStakeDistribution": E}}, {@code sealed_at} the boundary into {@code E+1}). Empirically —
 * and pinned by {@link #certifiedDistributionsReproduceTheSnapshotsOwnFrozenTriple()} on real
 * mainnet bytes, three snapshots and ~2700 per-pool values each:
 *
 * <pre>
 *   CardanoStakeDistribution(E)  ==  nesPd(E + 2)  ==  the mark frozen at the boundary into E+1
 * </pre>
 *
 * which is exactly the rotation law {@code lode/research/consensus/sigma7-rca.md} §2 derives from
 * {@code NewEpoch.hs:172} + {@code Snap.hs:111-116}: σ(E) is the mark frozen at the boundary into
 * E−1. The artifact is sealed at that freeze instant, so it is not a proxy — it is the object.
 *
 * <p><b>Evidence, never committed</b> — raw chain evidence stays outside the repository. {@code
 * -Dbean.evidence.dir=<dir>} holding:
 *
 * <pre>{@code
 * # node-1's own settled ledger checkpoint — the three marks bean froze itself
 * rsync -a node.example.com:/srv/bean-db/node/ledger-checkpoint \
 *   ~/bean-156-evidence/ledger-checkpoint
 * # the bootstrap ledger state cardano-node itself wrote (the oracle's cross-check)
 * rsync -a node.example.com:/srv/bean-db/db/ledger/192838212/state \
 *   ~/bean-156-evidence/boot-192838212/state
 * # the certified oracle
 * mkdir -p ~/bean-156-evidence/mithril-csd
 * for e in 640 641 642 643 644 645 646; do curl -s \
 *   https://aggregator.release-mainnet.api.mithril.network/aggregator/artifact/cardano-stake-distribution/epoch/$e \
 *   -o ~/bean-156-evidence/mithril-csd/epoch-$e.json; done
 * nix develop -c gradle :node-app:sigma7Measurement -Dbean.evidence.dir=$HOME/bean-156-evidence
 * }</pre>
 */
final class Regression_156_sigma7_selffrozen_vs_certified_distribution {

  private static final HexFormat HEX = HexFormat.of();

  /**
   * The rotation law as one function: the Mithril artifact labelled {@code E} carries the pool
   * distribution that governs leader election in epoch {@code E + 2}.
   */
  private static long certifiedArtifactEpochGoverning(long governedEpoch) {
    return governedEpoch - 2;
  }

  // -----------------------------------------------------------------------------------------
  // 1. The oracle is cardano-node's own nesPd — pinned, on real mainnet bytes, three times over.
  // -----------------------------------------------------------------------------------------

  /**
   * <b>The oracle validation, and the only reason to believe anything below.</b> A Mithril {@code
   * CardanoStakeDistribution} is only useful here if it is the distribution cardano-node itself
   * froze. The bootstrap Mithril <em>ledger state</em> — a completely separate artifact, produced
   * by a different pipeline weeks apart — carries cardano-node's own {@code mark/set/go} triple.
   * This asserts that all three, aggregated by bean's own {@link StakeSnapshot#stakeByPool()}, are
   * reproduced <b>exactly, per pool and in total</b>, by the three corresponding certified
   * artifacts under the {@code E ↦ E+2} law.
   *
   * <p>Three independent 17-digit totals plus ~2700 per-pool lovelace values each. That
   * simultaneously establishes (a) the oracle really is cardano-node's nesPd, (b) the rotation law,
   * on data rather than on documentation, and (c) that bean's snapshot loader and per-pool
   * aggregation are exact on the loaded path — the claim {@code 071a9abfe} pinned for one epoch and
   * one pool, here for three epochs and every pool.
   */
  @Test
  @DisplayName("oracle: the certified distributions reproduce the bootstrap snapshot's own triple")
  void certifiedDistributionsReproduceTheSnapshotsOwnFrozenTriple() throws IOException {
    Path dir = evidenceDir();
    Assumptions.assumeTrue(dir != null, "no -Dbean.evidence.dir");
    byte[] state = bootstrapState(dir);
    Assumptions.assumeTrue(state != null, "no bootstrap ledger state in -Dbean.evidence.dir");

    long snapshotEpoch = SnapshotLoader.loadEpoch(state);
    System.out.printf("[oracle] bootstrap ledger state, epoch %d%n", snapshotEpoch);
    // index 0 = mark (governs snapshotEpoch+1), 1 = set (governs snapshotEpoch), 2 = go (…−1).
    long[] governed = {snapshotEpoch + 1, snapshotEpoch, snapshotEpoch - 1};
    int compared = 0;
    for (int index = 0; index < 3; index++) {
      Map<String, Long> stored = SnapshotLoader.loadStakeSnapshot(state, index).stakeByPool();
      Certified certified = certified(dir, certifiedArtifactEpochGoverning(governed[index]));
      if (certified == null) {
        continue;
      }
      long storedTotal = total(stored);
      System.out.printf(
          "[oracle] σ(%d): stored snapshot[%d] pools=%d total=%d | certified CSD(%d) pools=%d"
              + " total=%d | certificate %s%n",
          governed[index],
          index,
          stored.size(),
          storedTotal,
          certified.artifactEpoch(),
          certified.byPool().size(),
          certified.total(),
          certified.certificateHash());
      assertEquals(
          certified.total(),
          storedTotal,
          "σ("
              + governed[index]
              + "): the certified total must equal the total of the snapshot cardano-node itself"
              + " wrote — if this differs, the E↦E+2 law or the oracle is wrong and nothing below"
              + " means anything");
      // Per pool, not only in total: a compensating pair of errors would pass a total-only check.
      List<String> mismatches = new ArrayList<>();
      for (String pool : union(stored.keySet(), certified.byPool().keySet())) {
        long a = stored.getOrDefault(pool, 0L);
        long b = certified.byPool().getOrDefault(pool, 0L);
        if (a != b) {
          mismatches.add(pool + ": stored=" + a + " certified=" + b);
        }
      }
      mismatches.sort(String::compareTo);
      assertTrue(
          mismatches.isEmpty(),
          "σ("
              + governed[index]
              + "): "
              + mismatches.size()
              + " pool(s) differ between the stored snapshot and the certified artifact:\n"
              + String.join("\n", mismatches.subList(0, Math.min(10, mismatches.size()))));
      compared++;
    }
    assertEquals(
        3,
        compared,
        "all three of the bootstrap snapshot's stored distributions must have been compared —"
            + " fewer means a certified artifact was missing and the oracle is unvalidated");
  }

  // -----------------------------------------------------------------------------------------
  // 2. The measurement: bean's SELF-frozen σ against that oracle.
  // -----------------------------------------------------------------------------------------

  /**
   * <b>The σ-7 failing case.</b> node-1's own settled {@code ledger-checkpoint} carries the three
   * marks bean froze itself — {@code go/set/mark}, governing {@code currentEpoch−1 / currentEpoch /
   * currentEpoch+1}. Each is compared, per pool, against the certified distribution cardano-node
   * froze at the very same boundary.
   *
   * <p>Read through the production {@link LedgerCheckpointStore#load} (which validates the magic,
   * the container version <em>and</em> the SHA-256 trailer over the whole body) and the production
   * {@link LedgerStateCheckpointCodec#decode} (which validates its own magic and format version and
   * rejects trailing data). No hand-rolled parser is anywhere in this path, so "the checkpoint
   * parser is wrong" is not an available explanation for a difference.
   *
   * <p>The report derives the <b>exact expected false-reject probability</b> per canonical block
   * from the σ difference alone: a pool of true relative stake σ<sub>t</sub> wins a slot iff its
   * {@code leaderValue < 1−(1−f)^σt}, and bean admits iff {@code leaderValue < 1−(1−f)^σb}, so
   * {@code P(bean rejects | the network accepted) = 1 − (1−(1−f)^σb)/(1−(1−f)^σt)}, and the
   * per-block rate is the σ<sub>t</sub>-weighted sum over all pools. No header corpus, no
   * canonicality assumption, no extrapolation.
   */
  @Test
  @DisplayName("σ-7: bean's self-frozen σ must equal the certified per-pool distribution")
  void selfFrozenSigmaMatchesTheCertifiedDistribution() throws IOException {
    Path dir = evidenceDir();
    Assumptions.assumeTrue(dir != null, "no -Dbean.evidence.dir");
    Optional<LedgerCheckpoint> loaded = LedgerCheckpointStore.load(dir);
    Assumptions.assumeTrue(
        loaded.isPresent(),
        "no valid <evidence-dir>/ledger-checkpoint (magic, version and sha256 are all checked)");
    LedgerState.Snapshot snapshot = LedgerStateCheckpointCodec.decode(loaded.get().sigma());
    LedgerState.Snapshot.Snapshots snaps =
        snapshot
            .snapshots()
            .orElseThrow(() -> new AssertionError("the checkpoint carries no stake snapshots"));
    System.out.printf(
        "[σ-7] checkpoint settled point slot %d, currentEpoch %d, registeredPools=%d%n",
        loaded.get().settledPoint().slotNo(),
        snaps.currentEpoch(),
        snapshot.registeredPools().size());

    Map<Long, StakeSnapshot> beanByGovernedEpoch = new TreeMap<>();
    beanByGovernedEpoch.put(snaps.currentEpoch() - 1, snaps.go());
    beanByGovernedEpoch.put(snaps.currentEpoch(), snaps.set());
    beanByGovernedEpoch.put(snaps.currentEpoch() + 1, snaps.mark());

    List<String> failures = new ArrayList<>();
    int measured = 0;
    for (Map.Entry<Long, StakeSnapshot> e : beanByGovernedEpoch.entrySet()) {
      long epoch = e.getKey();
      Certified certified = certified(dir, certifiedArtifactEpochGoverning(epoch));
      if (certified == null) {
        System.out.printf("[σ-7] σ(%d): no certified artifact on disk — not measured%n", epoch);
        continue;
      }
      measured++;
      StakeSnapshot frozen = e.getValue();
      Map<String, Long> bean = frozen.stakeByPool();
      long beanTotal = total(bean);
      Comparison c = compare(bean, beanTotal, certified);
      System.out.printf(
          "[σ-7] σ(%d): bean pools=%d creds=%d total=%d | certified pools=%d total=%d"
              + " | Δtotal=%+d (%+.4f%%)%n",
          epoch,
          bean.size(),
          frozen.stake().size(),
          beanTotal,
          certified.byPool().size(),
          certified.total(),
          beanTotal - certified.total(),
          100.0 * (beanTotal - certified.total()) / certified.total());
      System.out.printf(
          "[σ-7] σ(%d): per-pool numerator Δ: %d differ, Σ|Δ|=%d, Σ+=%d over %d pools,"
              + " Σ−=%d over %d pools, worst +%d (%s), worst −%d (%s)%n",
          epoch,
          c.differing(),
          c.absDelta(),
          c.positive(),
          c.positiveCount(),
          c.negative(),
          c.negativeCount(),
          c.worstOver(),
          c.worstOverPool(),
          c.worstUnder(),
          c.worstUnderPool());
      System.out.printf(
          "[σ-7] σ(%d): relative σ: %d pool(s) below the certified σ (false-reject risk),"
              + " worst shortfall %.6f%% (%s); expected false-rejects per canonical block ="
              + " %.6f%% (1 in %.0f)%n",
          epoch,
          c.sigmaBelowCount(),
          100.0 * c.worstSigmaShortfall(),
          c.worstSigmaShortfallPool(),
          100.0 * c.falseRejectRate(),
          c.falseRejectRate() > 0 ? 1.0 / c.falseRejectRate() : Double.POSITIVE_INFINITY);
      c.topShortfalls().forEach(line -> System.out.println("[σ-7]   " + line));
      System.out.printf("[σ-7] σ(%d): the largest per-pool numerator differences:%n", epoch);
      c.topDeltas().forEach(line -> System.out.println("[σ-7]   " + line));
      // Separately: the frozen pool set filter. distributionOf drops a pool absent from the
      // snapshot's own frozen pool set, which would zero that pool's σ outright — a different
      // failure mode from a wrong numerator, so it is reported apart from the Δ above.
      PoolDistribution dist =
          StakeSnapshots.distributionOf(frozen, snapshot.registeredPools());
      Set<String> listed = new HashSet<>();
      dist.pools().forEach(p -> listed.add(HEX.formatHex(p.poolId())));
      List<String> zeroed = new ArrayList<>();
      for (Map.Entry<String, Long> p : bean.entrySet()) {
        if (!listed.contains(p.getKey()) && p.getValue() != 0L) {
          zeroed.add(p.getKey() + ": frozen stake=" + p.getValue() + " but dropped by distributionOf");
        }
      }
      System.out.printf(
          "[σ-7] σ(%d): distributionOf lists %d of %d frozen pools; %d dropped WITH stake%n",
          epoch, dist.pools().size(), bean.size(), zeroed.size());
      zeroed.forEach(l -> System.out.println("[σ-7]   " + l));
      if (c.differing() > 0 || !zeroed.isEmpty()) {
        failures.add(
            String.format(
                "σ(%d): %d of %d pools differ from the certified distribution (Σ|Δ|=%d lovelace,"
                    + " Δtotal=%+d, %d pools below the certified σ, %d dropped with stake,"
                    + " expected false-reject rate %.6f%% per block)",
                epoch,
                c.differing(),
                certified.byPool().size(),
                c.absDelta(),
                beanTotal - certified.total(),
                c.sigmaBelowCount(),
                zeroed.size(),
                100.0 * c.falseRejectRate()));
      }
    }
    assertTrue(
        measured > 0,
        "no certified artifact matched any of the checkpoint's three marks — nothing was measured");
    assertTrue(
        failures.isEmpty(),
        "bean's self-frozen σ disagrees with the σ cardano-node froze at the same boundary:\n"
            + String.join("\n", failures));
  }

  // -----------------------------------------------------------------------------------------
  // 3. Localisation: which credentials carry the difference, and are they even registered?
  // -----------------------------------------------------------------------------------------

  /**
   * <b>Where the difference lives.</b> Two orthogonal cuts through the same checkpoint, both
   * reported rather than asserted (this method's job is to localise, not to gate):
   *
   * <ol>
   *   <li><b>The registration filter.</b> cardano-ledger freezes {@code (dom activeDelegs) ◁
   *       (credStake ∪ rewards)} <em>after</em> dropping non-registered credentials ({@code
   *       State/Stake.hs}'s {@code Map.dropMissing -- ignore non-registered stake credentials});
   *       {@code LedgerState.freezeLiveSnapshot} iterates the delegation map alone. If bean carries
   *       delegated-but-unregistered credentials, their stake is the excess. Counted here against
   *       the checkpoint's own {@code registeredStake}.
   *   <li><b>The per-pool credential diff.</b> For the pools carrying the largest difference, the
   *       credential set bean froze is diffed against the credential set cardano-node froze for the
   *       same pool in the bootstrap snapshot — naming the exact credentials, their stake, and
   *       where cardano-node put them instead.
   * </ol>
   */
  @Test
  @DisplayName("σ-7 localisation: the registration filter and the per-pool credential diff")
  void localiseTheDifferenceToCredentials() throws IOException {
    Path dir = evidenceDir();
    Assumptions.assumeTrue(dir != null, "no -Dbean.evidence.dir");
    Optional<LedgerCheckpoint> loaded = LedgerCheckpointStore.load(dir);
    Assumptions.assumeTrue(loaded.isPresent(), "no valid <evidence-dir>/ledger-checkpoint");
    byte[] state = bootstrapState(dir);
    Assumptions.assumeTrue(state != null, "no bootstrap ledger state in -Dbean.evidence.dir");

    LedgerState.Snapshot snapshot = LedgerStateCheckpointCodec.decode(loaded.get().sigma());
    LedgerState.Snapshot.Snapshots snaps = snapshot.snapshots().orElseThrow();
    long governed = snaps.currentEpoch() - 1; // `go`, the oldest self-frozen mark on the checkpoint
    StakeSnapshot frozen = snaps.go();
    Certified certified = certified(dir, certifiedArtifactEpochGoverning(governed));
    Assumptions.assumeTrue(certified != null, "no certified artifact for σ(" + governed + ")");

    // (1) delegated-but-not-registered.
    long unregistered = 0;
    long unregisteredStake = 0;
    Map<String, Long> unregisteredByPool = new HashMap<>();
    for (Map.Entry<com.zw3rk.bean.ledger.conway.Credential, byte[]> d :
        frozen.delegations().entrySet()) {
      if (snapshot.registeredStake().contains(d.getKey())) {
        continue;
      }
      long s = frozen.stake().getOrDefault(d.getKey(), 0L);
      unregistered++;
      unregisteredStake += s;
      unregisteredByPool.merge(HEX.formatHex(d.getValue()), s, Long::sum);
    }
    System.out.printf(
        "[σ-7 loc] σ(%d): frozen credentials=%d, of which NOT in registeredStake=%d carrying %d"
            + " lovelace (Δtotal is %d)%n",
        governed,
        frozen.stake().size(),
        unregistered,
        unregisteredStake,
        total(frozen.stakeByPool()) - certified.total());
    unregisteredByPool.entrySet().stream()
        .sorted(Map.Entry.<String, Long>comparingByValue().reversed())
        .limit(10)
        .forEach(p -> System.out.printf("[σ-7 loc]   unregistered stake on %s: %d%n", p.getKey(), p.getValue()));

    // (2) per-pool credential diff against the bootstrap snapshot cardano-node wrote.
    Map<String, Long> beanByPool = frozen.stakeByPool();
    List<String> worst =
        beanByPool.keySet().stream()
            .sorted(
                (a, b) ->
                    Long.compare(
                        Math.abs(beanByPool.get(b) - certified.byPool().getOrDefault(b, 0L)),
                        Math.abs(beanByPool.get(a) - certified.byPool().getOrDefault(a, 0L))))
            .limit(5)
            .toList();
    StakeSnapshot bootMark = SnapshotLoader.loadStakeSnapshot(state, 0);
    Map<com.zw3rk.bean.ledger.conway.Credential, byte[]> bootDelegations = bootMark.delegations();
    long bootEpoch = SnapshotLoader.loadEpoch(state);
    Map<com.zw3rk.bean.ledger.conway.Credential, Long> bootIncremental =
        SnapshotLoader.loadIncrementalStakeCredMap(state);
    Map<com.zw3rk.bean.ledger.conway.Credential, com.zw3rk.bean.ledger.conway.StakeAccount>
        bootAccounts = SnapshotLoader.loadAccounts(state);
    for (String pool : worst) {
      long delta = beanByPool.get(pool) - certified.byPool().getOrDefault(pool, 0L);
      List<String> extras = new ArrayList<>();
      long extraStake = 0;
      long beanDelegators = 0;
      for (Map.Entry<com.zw3rk.bean.ledger.conway.Credential, byte[]> d :
          frozen.delegations().entrySet()) {
        if (!HEX.formatHex(d.getValue()).equals(pool)) {
          continue;
        }
        beanDelegators++;
        byte[] upstream = bootDelegations.get(d.getKey());
        String upstreamPool = upstream == null ? "ABSENT" : HEX.formatHex(upstream);
        if (upstreamPool.equals(pool)) {
          continue;
        }
        long s = frozen.stake().getOrDefault(d.getKey(), 0L);
        extraStake += s;
        extras.add(
            (d.getKey().isScript() ? "script:" : "key:")
                + HEX.formatHex(d.getKey().hash())
                + " stake="
                + s
                + " cardano-node had it on "
                + upstreamPool
                + " registered="
                + snapshot.registeredStake().contains(d.getKey()));
      }
      long bootPoolDelegators =
          bootDelegations.values().stream().filter(v -> HEX.formatHex(v).equals(pool)).count();
      System.out.printf(
          "[σ-7 loc] pool %s: Δ=%+d | bean delegators=%d, bootstrap-snapshot delegators=%d,"
              + " credentials bean assigns here that the bootstrap snapshot did not: %d carrying"
              + " %d lovelace%n",
          pool, delta, beanDelegators, bootPoolDelegators, extras.size(), extraStake);
      extras.stream().sorted().limit(8).forEach(x -> System.out.println("[σ-7 loc]   " + x));
      // Per credential, split against everything cardano-node wrote for the same credential: its
      // frozen stake two epochs earlier, and the two components that make it up at the snapshot
      // slot. `frozen − liveReward` is bean's implied UTxO half (the live reward map is the
      // closest split the checkpoint carries — the freeze does not store the two halves apart).
      frozen.delegations().entrySet().stream()
          .filter(d -> HEX.formatHex(d.getValue()).equals(pool))
          .sorted(
              (a, b) ->
                  Long.compare(
                      frozen.stake().getOrDefault(b.getKey(), 0L),
                      frozen.stake().getOrDefault(a.getKey(), 0L)))
          .limit(6)
          .forEach(
              d -> {
                var cred = d.getKey();
                long beanFrozen = frozen.stake().getOrDefault(cred, 0L);
                long liveReward = snapshot.rewardBalances().getOrDefault(cred, 0L);
                long bootFrozen = bootMark.stake().getOrDefault(cred, 0L);
                long bootUtxo = bootIncremental.getOrDefault(cred, 0L);
                long bootReward =
                    bootAccounts.containsKey(cred) ? bootAccounts.get(cred).rewards() : 0L;
                System.out.printf(
                    "[σ-7 loc]     %s%s: bean frozen=%d (live reward=%d ⇒ implied utxo=%d)"
                        + " | cardano-node: frozen(mark@%d)=%d utxosStakeDistr=%d rewards=%d"
                        + " (sum=%d)%n",
                    cred.isScript() ? "script:" : "key:",
                    HEX.formatHex(cred.hash()),
                    beanFrozen,
                    liveReward,
                    beanFrozen - liveReward,
                    bootEpoch,
                    bootFrozen,
                    bootUtxo,
                    bootReward,
                    bootUtxo + bootReward);
              });
    }
  }

  // -----------------------------------------------------------------------------------------
  // 4. The pool-count delta: pools cardano-node lists that bean's distribution does not.
  // -----------------------------------------------------------------------------------------

  /**
   * <b>The 155-pool delta, chased.</b> {@code 071a9abfe} recorded that bean's {@code distributionOf}
   * lists 2696 pools where the stored {@code nesPd} lists 2851, and concluded the 155 missing ones
   * must carry zero stake "because the totals match". That is an inference from one aggregate, and
   * an aggregate cannot exclude a compensating pair of errors. This checks it directly against the
   * per-pool {@code individualTotalPoolStake} cardano-node itself wrote into {@code nesPd}:
   *
   * <ul>
   *   <li>every pool bean's aggregation omits must carry <b>zero</b> stake in {@code nesPd} —
   *       otherwise bean's σ for it is 0 and every header it issues is false-rejected; and
   *   <li>every pool both carry must carry the <b>same</b> lovelace.
   * </ul>
   *
   * <p>Runs the real production aggregation — {@link StakeSnapshots#distributionOf} over the loaded
   * {@code set} snapshot and the live VRF-key map, exactly as {@code
   * LedgerState.poolDistributionForEpoch} does for the current epoch.
   */
  @Test
  @DisplayName("the pools bean's distribution omits carry zero stake in cardano-node's own nesPd")
  void poolsOmittedFromBeansDistributionCarryNoStake() throws IOException {
    Path dir = evidenceDir();
    Assumptions.assumeTrue(dir != null, "no -Dbean.evidence.dir");
    byte[] state = bootstrapState(dir);
    Assumptions.assumeTrue(state != null, "no bootstrap ledger state in -Dbean.evidence.dir");

    PoolDistribution nesPd = SnapshotLoader.loadPoolDistr(state);
    Map<String, Long> stored = new HashMap<>();
    for (PoolDistribution.PoolStake p : nesPd.pools()) {
      stored.put(HEX.formatHex(p.poolId()), p.totalStake());
    }
    PoolDistribution bean =
        StakeSnapshots.distributionOf(
            SnapshotLoader.loadStakeSnapshot(state, 1), SnapshotLoader.loadStakePoolVrfKeys(state));
    Map<String, Long> beanByPool = new HashMap<>();
    for (PoolDistribution.PoolStake p : bean.pools()) {
      beanByPool.put(HEX.formatHex(p.poolId()), p.stakeNumerator());
    }

    assertTrue(stored.size() > 1000, "the bootstrap state must carry a real nesPd, not an empty one");
    assertEquals(
        nesPd.totalActiveStake(),
        bean.totalActiveStake(),
        "bean's aggregation must reproduce nesPd's totalActiveStake bit-exactly");

    List<String> omittedWithStake = new ArrayList<>();
    List<String> differing = new ArrayList<>();
    long omitted = 0;
    for (Map.Entry<String, Long> e : stored.entrySet()) {
      Long beanStake = beanByPool.get(e.getKey());
      if (beanStake == null) {
        omitted++;
        if (e.getValue() != 0L) {
          omittedWithStake.add(e.getKey() + ": nesPd stake=" + e.getValue());
        }
      } else if (!beanStake.equals(e.getValue())) {
        differing.add(e.getKey() + ": bean=" + beanStake + " nesPd=" + e.getValue());
      }
    }
    List<String> invented =
        beanByPool.keySet().stream().filter(p -> !stored.containsKey(p)).sorted().toList();
    System.out.printf(
        "[pool-delta] nesPd pools=%d, bean's distributionOf pools=%d, omitted=%d"
            + " (of which non-zero stake: %d), differing=%d, invented=%d, totalActiveStake=%d%n",
        stored.size(),
        beanByPool.size(),
        omitted,
        omittedWithStake.size(),
        differing.size(),
        invented.size(),
        nesPd.totalActiveStake());
    omittedWithStake.sort(String::compareTo);
    omittedWithStake.forEach(l -> System.out.println("[pool-delta] " + l));
    differing.sort(String::compareTo);
    differing.forEach(l -> System.out.println("[pool-delta] " + l));

    assertTrue(
        omittedWithStake.isEmpty(),
        omittedWithStake.size()
            + " pool(s) carry stake in cardano-node's nesPd but are absent from bean's"
            + " distribution — bean's σ for each is 0:\n"
            + String.join("\n", omittedWithStake.subList(0, Math.min(20, omittedWithStake.size()))));
    assertTrue(
        differing.isEmpty(),
        differing.size()
            + " pool(s) carry a different lovelace in bean's distribution than in nesPd:\n"
            + String.join("\n", differing.subList(0, Math.min(20, differing.size()))));
    assertTrue(
        invented.isEmpty(),
        "bean's distribution lists " + invented.size() + " pool(s) nesPd does not: " + invented);
  }

  // --- comparison -------------------------------------------------------------------------------

  /** Mainnet active-slot coefficient, as a double for the closed-form reject probability. */
  private static final double F = 0.05;

  /**
   * One bean-frozen mark compared, per pool, against the certified distribution that governs the
   * same epoch, plus the closed-form false-reject rate the difference implies.
   */
  private record Comparison(
      long differing,
      long absDelta,
      long positive,
      long positiveCount,
      long negative,
      long negativeCount,
      long worstOver,
      String worstOverPool,
      long worstUnder,
      String worstUnderPool,
      long sigmaBelowCount,
      double worstSigmaShortfall,
      String worstSigmaShortfallPool,
      double falseRejectRate,
      List<String> topShortfalls,
      List<String> topDeltas) {}

  private static Comparison compare(Map<String, Long> bean, long beanTotal, Certified certified) {
    long differing = 0;
    long absDelta = 0;
    long positive = 0;
    long positiveCount = 0;
    long negative = 0;
    long negativeCount = 0;
    long worstOver = 0;
    String worstOverPool = "-";
    long worstUnder = 0;
    String worstUnderPool = "-";
    long sigmaBelowCount = 0;
    double worstShortfall = 0;
    String worstShortfallPool = "-";
    double rejectRate = 0;
    List<String> shortfalls = new ArrayList<>();
    List<long[]> deltaIndex = new ArrayList<>();
    List<String> deltaPools = new ArrayList<>();
    for (String pool : union(bean.keySet(), certified.byPool().keySet())) {
      long b = bean.getOrDefault(pool, 0L);
      long t = certified.byPool().getOrDefault(pool, 0L);
      long delta = b - t;
      if (delta != 0) {
        deltaIndex.add(new long[] {Math.abs(delta), deltaPools.size(), b, t, delta});
        deltaPools.add(pool);
        differing++;
        absDelta += Math.abs(delta);
        if (delta > 0) {
          positive += delta;
          positiveCount++;
          if (delta > worstOver) {
            worstOver = delta;
            worstOverPool = pool;
          }
        } else {
          negative += delta;
          negativeCount++;
          if (delta < worstUnder) {
            worstUnder = delta;
            worstUnderPool = pool;
          }
        }
      }
      double sigmaBean = (double) b / beanTotal;
      double sigmaTrue = (double) t / certified.total();
      if (sigmaBean >= sigmaTrue || sigmaTrue == 0.0) {
        continue;
      }
      sigmaBelowCount++;
      // P(this pool wins a given slot) × P(bean rejects | it won): the first factor is the pool's
      // share of blocks, the second the fraction of its winning leaderValues bean's smaller
      // threshold excludes. Their product is this pool's contribution to the per-block rate.
      double winTrue = 1.0 - Math.pow(1.0 - F, sigmaTrue);
      double winBean = 1.0 - Math.pow(1.0 - F, sigmaBean);
      rejectRate += sigmaTrue * (1.0 - winBean / winTrue);
      double shortfall = (sigmaTrue - sigmaBean) / sigmaTrue;
      if (shortfall > worstShortfall) {
        worstShortfall = shortfall;
        worstShortfallPool = pool;
      }
      shortfalls.add(
          String.format(
              "%s: bean σ=%.12f (%d/%d) vs certified σ=%.12f (%d/%d) — %.4f%% low",
              pool, sigmaBean, b, beanTotal, sigmaTrue, t, certified.total(), 100.0 * shortfall));
    }
    shortfalls.sort(String::compareTo);
    deltaIndex.sort((x, y) -> Long.compare(y[0], x[0]));
    List<String> topDeltas = new ArrayList<>();
    for (long[] row : deltaIndex.subList(0, Math.min(20, deltaIndex.size()))) {
      topDeltas.add(
          String.format(
              "%s: bean=%d certified=%d Δ=%+d (%+.4f%% of that pool, %.2f%% of Δtotal)",
              deltaPools.get((int) row[1]),
              row[2],
              row[3],
              row[4],
              row[3] == 0 ? Double.NaN : 100.0 * row[4] / row[3],
              100.0 * row[4] / Math.max(1L, beanTotal - certified.total())));
    }
    return new Comparison(
        differing,
        absDelta,
        positive,
        positiveCount,
        negative,
        negativeCount,
        worstOver,
        worstOverPool,
        worstUnder,
        worstUnderPool,
        sigmaBelowCount,
        worstShortfall,
        worstShortfallPool,
        rejectRate,
        List.copyOf(shortfalls.subList(0, Math.min(10, shortfalls.size()))),
        List.copyOf(topDeltas));
  }

  private static Set<String> union(Set<String> a, Set<String> b) {
    Set<String> all = new HashSet<>(a);
    all.addAll(b);
    return all;
  }

  private static long total(Map<String, Long> byPool) {
    return byPool.values().stream().mapToLong(Long::longValue).sum();
  }

  // --- the certified oracle ---------------------------------------------------------------------

  /** One Mithril {@code CardanoStakeDistribution} artifact, keyed by pool-id hex. */
  private record Certified(
      long artifactEpoch,
      String hash,
      String certificateHash,
      Map<String, Long> byPool,
      long total) {}

  /**
   * Read {@code mithril-csd/epoch-<E>.json}. The artifact keys pools by their CIP-0005 bech32
   * {@code pool1…} id; {@link PoolIdBech32#toPoolIdHex} (checksum-verified) joins them to the
   * 28-byte key hash bean keys by. A key that does not decode is a hard failure, never a silent
   * drop — a silently dropped pool would understate the certified total and flatter bean.
   */
  private static Certified certified(Path dir, long artifactEpoch) throws IOException {
    Path file = dir.resolve("mithril-csd").resolve("epoch-" + artifactEpoch + ".json");
    if (!Files.isRegularFile(file)) {
      return null;
    }
    Object parsed = DiagnosticsJson.parse(Files.readString(file));
    if (!(parsed instanceof Map<?, ?> root)) {
      throw new IllegalStateException("not a JSON object: " + file);
    }
    long epoch = ((Number) root.get("epoch")).longValue();
    if (epoch != artifactEpoch) {
      throw new IllegalStateException(
          "artifact " + file + " declares epoch " + epoch + ", expected " + artifactEpoch);
    }
    if (!(root.get("stake_distribution") instanceof Map<?, ?> sd) || sd.isEmpty()) {
      throw new IllegalStateException("artifact " + file + " carries no stake_distribution");
    }
    Map<String, Long> byPool = new HashMap<>();
    long sum = 0;
    for (Map.Entry<?, ?> e : sd.entrySet()) {
      String bech32 = (String) e.getKey();
      String hex =
          PoolIdBech32.toPoolIdHex(bech32)
              .orElseThrow(
                  () -> new IllegalStateException("undecodable pool id " + bech32 + " in " + file));
      long stake = ((Number) e.getValue()).longValue();
      if (byPool.put(hex, stake) != null) {
        throw new IllegalStateException("duplicate pool " + hex + " in " + file);
      }
      sum += stake;
    }
    return new Certified(
        epoch, (String) root.get("hash"), (String) root.get("certificate_hash"), byPool, sum);
  }

  // --- the evidence directory -------------------------------------------------------------------

  private static Path evidenceDir() {
    String dir = System.getProperty("bean.evidence.dir");
    return dir == null || dir.isBlank() ? null : Path.of(dir);
  }

  /**
   * The bootstrap Mithril ledger state — {@code boot-<slot>/state} (the snapshot the live node
   * actually seeded from) if present, else a flat {@code mithril-state-*} file.
   */
  private static byte[] bootstrapState(Path dir) throws IOException {
    try (var entries = Files.list(dir)) {
      Path boot =
          entries
              .filter(p -> p.getFileName().toString().startsWith("boot-"))
              .map(p -> p.resolve("state"))
              .filter(Files::isRegularFile)
              .sorted()
              .findFirst()
              .orElse(null);
      if (boot != null) {
        return Files.readAllBytes(boot);
      }
    }
    try (var entries = Files.list(dir)) {
      Path flat =
          entries
              .filter(p -> p.getFileName().toString().startsWith("mithril-state"))
              .filter(Files::isRegularFile)
              .findFirst()
              .orElse(null);
      return flat == null ? null : Files.readAllBytes(flat);
    }
  }
}
