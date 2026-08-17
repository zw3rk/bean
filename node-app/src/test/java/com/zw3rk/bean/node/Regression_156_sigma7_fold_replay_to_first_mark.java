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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.diagnostics.internal.json.DiagnosticsJson;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.IncrementalStake;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.StakeSnapshots;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.mithril.PoolIdBech32;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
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
import java.util.OptionalLong;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * σ-7, <b>task&nbsp;#33 §8 row 1</b>: <em>which fold path</em> inflates {@code ssTotalActiveStake}?
 *
 * <p>{@code lode/research/consensus/sigma7-certified-measurement.md} settles the seed-vs-fold
 * question (§5: the bootstrap seed reproduces cardano-node's own {@code IncrementalStake}
 * bit-exactly) and names the <em>mechanism</em> by which a duplicate produce becomes permanent
 * (§11.1: {@code IncrementalStake.produce} merges into {@code byCredential} but {@code put}s into
 * {@code index}, while {@code consume} is driven by {@code index.remove} — so a second produce of
 * the same ref adds twice and gives back once). What it does <b>not</b> settle is what triggers
 * that on the live path. §9 localises the search: node-1's <em>first</em> self-frozen mark — the one
 * frozen at the boundary into epoch 644, only 6588 slots (~330 blocks) after the proven-exact seed
 * at slot 192&nbsp;838&nbsp;212 — is already {@code +30 528 106 240 399} ({@code +0.143 %}) above
 * the certified value. So the trigger, if it is in the block fold at all, is inside those ~330
 * blocks.
 *
 * <p><b>This is that replay, offline.</b> Seed through the production factory ({@code
 * FullNodeMain.buildLedgerStateTracker} → {@code SnapshotLedgerStateFactory.build}), fold node-1's
 * own settled blocks out of a read-only copy of its {@link ImmutableDb} through the production
 * {@link LedgerStateTracker#applyBlock} (valid txs <em>and</em> phase-2-invalid collateral, the
 * whole #159 path), cross the boundary so {@code freezeLiveSnapshot} fires, and compare the mark
 * bean froze against the Mithril-certified {@code CardanoStakeDistribution} for the same instant.
 *
 * <p><b>Controls first — a harness bug produces a confidently wrong attribution.</b>
 *
 * <ol>
 *   <li><b>The seed control.</b> Before a single block folds, this harness's seeded incremental
 *       stake must equal the snapshot's own {@code utxosStakeDistr} exactly — the §5 identity,
 *       re-asserted here so a difference downstream cannot be a differently-seeded harness.
 *   <li><b>The zero-block control.</b> The would-freeze totals are computed from the pure seed
 *       (no block folded) and compared against the same certified artifact. That number is the
 *       error the fold <em>inherits</em>; the error the fold <em>adds</em> is the difference
 *       between it and the post-fold Δ. Attributing the whole Δ to the fold without this control
 *       is exactly the extrapolation the prior RCA was retracted for.
 * </ol>
 *
 * <p><b>The per-block instrument.</b> §11.1's mechanism has a local, oracle-free signature: a
 * {@code produce} onto an {@code outRef} the index already holds. Every block's produced refs are
 * checked against the live index <em>before</em> the block is applied, so a duplicate names its
 * block, transaction and coin directly — no bisect needed if it fires. Alongside it the total UTxO
 * stake over all credentials and the indexed-output count are sampled per block, so a discrete jump
 * with no duplicate produce is equally visible (and equally attributable to one block).
 *
 * <p><b>Evidence, never committed</b> — raw chain evidence stays outside the repository. {@code
 * -Dbean.evidence.dir=<dir>} holding
 * {@code boot-<slot>/{state,tables}}, {@code immutable/} (a read-only copy of node-1's own settled
 * chain store) and {@code mithril-csd/epoch-<E>.json}. Self-skips without them.
 *
 * <pre>{@code
 * nix develop -c gradle :node-app:sigma7Measurement -Dbean.evidence.dir=$HOME/bean-156-evidence
 * }</pre>
 */
final class Regression_156_sigma7_fold_replay_to_first_mark {

  private static final HexFormat HEX = HexFormat.of();
  private static final int MAINNET_NETWORK_ID = 1;
  private static final long MAINNET_MAGIC = 764_824_073L;
  private static final String MAINNET = "mainnet";

  /** Bound on the read-only immutable open — node-1's evidence copy holds far fewer. */
  private static final long MAX_BLOCKS = 5_000_000L;

  /** How far past the boundary to keep folding, so the freeze is unambiguously behind us. */
  private static final int BLOCKS_PAST_BOUNDARY = 3;

  /**
   * The relative-Δ bound this gate holds the fold to. σ-7 is {@code 1.4e-3} at this mark on node-1
   * (§9's {@code +0.143 %}); the clean forward fold measured here is {@code 1.3e-9}. {@code 1e-6}
   * sits three orders above the measured residual (§8's open reward-half item) and three below
   * σ-7 — so this fails on a returning fold defect of σ-7's class and not on the residual.
   */
  private static final double SIGMA7_SCALE = 1e-6;

  // -----------------------------------------------------------------------------------------
  // 0. Probe — does the evidence copy actually span the seed and the boundary?
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName("σ-7 replay probe: which seeds the immutable evidence can be folded gap-free from")
  void immutableEvidenceSpansTheSeedAndTheFirstBoundary() throws IOException {
    Path dir = evidenceDir();
    Assumptions.assumeTrue(dir != null, "no -Dbean.evidence.dir");
    Path immutable = dir.resolve("immutable");
    Assumptions.assumeTrue(Files.isDirectory(immutable), "no <evidence-dir>/immutable");
    List<Seed> seeds = seeds(dir);
    Assumptions.assumeTrue(!seeds.isEmpty(), "no snapshot (state+tables) pair in the evidence dir");

    EpochSchedule epochs = EpochSchedule.forNetwork(MAINNET);
    try (ImmutableDb db = ImmutableDb.openReadOnly(immutable, MAX_BLOCKS)) {
      OptionalLong first = db.firstSlot();
      OptionalLong tip = db.tipSlot();
      assertTrue(first.isPresent() && tip.isPresent(), "the evidence store must be non-empty");
      System.out.printf(
          "[replay-probe] immutable: blocks=%d firstSlot=%d tipSlot=%d%n",
          db.size(), first.getAsLong(), tip.getAsLong());
      long firstStored = first.getAsLong();
      ImmutableDb.StoredBlock oldest = db.next(null).orElseThrow();
      byte[] oldestPrev = BlockView.decode(oldest.body()).header().prevHash();
      long chosen = -1;
      for (Seed seed : seeds) {
        long boundary = epochs.firstSlotOf(epochs.epochOf(seed.slot()) + 1);
        // Contiguity is proven by the chain, not by arithmetic: the oldest stored block is the
        // snapshot point's DIRECT successor iff its prev_hash is the snapshot's own chain-point
        // hash. Any other seed leaves blocks that exist on chain but not in this copy, and a
        // skipped block loses its consumes as well as its produces.
        boolean linked =
            java.util.Arrays.equals(
                oldestPrev, SnapshotLoader.loadChainPoint(Files.readAllBytes(seed.state())).hash());
        System.out.printf(
            "[replay-probe] seed %d (epoch %d, %s): boundary into epoch %d at slot %d;"
                + " oldest stored block %d is its direct successor: %s%n",
            seed.slot(),
            epochs.epochOf(seed.slot()),
            seed.state().getFileName(),
            epochs.epochOf(seed.slot()) + 1,
            boundary,
            firstStored,
            linked ? "YES — GAP-FREE" : "no");
        if (linked && tip.getAsLong() > boundary) {
          chosen = seed.slot();
        }
      }
      assertTrue(
          chosen >= 0,
          "no snapshot in the evidence dir is the parent of this immutable copy's oldest block"
              + " (slot " + firstStored + ") — the replay would skip real chain blocks and"
              + " fabricate its own drift");
    }
  }

  // -----------------------------------------------------------------------------------------
  // 1. The replay.
  // -----------------------------------------------------------------------------------------

  @Test
  @Timeout(5400)
  @DisplayName("σ-7 fold replay: the first self-frozen mark must equal the certified distribution")
  void replayFromTheProvenSeedReproducesTheCertifiedFirstMark(@TempDir Path tmp) throws Exception {
    Path dir = evidenceDir();
    Assumptions.assumeTrue(dir != null, "no -Dbean.evidence.dir");
    Path immutable = dir.resolve("immutable");
    Assumptions.assumeTrue(Files.isDirectory(immutable), "no <evidence-dir>/immutable");
    long firstStored;
    byte[] oldestPrevHash;
    try (ImmutableDb probe = ImmutableDb.openReadOnly(immutable, MAX_BLOCKS)) {
      OptionalLong f = probe.firstSlot();
      Assumptions.assumeTrue(f.isPresent(), "the immutable evidence copy is empty");
      firstStored = f.getAsLong();
      oldestPrevHash = BlockView.decode(probe.next(null).orElseThrow().body()).header().prevHash();
    }
    // Pick the seed this immutable copy can be folded from WITHOUT skipping a real chain block:
    // the one whose chain-point hash is the oldest stored block's prev_hash, i.e. its parent.
    // -Dbean.sigma7.seed=<slot> forces a specific one (to demonstrate what a gapped replay does).
    Seed seed = chooseSeed(seeds(dir), oldestPrevHash);
    Assumptions.assumeTrue(
        seed != null,
        "no snapshot in the evidence dir is the parent of this immutable copy's oldest block"
            + " (slot " + firstStored + ") — a gapped replay would fabricate its own drift");

    byte[] state = Files.readAllBytes(seed.state());
    Path tables = seed.tables();
    LedgerPoint basePoint = SnapshotLoader.loadChainPoint(state);
    long seedSlot = basePoint.slot();
    long seedEpoch = SnapshotLoader.loadEpoch(state);
    System.out.printf(
        "[replay] seeding from %s (slot %d); the immutable copy's oldest block is slot %d ⇒"
            + " unavailable-block window = %d slot(s)%n",
        seed.state().getFileName(), seedSlot, firstStored, Math.max(0, firstStored - seedSlot));
    EpochSchedule epochs = EpochSchedule.forNetwork(MAINNET);
    long nextEpoch = seedEpoch + 1;
    long boundary = epochs.firstSlotOf(nextEpoch);
    // The mark frozen at the boundary into `nextEpoch` is nesPd(nextEpoch + 1) — certified artifact
    // epoch (nextEpoch + 1) − 2 (the E ↦ E+2 rotation law, pinned by the sibling oracle test).
    long governed = nextEpoch + 1;
    Certified certified = certified(dir, governed - 2);
    Assumptions.assumeTrue(certified != null, "no mithril-csd/epoch-" + (governed - 2) + ".json");
    System.out.printf(
        "[replay] seed slot %d (epoch %d) → boundary into epoch %d at slot %d; the mark frozen"
            + " there governs σ(%d) and is certified by CSD(%d) (total=%d, pools=%d)%n",
        seedSlot, seedEpoch, nextEpoch, boundary, governed, governed - 2,
        certified.total(), certified.byPool().size());

    try (LsmUtxoStore overlay =
        LsmUtxoStore.create(tmp.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm utxo = new SnapshotUtxoLsm(tables, MAINNET_NETWORK_ID, null, overlay);
      // The production seed — the same call FullNodeMain makes (snapshots, pots, rewards, pool
      // params, delegations, gov deposits, then forEachLiveOutput → seedUtxo).
      LedgerStateTracker tracker =
          FullNodeMain.buildLedgerStateTracker(
              state, utxo, MAINNET, MAINNET_MAGIC, Optional.empty(), null);
      assertTrue(tracker != null, "the production factory must seed a tracker from this snapshot");
      LedgerState ls = tracker.ledgerState();

      // ---- CONTROL 1: the harness seeds exactly what §5 proved exact. -------------------------
      Map<Credential, Long> upstream = SnapshotLoader.loadIncrementalStakeCredMap(state);
      Map<Credential, Long> seeded = ls.incrementalStakeByCredential();
      long seedDiff = 0;
      long seedDivergences = 0;
      for (Map.Entry<Credential, Long> e : upstream.entrySet()) {
        long a = seeded.getOrDefault(e.getKey(), 0L);
        long b = e.getValue() == null ? 0L : e.getValue();
        if (a != b) {
          seedDivergences++;
          seedDiff += a - b;
        }
      }
      for (Map.Entry<Credential, Long> e : seeded.entrySet()) {
        if (!upstream.containsKey(e.getKey()) && e.getValue() != 0L) {
          seedDivergences++;
          seedDiff += e.getValue();
        }
      }
      System.out.printf(
          "[replay control-1] seeded credentials=%d (snapshot %d), divergences=%d netΔ=%+d%n",
          seeded.size(), upstream.size(), seedDivergences, seedDiff);
      assertEquals(
          0L,
          seedDivergences,
          "the replay harness does NOT reproduce the proven-exact seed (§5) — every number below"
              + " would be a harness artefact, not bean's fold");
      upstream = null; // release ~2.5M entries before the fold

      // ---- CONTROL 2: what the freeze would carry with ZERO blocks folded. ---------------------
      Halves zero = zeroBlockControl(state, ls, certified, governed);

      // ---- The fold. ---------------------------------------------------------------------------
      List<String> duplicateProduces = new ArrayList<>();
      List<long[]> perBlock = new ArrayList<>(); // slot, blockNo, txs, Σutxo(all), indexSize, dups
      long applied = 0;
      long pastBoundary = -1;
      try (ImmutableDb db = ImmutableDb.openReadOnly(immutable, MAX_BLOCKS)) {
        Optional<ImmutableDb.StoredBlock> cursor = db.next(null);
        while (cursor.isPresent()) {
          ImmutableDb.StoredBlock b = cursor.get();
          long nextNo = b.blockNo() + 1;
          if (b.slotNo() > seedSlot && (pastBoundary < 0 || pastBoundary < BLOCKS_PAST_BOUNDARY)) {
            BlockView view = BlockView.decode(b.body());
            if (view.isParsed()) {
              ConwayBlockBody body = ConwayShapedBody.of(view);
              // §11.1's oracle-free signature, checked BEFORE the block mutates anything: a produce
              // onto an outRef the live index already holds.
              int dups = 0;
              Map<Transaction.Input, IncrementalStake.StakeRef> index = ls.incrementalStakeIndex();
              for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
                Transaction tx = bt.tx();
                if (tx == null) {
                  continue;
                }
                for (Transaction.Input ref : producedRefs(bt)) {
                  IncrementalStake.StakeRef held = index.get(ref);
                  if (held != null) {
                    dups++;
                    duplicateProduces.add(
                        String.format(
                            "slot %d block %d tx %s#%d already indexed: cred=%s coin=%d",
                            b.slotNo(),
                            b.blockNo(),
                            HEX.formatHex(ref.txId()),
                            ref.index(),
                            HEX.formatHex(held.credential().hash()),
                            held.coin()));
                  }
                }
              }
              tracker.applyBlock(new LedgerPoint(b.slotNo(), b.hash()), b.body());
              applied++;
              perBlock.add(
                  new long[] {
                    b.slotNo(),
                    b.blockNo(),
                    body.transactions().size(),
                    sum(ls.incrementalStakeByCredential()),
                    ls.incrementalStakeIndex().size(),
                    dups
                  });
              if (b.slotNo() >= boundary) {
                pastBoundary = pastBoundary < 0 ? 1 : pastBoundary + 1;
              }
            }
          }
          if (pastBoundary >= BLOCKS_PAST_BOUNDARY) {
            break;
          }
          cursor = db.atNumber(nextNo);
        }
      }
      System.out.printf(
          "[replay] folded %d block(s) over (%d, %d]; tracker at epoch %d; duplicate produces=%d%n",
          applied,
          seedSlot,
          perBlock.isEmpty() ? seedSlot : perBlock.get(perBlock.size() - 1)[0],
          tracker.currentEpoch(),
          duplicateProduces.size());
      Assumptions.assumeTrue(applied > 0, "no block above the seed slot was folded");
      Assumptions.assumeTrue(
          tracker.currentEpoch() == nextEpoch,
          "the fold did not cross into epoch " + nextEpoch + " (at " + tracker.currentEpoch() + ")");

      // The per-block series: total UTxO stake over ALL credentials, and the indexed-output count.
      // A discrete jump here names one block even when no duplicate produce fired, so the largest
      // single-block move is reported whether or not it is anomalous.
      System.out.printf(
          "[replay] seed: Σutxo(all credentials)=%d indexed outputs=%d%n",
          zero.utxoAll(), zero.indexed());
      long priorSum = zero.utxoAll();
      long worstJump = 0;
      long worstJumpSlot = -1;
      for (long[] row : perBlock) {
        long delta = row[3] - priorSum;
        if (Math.abs(delta) > Math.abs(worstJump)) {
          worstJump = delta;
          worstJumpSlot = row[0];
        }
        priorSum = row[3];
      }
      long[] last = perBlock.get(perBlock.size() - 1);
      System.out.printf(
          "[replay] after the fold: Σutxo(all credentials)=%d (%+d over the window) indexed"
              + " outputs=%d (%+d); largest single-block move %+d at slot %d%n",
          last[3],
          last[3] - zero.utxoAll(),
          last[4],
          last[4] - zero.indexed(),
          worstJump,
          worstJumpSlot);
      duplicateProduces.stream().limit(40).forEach(l -> System.out.println("[replay] DUP " + l));

      // ---- The measurement. --------------------------------------------------------------------
      StakeSnapshots snaps = ls.stakeSnapshots().orElseThrow();
      StakeSnapshot mark = snaps.mark();
      Map<String, Long> beanByPool = mark.stakeByPool();
      long beanTotal = beanByPool.values().stream().mapToLong(Long::longValue).sum();
      System.out.printf(
          "[replay] mark frozen at the boundary into epoch %d (tracker currentEpoch=%d):"
              + " pools=%d creds=%d total=%d | certified CSD(%d) pools=%d total=%d"
              + " | Δ=%+d (%+.4f%%)%n",
          nextEpoch,
          snaps.currentEpoch(),
          beanByPool.size(),
          mark.stake().size(),
          beanTotal,
          governed - 2,
          certified.byPool().size(),
          certified.total(),
          beanTotal - certified.total(),
          100.0 * (beanTotal - certified.total()) / certified.total());
      System.out.printf(
          "[replay] Δ attribution: ZERO-block Δ=%+d, post-fold Δ=%+d ⇒ the %d folded block(s)"
              + " contributed %+d%n",
          zero.total() - certified.total(),
          beanTotal - certified.total(),
          applied,
          (beanTotal - certified.total()) - (zero.total() - certified.total()));

      // H2 (§8/§11.2): delegated-but-not-registered credentials inside the mark bean just froze.
      long unregistered = 0;
      long unregisteredStake = 0;
      for (Map.Entry<Credential, byte[]> d : mark.delegations().entrySet()) {
        if (!ls.isRegistered(d.getKey())) {
          unregistered++;
          unregisteredStake += mark.stake().getOrDefault(d.getKey(), 0L);
        }
      }
      System.out.printf(
          "[replay] H2: %d of %d frozen credentials are delegated but NOT in registeredStake,"
              + " carrying %d lovelace (%.2f%% of Δ)%n",
          unregistered,
          mark.stake().size(),
          unregisteredStake,
          beanTotal == certified.total()
              ? 0.0
              : 100.0 * unregisteredStake / (beanTotal - certified.total()));

      // The per-pool difference, largest first — the join key onto §4's seven pools.
      List<String> deltas = new ArrayList<>();
      Set<String> pools = new HashSet<>(beanByPool.keySet());
      pools.addAll(certified.byPool().keySet());
      long absSum = 0;
      long differing = 0;
      for (String pool : pools) {
        long bn = beanByPool.getOrDefault(pool, 0L);
        long ce = certified.byPool().getOrDefault(pool, 0L);
        if (bn != ce) {
          differing++;
          absSum += Math.abs(bn - ce);
          deltas.add(String.format("%019d|%s: bean=%d certified=%d Δ=%+d",
              Math.abs(bn - ce), pool, bn, ce, bn - ce));
        }
      }
      deltas.sort((x, y) -> y.compareTo(x));
      System.out.printf(
          "[replay] per pool: %d of %d differ, Σ|Δ|=%d%n", differing, pools.size(), absSum);
      deltas.stream()
          .limit(15)
          .forEach(l -> System.out.println("[replay]   " + l.substring(l.indexOf('|') + 1)));

      assertEquals(
          0,
          duplicateProduces.size(),
          "the fold produced an outRef the incremental-stake index already held — §11.1's"
              + " non-idempotent produce, which leaves +coin permanently:\n"
              + String.join(
                  "\n", duplicateProduces.subList(0, Math.min(20, duplicateProduces.size()))));
      assertEquals(
          0L,
          unregistered,
          "the freeze carried delegated-but-unregistered credentials (§8/§11.2's H2), which"
              + " cardano-ledger drops before freezing: "
              + unregisteredStake
              + " lovelace over "
              + unregistered
              + " credential(s)");
      // The gate. σ-7 is +0.143 % at this very mark on node-1 (§9); a clean forward fold over a
      // proven-exact seed is measured here at +1.3e-9. SIGMA7_SCALE sits three orders of magnitude
      // above the measured residual and three below σ-7, so this goes RED if a fold-side defect of
      // σ-7's class ever reappears, without being red for the residual that is already open (§8).
      double relative = Math.abs(beanTotal - certified.total()) / (double) certified.total();
      assertTrue(
          relative < SIGMA7_SCALE,
          "the mark bean froze at the boundary into epoch "
              + nextEpoch
              + " is "
              + (beanTotal - certified.total())
              + " lovelace ("
              + relative
              + " relative) from the certified distribution cardano-node froze at the same instant"
              + " — σ-7's class of fold defect is back (zero-block Δ was "
              + (zero.total() - certified.total())
              + ", the "
              + applied
              + " folded blocks contributed "
              + ((beanTotal - certified.total()) - (zero.total() - certified.total()))
              + ")");
    }
  }

  // --- the freeze, recomputed from the live maps -------------------------------------------------

  /** The two halves {@code freezeLiveSnapshot} sums, plus two whole-state totals for the series. */
  private record Halves(long utxo, long reward, long utxoAll, long indexed) {
    long total() {
      return utxo + reward;
    }
  }

  /**
   * What {@code freezeLiveSnapshot} would carry with <b>zero</b> blocks folded — the error the fold
   * inherits from the seed, as opposed to the error it adds. The delegation + reward maps come from
   * the SAME loader call the production seed uses ({@code SnapshotLedgerStateFactory}: {@code
   * loadAccounts} → {@code seedRewards} / {@code seedDelegations}), so this is exactly what the
   * freeze would iterate — and cheaper than the multi-gigabyte defensive copy {@code
   * LedgerState.snapshot()} would make of the whole mark/set/go triple. Scoped to a method so the
   * two 1.3M-entry maps are unreachable again before the fold allocates.
   */
  private static Halves zeroBlockControl(
      byte[] state, LedgerState ls, Certified certified, long governed) {
    final Map<Credential, byte[]> delegations = new HashMap<>();
    final Map<Credential, Long> rewards = new HashMap<>();
    SnapshotLoader.loadAccounts(state)
        .forEach(
            (cred, account) -> {
              rewards.put(cred, account.rewards());
              if (account.poolDelegation() != null) {
                delegations.put(cred, account.poolDelegation());
              }
            });
    assertEquals(
        delegations.size(),
        ls.delegationCount(),
        "the harness's zero-block delegation set must be the one the seeded state carries");
    Halves zero = freezeHalves(delegations, rewards, ls);
    System.out.printf(
        "[replay control-2] ZERO blocks folded: delegations=%d Σutxo=%d Σreward=%d total=%d"
            + " | certified CSD(%d) total=%d | Δ=%+d (%+.4f%%)%n",
        delegations.size(),
        zero.utxo(),
        zero.reward(),
        zero.total(),
        governed - 2,
        certified.total(),
        zero.total() - certified.total(),
        100.0 * (zero.total() - certified.total()) / certified.total());
    Map<String, Long> zeroByPool = byPool(delegations, rewards, ls);
    System.out.printf(
        "[replay control-2] ZERO blocks per pool: %d pools, %d differ from certified, Σ|Δ|=%d%n",
        zeroByPool.size(), countDiffering(zeroByPool, certified), absDelta(zeroByPool, certified));
    long unregistered = 0;
    long unregisteredStake = 0;
    for (Credential c : delegations.keySet()) {
      if (!ls.isRegistered(c)) {
        unregistered++;
        unregisteredStake += ls.utxoStakeOf(c) + rewards.getOrDefault(c, 0L);
      }
    }
    System.out.printf(
        "[replay control-2] ZERO blocks H2: delegated-but-not-registered=%d carrying %d lovelace%n",
        unregistered, unregisteredStake);
    return zero;
  }

  /**
   * Exactly what {@link LedgerState} freezes — Σ over the live delegation map of (UTxO stake +
   * reward balance) — computed from the same maps the freeze reads, without mutating the state.
   */
  private static Halves freezeHalves(
      Map<Credential, byte[]> delegations, Map<Credential, Long> rewards, LedgerState ls) {
    long utxo = 0;
    long reward = 0;
    for (Credential c : delegations.keySet()) {
      utxo += ls.utxoStakeOf(c);
      reward += rewards.getOrDefault(c, 0L);
    }
    return new Halves(
        utxo, reward, sum(ls.incrementalStakeByCredential()), ls.incrementalStakeIndex().size());
  }

  private static Map<String, Long> byPool(
      Map<Credential, byte[]> delegations, Map<Credential, Long> rewards, LedgerState ls) {
    Map<String, Long> out = new HashMap<>();
    for (Map.Entry<Credential, byte[]> d : delegations.entrySet()) {
      out.merge(
          HEX.formatHex(d.getValue()),
          ls.utxoStakeOf(d.getKey()) + rewards.getOrDefault(d.getKey(), 0L),
          Long::sum);
    }
    return out;
  }

  /**
   * The output refs one block transaction adds to the UTxO — the regular outputs for a valid
   * transaction, and (Babbage rule) the collateral-return at index {@code #outputs} for a
   * phase-2-invalid one. Mirrors {@code LedgerState.applyTransaction} /
   * {@code applyInvalidTransactionCollateral}, so the duplicate check sees exactly the refs the
   * fold will produce.
   */
  private static List<Transaction.Input> producedRefs(ConwayBlockBody.BlockTransaction bt) {
    Transaction tx = bt.tx();
    List<Transaction.Input> refs = new ArrayList<>();
    if (bt.valid()) {
      for (int i = 0; i < tx.outputs().size(); i++) {
        refs.add(new Transaction.Input(tx.txId(), i));
      }
      return refs;
    }
    Transaction.Collateral col = tx.collateral();
    if (col != null && !col.isEmpty() && col.returnOutput() != null) {
      refs.add(new Transaction.Input(tx.txId(), tx.outputs().size()));
    }
    return refs;
  }

  private static long sum(Map<Credential, Long> values) {
    long total = 0;
    for (Long v : values.values()) {
      total += v == null ? 0L : v;
    }
    return total;
  }

  private static long countDiffering(Map<String, Long> bean, Certified certified) {
    Set<String> pools = new HashSet<>(bean.keySet());
    pools.addAll(certified.byPool().keySet());
    long n = 0;
    for (String p : pools) {
      if (!bean.getOrDefault(p, 0L).equals(certified.byPool().getOrDefault(p, 0L))) {
        n++;
      }
    }
    return n;
  }

  private static long absDelta(Map<String, Long> bean, Certified certified) {
    Set<String> pools = new HashSet<>(bean.keySet());
    pools.addAll(certified.byPool().keySet());
    long total = 0;
    for (String p : pools) {
      total += Math.abs(bean.getOrDefault(p, 0L) - certified.byPool().getOrDefault(p, 0L));
    }
    return total;
  }

  // --- the certified oracle (same reader as the sibling measurement) -----------------------------

  private record Certified(long artifactEpoch, Map<String, Long> byPool, long total) {}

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
    return new Certified(epoch, byPool, sum);
  }

  // --- the evidence directory --------------------------------------------------------------------

  private static Path evidenceDir() {
    String dir = System.getProperty("bean.evidence.dir");
    return dir == null || dir.isBlank() ? null : Path.of(dir);
  }

  /** One Mithril snapshot on disk: the chain slot it is anchored at, and its two files. */
  private record Seed(long slot, Path state, Path tables) {}

  /**
   * Every snapshot pair the evidence dir carries, in both layouts the collection has used: a
   * {@code boot-<slot>/{state,tables}} directory (a copy of the node's own {@code db/ledger/<slot>})
   * and the flat {@code mithril-{state,tables}-<slot>} pair. The slot is read from the state's own
   * chain point, never from the file name.
   */
  private static List<Seed> seeds(Path dir) throws IOException {
    Map<Long, Seed> found = new TreeMap<>();
    try (var entries = Files.list(dir)) {
      for (Path p : entries.sorted().toList()) {
        String name = p.getFileName().toString();
        Path state = null;
        Path tables = null;
        if (Files.isDirectory(p)
            && name.startsWith("boot-")
            && Files.isRegularFile(p.resolve("state"))
            && Files.isRegularFile(p.resolve("tables"))) {
          state = p.resolve("state");
          tables = p.resolve("tables");
        } else if (Files.isRegularFile(p) && name.startsWith("mithril-state-")) {
          Path t = dir.resolve("mithril-tables-" + name.substring("mithril-state-".length()));
          if (Files.isRegularFile(t)) {
            state = p;
            tables = t;
          }
        }
        if (state == null) {
          continue;
        }
        long slot = SnapshotLoader.loadChainPoint(Files.readAllBytes(state)).slot();
        found.put(slot, new Seed(slot, state, tables));
      }
    }
    return List.copyOf(found.values());
  }

  /**
   * The seed to fold from: {@code -Dbean.sigma7.seed=<slot>} when set, else the snapshot whose own
   * chain-point hash is {@code oldestPrevHash} — the parent of the store's oldest retained block,
   * and the only choice for which every block between the seed and the boundary is present in this
   * copy. Folding from a lower snapshot silently skips real chain blocks, and a skipped block loses
   * its consumes as well as its produces, so any σ difference it yields is the harness's.
   */
  private static Seed chooseSeed(List<Seed> seeds, byte[] oldestPrevHash) throws IOException {
    String forced = System.getProperty("bean.sigma7.seed", "");
    if (!forced.isBlank()) {
      long want = Long.parseLong(forced.trim());
      return seeds.stream().filter(s -> s.slot() == want).findFirst().orElse(null);
    }
    for (Seed s : seeds) {
      byte[] hash = SnapshotLoader.loadChainPoint(Files.readAllBytes(s.state())).hash();
      if (java.util.Arrays.equals(hash, oldestPrevHash)) {
        return s;
      }
    }
    return null;
  }
}
