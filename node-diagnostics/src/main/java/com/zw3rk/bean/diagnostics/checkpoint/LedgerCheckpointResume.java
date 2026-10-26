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
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.Arrays;
import java.util.Optional;

/**
 * The <b>boot-time gate</b> for the #157 consistent-checkpoint resume (WP-C): decide, fail-closed,
 * whether a persisted {@link LedgerCheckpoint} may seed the producer's leadership σ / governance /
 * η on restart — and, when it may, decode the σ + governance blobs.
 *
 * <p><b>This is consensus-critical.</b> Resuming a <em>wrong</em> σ on the leadership path is the
 * #149 wedge on live mainnet (a stale per-pool stake fraction ⇒ a wrong leader threshold ⇒ a
 * false-reject of canonical blocks). So {@link #validate} honours a checkpoint <b>only if all four
 * consistency predicates hold</b>, and on any miss returns {@link Optional#empty()} — the caller
 * then falls through to today's fresh-fold-from-snapshot (a slower restart, never a wrong σ). It
 * <b>never throws</b>: a corrupt / truncated / mismatched-point bundle is treated exactly as an
 * absent one (the same fail-safe contract as {@link LedgerCheckpointStore#load}).
 *
 * <p>The four predicates (plan {@code lode/plan/157-ledger-checkpoint-resume.md} §Reload):
 *
 * <ol>
 *   <li><b>overlay agreement</b> — {@code settledPoint} equals the on-disk UTxO overlay's flushed
 *       frontier ({@code highestFlushedSlot()} point). The overlay is the resume anchor; if σ is
 *       resumed at a different point than the UTxO the replay floor would be inconsistent.
 *   <li><b>on the settled chain</b> — {@code settledPoint} is on the local chain and {@code ≤
 *       settledTip} (the same {@code resumableCheckpoint} rule the #78 η resume uses).
 *   <li><b>η agreement</b> — the #78 {@link PraosNonceCheckpoint} point equals {@code
 *       settledPoint}, so σ/UTxO and η resume at the same point (η is resumed by the existing #78
 *       path).
 *   <li><b>ImmutableDb contiguity</b> — the settled store reaches {@code settledPoint} and (when a
 *       successor exists) it chains from it, so the replay {@code (settledPoint, tip]} has every
 *       block. For an append-only {@link ImmutableDb} this reduces to settled-chain membership; the
 *       explicit successor-linkage check makes a torn store fail loud rather than silently fold a
 *       gap.
 * </ol>
 *
 * <p>Beyond the four, the governance blob must be one RATIFY can be resumed from: it holds the
 * enacted protocol major (format 2 or later) and the DRep expiries (format 4, of a state that
 * tracks them). A blob without either decodes, and is refused the same way.
 *
 * <p>Pure and unit-testable: {@link #validate} takes a real {@link ChainDb} (built cheaply in
 * tests, as {@code SettledNonceCheckpointerTest} does) plus the overlay frontier and the η
 * checkpoint, and never touches a live producer. The decode helpers are trivial pass-throughs to
 * the codecs.
 */
public final class LedgerCheckpointResume {

  private static final System.Logger LOG = System.getLogger(LedgerCheckpointResume.class.getName());

  private LedgerCheckpointResume() {}

  /**
   * The rollout mode, read once at boot from the default-OFF system property (mirrors {@code
   * phase2.enforce}). {@code OFF}: the feature is inert, boot is byte-for-byte unchanged. {@code
   * VERIFY} (the safe first live step): resume is computed + checked against the fresh fold but the
   * leadership path stays the fresh fold — a latent resume bug can never reach forging. {@code
   * TRUST}: the validated resume seeds the leadership path directly (owner-gated, only after the
   * offline parity gate + a verify soak are clean).
   */
  public enum Mode {
    OFF,
    VERIFY,
    TRUST;

    /** True when the feature does any work at all (writes checkpoints / validates on boot). */
    public boolean enabled() {
      return this != OFF;
    }
  }

