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

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import java.util.Arrays;
import java.util.Optional;

/**
 * The #157 <b>verify-and-flag</b> harness (WP-F): a transparent {@link BlockSink} decorator that,
 * as the <em>fresh</em> boot fold crosses the checkpoint's settled point, cross-checks the live σ +
 * governance against the on-disk {@link LedgerCheckpoint} <b>byte-for-byte</b> and logs any delta
 * loudly — without ever altering the fold. This is the safe first live step: in VERIFY mode the
 * leadership path stays the fresh fold, and this proves the resume <em>would</em> have been
 * correct, so a latent resume bug surfaces as a logged divergence and can NEVER reach forging.
 *
 * <p><b>Why compare at the settled point (not at the tip).</b> The checkpoint carries σ+gov
 * captured at {@code settledPoint} by a prior run's settled fold. The fresh fold naturally passes
 * through {@code settledPoint} on its way to the tip; at exactly that point its {@link
 * LedgerStateCheckpointCodec#encode(com.zw3rk.bean.ledger.conway.LedgerState.Snapshot) σ
 * encoding} must equal the checkpoint's σ, and likewise gov. If they are equal there, then folding
 * the identical {@code (settledPoint, tip]} residue from either the restored checkpoint or the
 * fresh state lands identically at the tip (the fold is deterministic — the offline {@code
 * LedgerCheckpointParityTest} proves this). So a settled-point match is a sufficient, and far
 * cheaper + less fragile, proof than re-folding the checkpoint forward to compare at the tip.
 *
 * <p>Fires <b>exactly once</b>, when the live σ tracker's applied point first equals {@code
 * settledPoint} (a real settled block the fresh fold always applies). Wholly best-effort: any error
 * comparing is caught, never allowed to perturb the boot fold, and never merely swallowed — it sets
 * a dedicated {@link Verdict#ERROR} and logs as loudly as a {@link Verdict#DIVERGED}, so a detector
 * that cannot complete its check is never mistaken for one that hasn't run yet or that passed.
 */
public final class CheckpointVerifyingBlockSink implements BlockSink {

  /** The one-shot cross-check outcome (also exposed for tests / an operator probe). */
  public enum Verdict {
    /** The fold has not yet reached the settled point. */
    PENDING,
    /** σ + governance were byte-exact vs the checkpoint at the settled point — a resume is safe. */
    MATCH,
    /** σ and/or governance diverged — the resume would be wrong; TRUST must stay off. */
    DIVERGED,
    /**
     * The settled-point cross-check itself threw before it could establish {@link #MATCH} or {@link
     * #DIVERGED} — the detector fired once (it never retries a throwing comparison) but proved
     * nothing. Deliberately distinct from {@link #PENDING}: a caller must never mistake "the
     * comparison gave up after an internal error" for "the fold hasn't reached the settled point
     * yet" — that confusion is exactly how a self-disabling detector goes on looking green. TRUST
     * must stay off, exactly as for {@link #DIVERGED}.
     */
    ERROR
  }

  private final BlockSink delegate;
  private final LedgerCheckpointResume.Validated validated;
  private final LedgerStateTracker liveSigma;
  private final GovernanceTracker liveGov;
  private boolean fired;
  private volatile Verdict verdict = Verdict.PENDING;

  /**
   * The cross-check outcome so far ({@link Verdict#PENDING} until the fold crosses settledPoint).
   */
  public Verdict verdict() {
    return verdict;
  }

  public CheckpointVerifyingBlockSink(
      BlockSink delegate,
      LedgerCheckpointResume.Validated validated,
      LedgerStateTracker liveSigma,
      GovernanceTracker liveGov) {
    this.delegate = delegate;
    this.validated = validated;
    this.liveSigma = liveSigma;
    this.liveGov = liveGov;
  }

  @Override
  public void applyBlock(LedgerPoint point, byte[] rawBlock) {
    delegate.applyBlock(point, rawBlock);
    maybeVerify();
  }

  @Override
  public void applyBlock(
      LedgerPoint point, byte[] rawBlock, java.util.List<byte[]> endorserBlockTxBodies) {
    delegate.applyBlock(point, rawBlock, endorserBlockTxBodies);
    maybeVerify();
  }

  /**
   * Forward the certified authority to the delegate (ZD217): the {@link BlockSink} default would
   * route a certified closure through {@link #applyBlock(LedgerPoint, byte[], java.util.List)} and
   * silently downgrade it to a local-authority apply at this wrapper.
   */
  @Override
  public void applyCertifiedBlock(
      LedgerPoint point, byte[] rawBlock, java.util.List<byte[]> certifiedClosure) {
    delegate.applyCertifiedBlock(point, rawBlock, certifiedClosure);
    maybeVerify();
  }

  @Override
  public void applyDecoded(PreDecodedBlock pre) {
    delegate.applyDecoded(pre);
    maybeVerify();
  }

  @Override
  public void rollbackTo(LedgerPoint point) {
    delegate.rollbackTo(point);
  }

  @Override
  public Optional<LedgerPoint> appliedPoint() {
    return delegate.appliedPoint();
  }

  @Override
  public boolean realignTo(LedgerPoint resumePoint) {
    return delegate.realignTo(resumePoint);
  }

