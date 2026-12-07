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
package com.zw3rk.bean.diagnostics.checkpoint;

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The reusable core of the #157 <b>offline real-ImmutableDb VERIFY soak</b> — the load-bearing
 * σ+gov gate for the VERIFY→TRUST flip that the live verify-and-flag path does <em>not</em>
 * exercise. It generalises {@code Synthetic157VerifySoakTest} (a hand-built 6-block chain crossing
 * 3 boundaries) to a <b>real settled chain</b> of arbitrary length crossing every real epoch
 * boundary, replaying it through the <b>production</b> fold ({@link LedgerStateTracker} σ + {@link
 * GovernanceTracker} gov + the off-heap {@link LiveUtxo} overlay) and, at every settled epoch
 * boundary, asserting:
 *
 * <ol>
 *   <li><b>re-derivation gate</b> (the reason this soak exists) — write the fresh fold's σ+gov at
 *       the boundary through the real {@link LedgerCheckpointStore}, load + {@link
 *       LedgerCheckpointResume#validate four-predicate validate} it, then <em>restore</em> σ from
 *       the blob and <b>re-derive the incremental UTxO stake from the overlay-at-the-boundary</b>
 *       ({@code forEachLiveOutput → seedUtxo}, wired by the caller's {@link
 *       RestoredTrackersFactory}) — exactly the path a TRUST boot takes, which live VERIFY skips.
 *       Assert the restored σ+gov re-encode <b>byte-exact</b> vs the fresh fold at that point;
 *   <li><b>tail-fold gate</b> — the restored trackers keep folding {@code (boundary, tip]} forward
 *       in lockstep with the fresh fold; at every later boundary and at the tip their σ+gov stay
 *       byte-exact (a bounded number of these "shadows" run concurrently, {@link
 *       Config#shadowMax}).
 * </ol>
 *
 * <p>A restore whose re-derivation drifts the frozen mark (the #149 σ-desync wedge) surfaces here
 * as a loud DIVERGENCE with a field-level diff, at disk speed, over far more boundaries than any
 * live run — a CI-able artifact rather than a one-off operational result, which is the whole point
 * of synthesizing a soak offline instead of quoting a wall-clock run.
 *
 * <p><b>Why the overlay is reused (not rebuilt per boundary).</b> The fresh fold's overlay is
 * <em>at</em> the boundary point exactly when the boundary settles, so the re-derivation scans it
 * in place — O(overlay) per checked boundary, not an O(chain) overlay rebuild. After the restore
 * the shadow σ folds forward purely from tx bodies (the σ fold is self-contained; the overlay only
 * ever seeds the one-time incremental-stake re-derivation), so the fresh fold advancing the overlay
 * past the boundary never perturbs a live shadow.
 *
 * <p>Pure and unit-testable: everything is public API plus the injected {@link
 * RestoredTrackersFactory}, so {@code LedgerCheckpointSoakEngineTest} drives it against a small
 * in-memory {@link ChainDb}; {@code LedgerCheckpointRealDbSoak} wires the real ImmutableDb + a
 * Mithril-snapshot-seeded fold + the production restore factory.
 */
public final class LedgerCheckpointSoakEngine {

  private LedgerCheckpointSoakEngine() {}

  /** Progress cadence for the fold (a preprod residue is ~10^4–10^6 settled blocks). */
  private static final long PROGRESS_EVERY = 50_000L;

  /**
   * Runtime knobs (read from {@code -Dsoak.*} by {@link #configFromProperties}).
   *
   * <p><b>Why the settled-point encode compare is not enough — and how the shadows fix it.</b> The
   * σ checkpoint blob deliberately <em>omits</em> the incremental UTxO stake ({@code
   * LedgerStateCheckpointCodec} §W2b; the restore re-derives it from the overlay). So a restored σ,
   * re-encoded <em>at the restore point</em>, round-trips byte-exact whether or not the
   * re-derivation ran — the omitted field cannot show a re-derivation bug. The re-derived
   * incremental stake only becomes observable at the <b>next epoch boundary</b>, where it is frozen
   * into the mark (and, two boundaries on, rotated through set→go into the reward calc). So the
   * load-bearing test is a restored tracker that folds forward and <b>crosses a boundary</b>: at
   * the first boundary it crosses, its (re-derived) incremental stake is baked into the frozen mark
   * — now part of the encoded σ — so a wrong re-derivation surfaces as a byte divergence there.
   * This engine therefore spawns a restored "shadow" at every boundary and validates it across
   * subsequent boundaries.
   *
   * @param boundaryStride run the write→load→validate→restore→re-derive round-trip (and spawn a
   *     shadow) every Nth boundary (1 = every boundary).
   * @param shadowMax the maximum number of restored trackers folding forward concurrently (each is
   *     a full σ state — the memory bound). At the cap, a boundary's re-derive still runs but no
   *     new shadow is kept (that boundary's re-derivation is then only weakly checked).
   * @param shadowRetireAfter a non-tip shadow retires (frees its σ) once it has crossed this many
   *     boundaries — enough to bake its re-derived stake through mark→set→go (default 3, matching
   *     {@code Synthetic157VerifySoakTest}'s 3-boundary rotation). The FIRST shadow is never
   *     retired: it folds the whole tail to the tip (the full end-to-end tail-fold gate).
   */
  public record Config(
      long boundaryStride,
      int shadowMax,
      int shadowRetireAfter,
      long maxBlocksScanned,
      long maxImmutableBytesScanned) {

    public Config(long boundaryStride, int shadowMax, int shadowRetireAfter) {
      this(boundaryStride, shadowMax, shadowRetireAfter, Long.MAX_VALUE, Long.MAX_VALUE);
    }

    public Config {
      if (boundaryStride < 1) {
        throw new IllegalArgumentException("boundaryStride must be >= 1, got " + boundaryStride);
      }
      if (shadowMax < 0) {
        throw new IllegalArgumentException("shadowMax must be >= 0, got " + shadowMax);
      }
      if (shadowRetireAfter < 1) {
        throw new IllegalArgumentException(
            "shadowRetireAfter must be >= 1, got " + shadowRetireAfter);
      }
      if (maxBlocksScanned < 1) {
        throw new IllegalArgumentException(
            "maxBlocksScanned must be >= 1, got " + maxBlocksScanned);
      }
      if (maxImmutableBytesScanned < 1) {
        throw new IllegalArgumentException(
            "maxImmutableBytesScanned must be >= 1, got " + maxImmutableBytesScanned);
      }
    }

    /** The comprehensive, memory-bounded default: every boundary, ≤6 concurrent, retire after 3. */
    public static Config defaults() {
      return new Config(1, 6, 3, Long.MAX_VALUE, Long.MAX_VALUE);
    }
  }

  /**
   * Read {@link Config} from {@code -Dsoak.boundary.stride} / {@code -Dsoak.shadow.max} / {@code
   * -Dsoak.shadow.retire-after} (defaults {@link Config#defaults}).
   */
  public static Config configFromProperties() {
    return new Config(
        Long.getLong("soak.boundary.stride", 1L),
        Integer.getInteger("soak.shadow.max", 6),
        Integer.getInteger("soak.shadow.retire-after", 3),
        Long.getLong("soak.max-blocks-scanned", Long.MAX_VALUE),
        Long.getLong("soak.max-immutable-bytes-scanned", Long.MAX_VALUE));
  }

  /**
   * Produces the restored σ+gov trackers at a settled boundary — the seam that lets a test wire a
   * synthetic restore while {@code LedgerCheckpointRealDbSoak} wires the exact production
   * TRUST-resume path ({@code FullNodeMain.buildLedgerStateTracker(..., resume)} for σ, which
   * restores the blob and re-derives incremental stake from {@code
   * overlayAtBoundary.forEachLiveOutput}). The {@code overlayAtBoundary} is guaranteed to be
   * exactly at {@code validated.settledPoint()} when called.
   */
  @FunctionalInterface
  public interface RestoredTrackersFactory {
    RestoredTrackers restore(
        LedgerCheckpointResume.Validated validated, LiveUtxo overlayAtBoundary);
  }

  /** A restored σ tracker paired with its restored governance tracker. */
  public record RestoredTrackers(LedgerStateTracker sigma, GovernanceTracker gov) {}

  /** Per-boundary outcome (also printed live). */
  public record BoundaryReport(
      long fromEpoch,
      long toEpoch,
      long slot,
      long blockNo,
      boolean rederiveChecked,
      boolean rederiveSigmaMatch,
      boolean rederiveGovMatch,
      int shadowsCrossing,
      int shadowSigmaMismatches,
      int shadowGovMismatches) {
    boolean clean() {
      return (!rederiveChecked || (rederiveSigmaMatch && rederiveGovMatch))
          && shadowSigmaMismatches == 0
          && shadowGovMismatches == 0;
    }
  }

  /** The whole-soak verdict. */
  public record SoakReport(
      long snapshotBaseSlot,
      long snapshotBaseEpoch,
      long immutableTipSlot,
      long blocksFolded,
      long blocksScanned,
      long immutableBytesScanned,
      int boundariesCrossed,
      int rederiveChecks,
      int rederiveDivergences,
      int shadowCrossings,
      int shadowDivergences,
      boolean tipShadowMatch,
      List<BoundaryReport> boundaries) {

    /** Total distinct divergences observed (re-derive + shadow-crossing + tip). */
    public int totalDivergences() {
      return rederiveDivergences + shadowDivergences + (tipShadowMatch ? 0 : 1);
    }

    /** The gate: 0 divergences across every boundary crossed. */
    public boolean clean() {
      return totalDivergences() == 0;
    }
  }

  // A restored tracker pair folding (spawnSlot, tip] forward, checked at each boundary it crosses.
  // Retires (frees its σ) once it has crossed shadowRetireAfter boundaries — unless it is the tip
  // shadow (the first spawned), which folds the whole tail to the tip.
  private static final class Shadow {
    final long spawnEpoch;
    final long spawnSlot;
    final boolean toTip;
    final LedgerStateTracker sigma;
    final GovernanceTracker gov;
    int boundariesCrossed;

    Shadow(
        long spawnEpoch,
        long spawnSlot,
        boolean toTip,
        LedgerStateTracker sigma,
        GovernanceTracker gov) {
      this.spawnEpoch = spawnEpoch;
      this.spawnSlot = spawnSlot;
      this.toTip = toTip;
      this.sigma = sigma;
      this.gov = gov;
    }
  }

  /**
   * Replay the settled chain {@code (snapshotBase, immutable-tip]} through the fresh fold and run
   * the per-boundary re-derive + tail-fold gates. The {@code freshSigma}/{@code freshGov} MUST
   * already be seeded at {@code snapshotBase} (the caller's snapshot seed) with the overlay also at
   * {@code snapshotBase}; this method advances all three in lockstep.
   *
   * @param chainDb the settled store to walk (its {@link ImmutableDb} holds the whole {@code
   *     (snapshotBase, tip]} residue); also the {@code ChainDb} the validate predicates read
   * @param overlay the fresh fold's live UTxO overlay — advanced in lockstep and scanned in place
   *     for the incremental-stake re-derivation at each boundary
   * @param freshSigma the σ tracker seeded at {@code snapshotBase} (the production snapshot seed)
   * @param freshGov the governance tracker seeded at {@code snapshotBase}
   * @param epochs the network epoch schedule (boundary detection)
   * @param snapshotBase the snapshot chain point the trackers + overlay start at
   * @param workDir a scratch dir for the on-disk {@link LedgerCheckpoint} + {@link
   *     PraosNonceCheckpoint} the validate/restore path round-trips through
   * @param restoredFactory produces the restored trackers (production or synthetic)
   * @param config boundary stride + shadow cap
   * @param out the live report stream
   */
  public static SoakReport run(
      ChainDb chainDb,
      LiveUtxo overlay,
      LedgerStateTracker freshSigma,
      GovernanceTracker freshGov,
      EpochSchedule epochs,
      LedgerPoint snapshotBase,
      Path workDir,
      RestoredTrackersFactory restoredFactory,
      Config config,
      PrintStream out)
      throws IOException {

    // WS44: the overlay resolves each phase-2-invalid transaction's forfeited collateral and
    // records it; the fresh σ and every σ-only shadow read that record (the production shape).
    com.zw3rk.bean.storage.CollateralFeeStore collateralFees =
        com.zw3rk.bean.storage.CollateralFeeStore.inMemory();
    com.zw3rk.bean.consensus.runtime.CollateralFeeSource feeSource =
        com.zw3rk.bean.consensus.runtime.CollateralFeeSource.of(collateralFees);
    freshSigma.setCollateralFeeSource(feeSource);
    BlockSink freshSink =
        new CompositeBlockSink(
            List.of(
                new com.zw3rk.bean.consensus.utxo.CollateralFeeRecorder(
                    overlay,
                    com.zw3rk.bean.consensus.utxo.CollateralFeeRecorder.of(overlay),
                    collateralFees),
                freshSigma,
                freshGov));
    List<Shadow> shadows = new ArrayList<>();
    List<BoundaryReport> boundaryReports = new ArrayList<>();

    long baseEpoch = epochs.epochOf(snapshotBase.slot());
    long lastEpoch = baseEpoch;
    long folded = 0;
    long scanned = 0;
    long immutableBytesScanned = 0;
    long boundaryIdx = 0;
    int rederiveChecks = 0;
    int rederiveDivergences = 0;
    int shadowCrossings = 0;
    int shadowDivergences = 0;
    boolean tipShadowSpawned = false; // the first shadow spawned folds the whole tail to the tip
    long tipSlot = snapshotBase.slot();

    out.printf(
        "↻ #157 real-db VERIFY soak: folding the settled chain (snapshot slot %d, epoch %d → tip)"
            + " through the production σ+gov fold; %d block(s) on disk%n",
        snapshotBase.slot(), baseEpoch, chainDb.size());

    Optional<StoredBlock> cursor = chainDb.next(null);
    while (cursor.isPresent()) {
      StoredBlock b = cursor.get();
      if (scanned >= config.maxBlocksScanned()) {
        throw new IllegalArgumentException(
            "immutable scan exceeds maxBlocksScanned=" + config.maxBlocksScanned());
      }
      scanned++;
      long blockBytes = Math.addExact(b.header().length, b.body().length);
      if (blockBytes > config.maxImmutableBytesScanned() - immutableBytesScanned) {
        throw new IllegalArgumentException(
            "immutable scan exceeds maxImmutableBytesScanned=" + config.maxImmutableBytesScanned());
      }
      immutableBytesScanned += blockBytes;
      if (b.slotNo() > snapshotBase.slot()) {
        LedgerPoint p = new LedgerPoint(b.slotNo(), b.hash());
        // Fold the fresh side (overlay + σ + gov, in chain order) and every live shadow (σ + gov,
        // no overlay — the σ fold is self-contained after the one-time re-derivation seed).
        freshSink.applyBlock(p, b.body());
        for (Shadow s : shadows) {
          s.sigma.applyBlock(p, b.body());
          s.gov.applyBlock(p, b.body());
        }
        folded++;
        tipSlot = b.slotNo();

        long e = epochs.epochOf(b.slotNo());
        if (e > lastEpoch) {
          // A settled epoch boundary: freeze the fresh fold's σ+gov here (the checkpoint content).
          byte[] freshSig = LedgerStateCheckpointCodec.encode(freshSigma.ledgerState().snapshot());
          byte[] freshGovB =
              encodeGov(freshGov);

          // (a) tail-fold gate — every shadow already alive has just crossed this boundary, so its
          // re-derived incremental stake is now baked into the frozen mark: assert byte-exact vs
          // the
          // fresh fold. (The shadow spawned AT this boundary, below, is not checked here — it is
          // checked at the NEXT boundary it crosses.)
          int shadowsChecked = shadows.size();
          int shadowSigmaMiss = 0;
          int shadowGovMiss = 0;
          for (Shadow s : shadows) {
            s.boundariesCrossed++;
            shadowCrossings++;
            byte[] shSig = LedgerStateCheckpointCodec.encode(s.sigma.ledgerState().snapshot());
            byte[] shGov =
                encodeGov(s.gov);
            if (!Arrays.equals(shSig, freshSig)) {
              shadowSigmaMiss++;
              shadowDivergences++;
              out.printf(
                  "🚨 #157 DIVERGENCE (shadow σ) — shadow restored @epoch %d (slot %d), crossing"
                      + " boundary %d→%d @slot %d: the re-derived incremental stake drifted the"
                      + " mark (the #149 wedge class): %s%n",
                  s.spawnEpoch,
                  s.spawnSlot,
                  lastEpoch,
                  e,
                  b.slotNo(),
                  describeDiff(freshSig, shSig));
            }
            if (!Arrays.equals(shGov, freshGovB)) {
              shadowGovMiss++;
              shadowDivergences++;
              out.printf(
                  "🚨 #157 DIVERGENCE (shadow gov) — shadow restored @epoch %d (slot %d), crossing"
                      + " boundary %d→%d @slot %d: %s%n",
                  s.spawnEpoch,
                  s.spawnSlot,
                  lastEpoch,
                  e,
                  b.slotNo(),
                  describeDiff(freshGovB, shGov));
            }
          }
          // Retire non-tip shadows that have baked their re-derived stake through mark→set→go —
          // frees
          // their σ so memory stays bounded however many boundaries the chain crosses.
          shadows.removeIf(s -> !s.toTip && s.boundariesCrossed >= config.shadowRetireAfter());

          // (b) re-derive gate — the write→load→validate→restore→re-derive round-trip (the path
          // live
          // VERIFY never runs). Confirms the store + four-predicate boot gate + the non-incremental
          // restored state, and spawns the restored pair as a forward-folding shadow (which
          // actually
          // proves the re-derivation, at the next boundary it crosses).
          boolean doRederive = (boundaryIdx % config.boundaryStride()) == 0;
          boolean rederiveSigmaMatch = false;
          boolean rederiveGovMatch = false;
          if (doRederive) {
            rederiveChecks++;
            Point point = Point.at(b.slotNo(), b.hash());
            LedgerCheckpointStore.write(workDir, new LedgerCheckpoint(point, freshSig, freshGovB));
            // The #78 η sidecar the four-predicate validate cross-checks (predicate 3). Neutral
            // nonces suffice — validate only compares the point, never the nonce values.
            new PraosNonceCheckpoint(
                    b.slotNo(),
                    b.hash(),
                    e,
                    new PraosNonces(
                        Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL),
                    Map.of())
                .writeTo(PraosNonceCheckpoint.defaultPath(workDir));

            Optional<LedgerCheckpointResume.Validated> validated =
                LedgerCheckpointResume.validate(
                    LedgerCheckpointStore.load(workDir),
                    chainDb,
                    overlay.currentPoint(),
                    PraosNonceCheckpoint.readFrom(PraosNonceCheckpoint.defaultPath(workDir)));

            if (validated.isEmpty()) {
              rederiveDivergences++;
              out.printf(
                  "🚨 #157 DIVERGENCE (validate) — the settled checkpoint at slot %d FAILED the"
                      + " four-predicate boot gate (overlay/chain/η/contiguity); a TRUST resume"
                      + " here would fall back to a fresh fold%n",
                  b.slotNo());
            } else {
              RestoredTrackers rt = restoredFactory.restore(validated.get(), overlay);
              rt.sigma().setCollateralFeeSource(feeSource); // WS44: a σ-only shadow
              byte[] rSig = LedgerStateCheckpointCodec.encode(rt.sigma().ledgerState().snapshot());
              byte[] rGov =
                  encodeGov(rt.gov());
              // Settled-point encode compare: a WEAK check (the blob omits incremental stake), but
              // it
              // proves the store round-trip + validate predicates + the non-incremental restored
              // state. The incremental-stake re-derivation itself is proven by the shadow below.
              rederiveSigmaMatch = Arrays.equals(rSig, freshSig);
              rederiveGovMatch = Arrays.equals(rGov, freshGovB);
              if (!rederiveSigmaMatch) {
                rederiveDivergences++;
                out.printf(
                    "🚨 #157 DIVERGENCE (restore σ @settled-point) @boundary %d→%d slot %d: %s%n",
                    lastEpoch, e, b.slotNo(), describeDiff(freshSig, rSig));
              }
              if (!rederiveGovMatch) {
                rederiveDivergences++;
                out.printf(
                    "🚨 #157 DIVERGENCE (restore gov @settled-point) @boundary %d→%d slot %d: %s%n",
                    lastEpoch, e, b.slotNo(), describeDiff(freshGovB, rGov));
              }
              // Keep the restored pair alive as a forward-folding shadow while under the cap:
              // crossing
              // the next boundary bakes its re-derived incremental stake into the mark, which the
              // encoded σ DOES carry — so a wrong re-derivation surfaces there. The FIRST shadow is
              // the to-tip shadow (folds the whole tail); later ones retire after
              // shadowRetireAfter.
              if (rederiveSigmaMatch && rederiveGovMatch && shadows.size() < config.shadowMax()) {
                boolean toTip = !tipShadowSpawned;
                shadows.add(new Shadow(e, b.slotNo(), toTip, rt.sigma(), rt.gov()));
                tipShadowSpawned = true;
              }
            }
          }

          BoundaryReport br =
              new BoundaryReport(
                  lastEpoch,
                  e,
                  b.slotNo(),
                  b.blockNo(),
                  doRederive,
                  rederiveSigmaMatch,
                  rederiveGovMatch,
                  shadowsChecked,
                  shadowSigmaMiss,
                  shadowGovMiss);
          boundaryReports.add(br);
          printBoundary(out, br);
          lastEpoch = e;
          boundaryIdx++;
        }

        if (folded % PROGRESS_EVERY == 0) {
          out.printf(
              "↻ #157 soak: folded %d settled block(s) (slot %d, epoch %d, %d boundary(ies), %d"
                  + " shadow(s) alive)%n",
              folded, b.slotNo(), e, boundaryReports.size(), shadows.size());
        }
      }
      cursor = chainDb.atNumber(b.blockNo() + 1);
    }

    // Tip: every live shadow must match the fresh fold at the tip (the tails landed identically).
    byte[] freshSigmaAtTip = LedgerStateCheckpointCodec.encode(freshSigma.ledgerState().snapshot());
    byte[] freshGovAtTip =
        encodeGov(freshGov);
    boolean tipShadowMatch = true;
    for (Shadow s : shadows) {
      byte[] shSig = LedgerStateCheckpointCodec.encode(s.sigma.ledgerState().snapshot());
      byte[] shGov = encodeGov(s.gov);
      boolean sigOk = Arrays.equals(shSig, freshSigmaAtTip);
      boolean govOk = Arrays.equals(shGov, freshGovAtTip);
      if (!sigOk || !govOk) {
        tipShadowMatch = false;
        out.printf(
            "🚨 #157 DIVERGENCE (shadow @tip) — shadow spawned @epoch %d (slot %d) diverged at the"
                + " tip: σ match=%b, gov match=%b%n",
            s.spawnEpoch, s.spawnSlot, sigOk, govOk);
      }
    }

    return new SoakReport(
        snapshotBase.slot(),
        baseEpoch,
        tipSlot,
        folded,
        scanned,
        immutableBytesScanned,
        boundaryReports.size(),
        rederiveChecks,
        rederiveDivergences,
        shadowCrossings,
        shadowDivergences,
        tipShadowMatch,
        List.copyOf(boundaryReports));
  }

  private static void printBoundary(PrintStream out, BoundaryReport br) {
    String rederive =
        br.rederiveChecked()
            ? String.format(
                "σ %s, gov %s [re-derive]",
                br.rederiveSigmaMatch() ? "MATCH" : "DIVERGED",
                br.rederiveGovMatch() ? "MATCH" : "DIVERGED")
            : "re-derive skipped (stride)";
    String shadow =
        br.shadowsCrossing() == 0
            ? "no shadow"
            : String.format(
                "%d shadow(s) σ %s, gov %s",
                br.shadowsCrossing(),
                br.shadowSigmaMismatches() == 0 ? "MATCH" : "DIVERGED",
                br.shadowGovMismatches() == 0 ? "MATCH" : "DIVERGED");
    out.printf(
        "%s epoch %d→%d @ slot %d (block %d): %s; %s%n",
        br.clean() ? "✅" : "🚨",
        br.fromEpoch(),
        br.toEpoch(),
        br.slot(),
        br.blockNo(),
        rederive,
        shadow);
  }

  /**
   * AD153: the governance checkpoint bytes the way production writes them — INCLUDING the snapshot
   * pulser epoch/raw (WS87), so a soak comparison can see a pulser restore bug. The 2-arg codec
   * overload encodes an empty pulser and would make both sides of every comparison blind to it.
   */
  static byte[] encodeGov(GovernanceTracker gov) {
    return GovStateCheckpointCodec.encode(
        gov.govState(), gov.delegationState(), gov.snapshotPulserEpoch(), gov.snapshotPulserRaw());
  }

  /**
   * A loud, field-level description of two diverging blobs: byte lengths, the first differing
   * offset, and a short hex context window either side — enough for a human to locate the drift,
   * and (for σ) a coarse structural summary decoded best-effort.
   */
  public static String describeDiff(byte[] expected, byte[] actual) {
    if (Arrays.equals(expected, actual)) {
      return "identical";
    }
    int firstDiff = -1;
    int min = Math.min(expected.length, actual.length);
    for (int i = 0; i < min; i++) {
      if (expected[i] != actual[i]) {
        firstDiff = i;
        break;
      }
    }
    if (firstDiff < 0) {
      firstDiff = min; // one is a prefix of the other
    }
    int from = Math.max(0, firstDiff - 8);
    int to = Math.min(min, firstDiff + 8);
    StringBuilder sb = new StringBuilder();
    sb.append("expected ")
        .append(expected.length)
        .append("B vs actual ")
        .append(actual.length)
        .append("B, first diff @offset ")
        .append(firstDiff)
        .append(" [expected …")
        .append(hex(expected, from, to))
        .append("… | actual …")
        .append(hex(actual, from, Math.min(actual.length, firstDiff + 8)))
        .append("…]");
    return sb.toString();
  }

  private static String hex(byte[] a, int from, int to) {
    int end = Math.min(to, a.length);
    // The old hand-rolled loop returned "" for an empty/inverted range instead of throwing;
    // preserve that (HexFormat.formatHex throws when fromIndex > toIndex). Neither caller hits it.
    return from >= end ? "" : java.util.HexFormat.of().formatHex(a, from, end);
  }
}