  /**
   * Resolve the mode from the default-OFF properties: {@code -Dcardano.bean.ledger.checkpoint=true}
   * turns the feature on in VERIFY mode; adding {@code -Dcardano.bean.ledger.checkpoint.trust=true}
   * promotes it to TRUST. Absent / false ⇒ OFF.
   */
  public static Mode mode() {
    if (!Boolean.getBoolean("cardano.bean.ledger.checkpoint")) {
      return Mode.OFF;
    }
    return Boolean.getBoolean("cardano.bean.ledger.checkpoint.trust") ? Mode.TRUST : Mode.VERIFY;
  }

  /**
   * A checkpoint that passed all four predicates — safe to resume from (TRUST) or verify (VERIFY).
   */
  public record Validated(LedgerCheckpoint checkpoint, LedgerPoint settledPoint) {}

  /**
   * Validate a loaded checkpoint against the four consistency predicates. Returns the {@link
   * Validated} bundle only if every predicate holds; otherwise {@link Optional#empty()} (log the
   * miss reason so a filtered-out checkpoint is diagnosable, then the caller fresh-folds). Never
   * throws.
   *
   * @param loaded the bundle from {@link LedgerCheckpointStore#load} (already fail-safe / never
   *     throwing), or empty if none
   * @param chainDb the local chain store (settled + volatile)
   * @param overlayFlushedPoint the UTxO overlay's flushed frontier point ({@code
   *     snapshotUtxo.currentPoint()} once the overlay is resumed / not reset), or {@code null}
   * @param nonceCk the #78 η checkpoint on disk (its point must equal {@code settledPoint}), or
   *     empty
   */
  public static Optional<Validated> validate(
      Optional<LedgerCheckpoint> loaded,
      ChainDb chainDb,
      LedgerPoint overlayFlushedPoint,
      Optional<PraosNonceCheckpoint> nonceCk) {
    return validate(loaded, chainDb, overlayFlushedPoint, nonceCk, null);
  }

  /**
   * As above, with the fifth predicate of PARAM-RESTORE: when {@code paramHistoryDir} is not null
   * (the node governs parameters that this checkpoint does not carry: the Leios limits), the
   * parameter-history sidecar in it must be present for the checkpoint's settled point ({@link
   * ParamHistorySidecarStore#probe}: not missing, not another point, version or hash). A checkpoint
   * without it was written before the history was persisted, or lost it; resuming would run the
   * enacted limits at their genesis values, so it is refused here, before the overlay is kept, and
   * the node folds afresh. The reason is logged.
   */
  public static Optional<Validated> validate(
      Optional<LedgerCheckpoint> loaded,
      ChainDb chainDb,
      LedgerPoint overlayFlushedPoint,
      Optional<PraosNonceCheckpoint> nonceCk,
      java.nio.file.Path paramHistoryDir) {
    return validate(loaded, chainDb, overlayFlushedPoint, nonceCk, paramHistoryDir, null);
  }