  // Fix A: forward the reorg-batch bracket to the wrapped core sink (batched mempool prune).
  @Override
  public AdoptionScope adoptionScope() {
    return delegate.adoptionScope();
  }

  @Override
  public void beginReorgBatch() {
    delegate.beginReorgBatch();
  }

  @Override
  public void endReorgBatch() {
    delegate.endReorgBatch();
  }

  /**
   * When the live σ tracker's applied point first reaches the checkpoint's settled point exactly,
   * compare the fresh-fold σ + gov against the checkpoint byte-for-byte and log the verdict once.
   */
  private void maybeVerify() {
    if (fired) {
      return;
    }
    // The WHOLE body is one try: maybeVerify must never throw (a verify harness must never
    // perturb the boot fold), so even the "have we reached the settled point yet" read is covered,
    // not just the comparison below it.
    guarded(this::checkAndCompare);
  }

  /**
   * Runs {@code body} so that nothing it throws reaches the fold. AD152: an {@link Error} (e.g. an
   * {@link OutOfMemoryError} from the settled-point re-encode) is caught too, not just a {@link
   * RuntimeException}; either way the verdict becomes {@link Verdict#ERROR}. Package-visible so a
   * test can drive the Error path, which a real in-memory re-encode cannot provoke on demand.
   */
  void guarded(Runnable body) {
    try {
      body.run();
    } catch (RuntimeException | Error best) {
      fired = true; // do not retry a throwing comparison every block
      recordError(best);
    }
  }

  private void checkAndCompare() {
    LedgerPoint sp = validated.settledPoint();
    Optional<LedgerPoint> at = liveSigma.trackerPoint();
    if (at.isEmpty()
        || at.get().slot() != sp.slot()
        || !Arrays.equals(at.get().hash(), sp.hash())) {
      return; // not yet exactly at the settled point
    }
    fired = true; // one shot either way — do not retry a throwing comparison every block
    compareAtSettledPoint(sp);
  }

  /** The byte-exact comparison itself — split out so {@link #maybeVerify} has one narrow try. */
  private void compareAtSettledPoint(LedgerPoint sp) {
    byte[] freshSigma = LedgerStateCheckpointCodec.encode(liveSigma.ledgerState().snapshot());
    byte[] freshGov =
        GovStateCheckpointCodec.encode(
            liveGov.govState(),
            liveGov.delegationState(),
            liveGov.snapshotPulserEpoch(),
            liveGov.snapshotPulserRaw());
    boolean sigmaOk = Arrays.equals(freshSigma, validated.checkpoint().sigma());
    boolean govOk = Arrays.equals(freshGov, validated.checkpoint().governance());
    verdict = (sigmaOk && govOk) ? Verdict.MATCH : Verdict.DIVERGED;
    if (sigmaOk && govOk) {
      System.out.printf(
          "✅ #157 VERIFY: at settled slot %d the checkpoint σ + governance are BYTE-EXACT vs the"
              + " fresh fold — a TRUST resume here would be correct (still forging on the fresh"
              + " fold)%n",
          sp.slot());
    } else {
      System.err.printf(
          "🚨 #157 VERIFY DIVERGENCE at settled slot %d — σ match=%b (%d vs %d bytes), gov"
              + " match=%b (%d vs %d bytes). DO NOT enable TRUST mode; the checkpoint resume"
              + " would desync leadership (the #149 wedge). Forging continues on the fresh"
              + " fold.%n",
          sp.slot(),
          sigmaOk,
          freshSigma.length,
          validated.checkpoint().sigma().length,
          govOk,
          freshGov.length,
          validated.checkpoint().governance().length);
    }
  }

  /**
   * The failure path: the cross-check threw before it could establish MATCH or DIVERGED. Sets a
   * dedicated {@link Verdict#ERROR} — never leaves {@link #verdict} at {@link Verdict#PENDING},
   * which a caller could otherwise mistake for "hasn't fired yet" and treat as an unproven-but-not-
   * unsafe state. Loud (stderr, mirrors the DIVERGED banner's severity) because this fires exactly
   * once and is the detector's only remaining chance to be seen: after this call {@link #fired} is
   * permanently {@code true} and {@link #maybeVerify} never re-attempts the comparison.
   *
   * <p>Package-visible so a test can drive this path directly: the comparison it guards is a pure
   * re-encode of already-in-memory, already-validated state, so provoking a genuine throw from it
   * needs a real internal bug rather than any adversarial or malformed input a test could
   * construct. Re-reads {@code validated.settledPoint()} itself (a plain record accessor) rather
   * than taking it as a parameter, so this stays correct however far {@link #maybeVerify}'s try got
   * before throwing.
   */
  void recordError(Throwable cause) {
    verdict = Verdict.ERROR;
    System.err.printf(
        "🚨 #157 VERIFY ERROR at settled slot %d — the cross-check itself failed before it could"
            + " establish MATCH or DIVERGED. This is NOT a clean result: treat it exactly like a"
            + " DIVERGED verdict (TRUST mode must stay OFF) and investigate the cause below;"
            + " forging continues on the fresh fold regardless. Cause: %s%n",
        validated.settledPoint().slot(), cause);
  }
}