  /**
   * As above, with a {@code payloadCheck} run on the sidecar's payload: a payload the node says it
   * cannot use is refused here, with the reason logged, like a missing sidecar. Without it a sha-
   * valid but unusable payload would only fail later, after the overlay was kept.
   */
  public static Optional<Validated> validate(
      Optional<LedgerCheckpoint> loaded,
      ChainDb chainDb,
      LedgerPoint overlayFlushedPoint,
      Optional<PraosNonceCheckpoint> nonceCk,
      java.nio.file.Path paramHistoryDir,
      ParamHistorySidecarStore.PayloadCheck payloadCheck) {
    if (loaded == null || loaded.isEmpty()) {
      return Optional.empty();
    }
    try {
      LedgerCheckpoint cp = loaded.get();
      Point sp = cp.settledPoint();

      // (1) overlay agreement: σ resumes at exactly the UTxO overlay's flushed frontier.
      if (overlayFlushedPoint == null
          || overlayFlushedPoint.slot() != sp.slotNo()
          || !Arrays.equals(overlayFlushedPoint.hash(), sp.hash())) {
        return miss(
            cp,
            "UTxO overlay frontier "
                + (overlayFlushedPoint == null
                    ? "<none>"
                    : Long.toString(overlayFlushedPoint.slot()))
                + " != checkpoint settled slot "
                + sp.slotNo());
      }

      // (2) on the settled chain and ≤ settledTip (the resumableCheckpoint rule).
      if (!onSettledChain(chainDb, sp)) {
        return miss(
            cp, "settled point " + sp.slotNo() + " not on the local settled chain / ahead of tip");
      }

      // (3) η agreement: the #78 nonce checkpoint keys to the same settled point.
      if (nonceCk.isEmpty()
          || nonceCk.get().slot() != sp.slotNo()
          || !Arrays.equals(nonceCk.get().hash(), sp.hash())) {
        return miss(
            cp,
            "η checkpoint "
                + nonceCk.map(c -> Long.toString(c.slot())).orElse("<none>")
                + " != checkpoint settled slot "
                + sp.slotNo());
      }

      // (4) ImmutableDb contiguity: the store reaches settledPoint and its successor chains from
      // it.
      if (!immutableDbContiguous(chainDb, sp)) {
        return miss(cp, "ImmutableDb not contiguous with settled point " + sp.slotNo());
      }

      // Format 1 has no enacted major and no PV9 drepDelegs. Resuming it below major 10 would
      // invent a 1:1 reverse index. Refuse, so the node refolds. A format-2 blob carries both.
      GovStateCheckpointCodec.GovStateCheckpoint gov =
          GovStateCheckpointCodec.decode(cp.governance());
      if (gov.legacyWithoutMajor()) {
        return miss(
            cp,
            "gov checkpoint format 1 has no enacted major; refusing resume so the node refolds");
      }
      // Formats 1 to 3 hold no DRep expiry and no dormant-epoch counter. RATIFY leaves an expired
      // DRep out of the ratio (cardano-ledger a8202cd7f3 Conway/Rules/Ratify.hs:267), and neither
      // value can be rebuilt from the rest of the checkpoint: resuming would tally every later
      // boundary without knowing who expired. Refuse, so the node refolds from its snapshot, which
      // carries both (VState).
      if (gov.legacyWithoutDRepActivity()) {
        return miss(
            cp,
            "gov checkpoint older than format "
                + GovStateCheckpointCodec.FORMAT_VERSION
                + " has no DRep expiry; refusing resume so the node refolds");
      }
      // The current format can hold the expiries and stores "none" for a state that tracks none:
      // one that lost them (a governance fold that could not read a transaction, or that had no
      // epoch or no dRepActivity for a fold that moves an expiry) or never had them (a snapshot
      // whose VState did not decode). Such a state stays that way whatever is folded into it, so a
      // resume would tally every later boundary with the conservative pair (nobody expired, each
      // Yes proven), which under-ratifies (Ratify.hs:264-267, the same lines in the relays'
      // cardano-ledger-conway-1.22.1.0). Refuse it as formats 1 to 3: the fold from the snapshot
      // starts from its VState again. No refusal is remembered: the checkpoint that fold writes is
      // judged on its own, and one that tracks none again costs the next boot one more fold from
      // the snapshot (what a boot without this feature always does), never a boot that fails.
      if (!gov.gov().drepActivity().tracked()) {
        return miss(
            cp,
            "gov checkpoint tracks no DRep expiry; refusing resume so the node refolds from its"
                + " snapshot");
      }

      // (5) PARAM-RESTORE: the governed-parameter history of this checkpoint, where one is needed.
      if (paramHistoryDir != null) {
        ParamHistorySidecarStore.Probe history =
            ParamHistorySidecarStore.probe(paramHistoryDir, sp);
        if (!history.present()) {
          return miss(cp, "parameter history: " + history.reason());
        }
        if (payloadCheck != null) {
          String problem;
          try {
            problem = payloadCheck.problem(history.payload().get());
          } catch (RuntimeException e) {
            problem = "the payload check failed: " + e;
          }
          if (problem != null) {
            return miss(cp, "parameter history: " + problem);
          }
        }
      }

      return Optional.of(new Validated(cp, new LedgerPoint(sp.slotNo(), sp.hash())));
    } catch (RuntimeException fatal) {
      // Fail-closed: any unforeseen error validating a checkpoint degrades to the fresh fold.
      LOG.log(
          System.Logger.Level.WARNING,
          "↻ #157 checkpoint validation error — falling back to fresh-fold: " + fatal);
      return Optional.empty();
    }
  }

  /**
   * Decode the σ blob and restore it into a fresh {@link LedgerState}, then re-derive the
   * incremental UTxO stake from the resumed overlay (the codec omits it by design — {@link
   * LedgerStateCheckpointCodec}). {@code seedUtxo} is the overlay-scan seam ({@code
   * snapshotUtxo::forEachLiveOutput} → {@code ls::seedUtxo}); it is invoked with the fresh state so
   * the caller does not need to know the restore order. The returned {@link LedgerState} is at
   * {@code settledPoint} and ready to be wrapped in a {@link
   * com.zw3rk.bean.consensus.runtime.LedgerStateTracker} that folds {@code (settledPoint,
   * tip]}.
   */
  public static LedgerState restoreLedgerState(
      Validated validated, java.util.function.Consumer<LedgerState> reDeriveIncrementalStake) {
    LedgerState ls = new LedgerState();
    ls.restore(LedgerStateCheckpointCodec.decode(validated.checkpoint().sigma()));
    reDeriveIncrementalStake.accept(ls); // re-derive incremental stake from the resumed overlay
    return ls;
  }

  /** Decode the governance blob into its {@link GovState}/{@link VoteDelegationState} pair. */
  public static GovStateCheckpointCodec.GovStateCheckpoint restoreGovernance(Validated validated) {
    return GovStateCheckpointCodec.decode(validated.checkpoint().governance());
  }

  // ---- predicate helpers ----------------------------------------------------------------------

  /**
   * Predicate (2): {@code settledPoint} is on the local settled chain and not ahead of the tip —
   * the same rule {@code FullNodeMain.resumableCheckpoint} applies to the #78 η checkpoint. A block
   * individually retrievable by hash is definitively on-chain; otherwise honour it iff it lies
   * within the durable, never-rolled-back settled range (slot ≤ settled tip).
   */
  static boolean onSettledChain(ChainDb chainDb, Point sp) {
    Optional<StoredBlock> tip = chainDb.tip();
    if (tip.isEmpty() || sp.slotNo() > tip.get().slotNo()) {
      return false; // empty store, or the checkpoint is ahead of our tip
    }
    if (chainDb.get(sp.hash()).isPresent()) {
      return true;
    }
    return chainDb.settledTip().filter(st -> sp.slotNo() <= st.slotNo()).isPresent();
  }

  /**
   * Predicate (4): the settled store reaches {@code settledPoint} and can walk forward from it, so
   * the replay {@code (settledPoint, tip]} folds a contiguous residue. Decode-free (uses only the
   * block-number index, never a header parse — the {@link ChainDb#next} resolution): {@code
   * settledPoint} must be within the settled range, and either it <em>is</em> the settled tip
   * (nothing to fold) or the store holds the block at its number + 1. For an append-only {@link
   * com.zw3rk.bean.storage.ImmutableDb} — number-contiguous by construction — a resolvable
   * settledPoint with a present successor (or the tip) is exactly "contiguous with settledPoint".
   */
  static boolean immutableDbContiguous(ChainDb chainDb, Point sp) {
    Optional<StoredBlock> settledTip = chainDb.settledTip();
    if (settledTip.isEmpty() || sp.slotNo() > settledTip.get().slotNo()) {
      return false; // the settled store does not yet reach settledPoint
    }
    Optional<StoredBlock> at = chainDb.get(sp.hash());
    if (at.isEmpty()) {
      // Not individually retrievable (a retention floor / right at the frontier) yet within the
      // never-rolled-back settled range — trust the append-only store's structural contiguity.
      return true;
    }
    // Either settledPoint is the settled tip (no residue to fold) or the store holds its successor.
    return at.get().blockNo() >= settledTip.get().blockNo() || chainDb.next(sp.hash()).isPresent();
  }

  private static Optional<Validated> miss(LedgerCheckpoint cp, String why) {
    System.err.printf(
        "↻ #157 checkpoint at slot %d NOT honoured (%s) — falling back to"
            + " fresh-fold-from-snapshot%n",
        cp.settledPoint().slotNo(), why);
    return Optional.empty();
  }
}
