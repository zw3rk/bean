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

import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.consensus.HeaderValidator;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.ProtocolViolationType;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;

/**
 * A <b>per-candidate, rollback-able, enforce-mode</b> Praos header validator — the verifier each
 * peer's {@link CandidateFragment} uses so bean's multi-peer fork choice ({@link
 * MultiPeerFollower}) only ever compares <em>validated</em> chains. It is the multi-peer
 * counterpart of {@link HeaderMonitor}, with three deliberate differences:
 *
 * <ul>
 *   <li><b>Enforce, not monitor.</b> {@link #verify} returns {@code false} on any failed check (the
 *       fragment rejects the header and the peer is flagged), rather than logging and continuing —
 *       a candidate must be trustworthy before it can win selection.
 *   <li><b>Per-candidate state.</b> Each peer owns its own validator, so its Praos nonce evolves
 *       along <em>that peer's</em> chain. Sharing one {@code HeaderMonitor} across divergent
 *       candidates would corrupt its nonce/opcert state — the exact reason {@code HeaderMonitor}
 *       cannot be the per-peer verifier as-is.
 *   <li><b>Rollback.</b> A peer's RollBackward truncates its fragment <em>and</em> rewinds this
 *       validator's nonce/epoch/opcert state to the same point ({@link #rollbackTo}), via a bounded
 *       undo-log — so a peer that forks does not leave the validator's nonce mis-evolved.
 * </ul>
 *
 * <p>Validation reproduces {@code HeaderMonitor}'s checks against the live-verified Praos rules:
 * the operational-cert / KES-signature / VRF-certificate crypto chain with the evolved epoch nonce
 * (always), the opcert-counter rule {@code m ≤ n ≤ m+1} (CONS-5), and the leader-stake threshold
 * only where the per-epoch stake distribution is exact (the snapshot epoch, for a known issuer).
 * The crypto step is injected ({@link HeaderCrypto}) so the nonce/epoch/opcert/rollback machinery
 * is unit-testable without forging real KES/VRF signatures; production wires {@link
 * HeaderValidator#verify} via {@link #forSnapshot}.
 *
 * <p>A fresh validator is seeded at the snapshot's nonce/epoch/opcert state; {@link
 * #fastForwardThrough} evolves it through already-trusted on-chain headers (snapshot → the peer's
 * intersection) without re-validating, so it is current at the fragment's anchor before validating
 * the candidate suffix. Not thread-safe by sharing: each peer's validator lives on that peer's
 * thread; the follower coordinates its rollback with the fragment under the selection monitor.
 */
public final class PeerHeaderValidator implements CandidateFragment.HeaderVerifier {

  /** The injected crypto chain: ocert + KES + VRF cert, with the leader threshold when asked. */
  @FunctionalInterface
  public interface HeaderCrypto {
    boolean verify(byte[] rawConwayHeader, byte[] epochNonce, Ratio sigma, boolean checkLeadership);
  }

  /** One admitted header's undo record: the pre-apply state to restore on rollback. */
  private record Step(
      long slot,
      PraosNonces prevNonces,
      long prevEpoch,
      String issuerHex,
      boolean hadPrevCounter,
      long prevCounter) {}

  private static final HexFormat HEX = HexFormat.of();

  /**
   * #149 diagnostic: with {@code -Dcardano.bean.header.diag=true}, name the failing check
   * (opcert-counter vs the injected crypto chain) and the σ/η/counter inputs on a reject — so a
   * false-reject of a canonical block (which bans every peer and wedges the multi-peer follow) is
   * attributable. Pairs with {@code HeaderValidator}'s sub-check log. Off by default.
   */
  private static final boolean DIAG = Boolean.getBoolean("cardano.bean.header.diag");

  /**
   * #156 interim kill-switch: {@code -Dcardano.bean.peer.leadership.off=true} disables the
   * leader-stake threshold in the multi-peer follow (the ocert/KES/VRF chain still runs). The σ
   * pipeline currently computes a wrong, non-deterministic stake total (the #156 self-frozen-mark
   * drift), so the threshold only false-rejects canonical blocks and wedges the follow — it
   * protects nothing on a broken σ. Lets the producer catch up + forge while #156 is fixed;
   * re-enable once the σ total matches the canonical active stake. Default ON (enforce).
   *
   * <p>One cause of that wrong total is now fixed (σ-6: POOLREAP left the delegations of a reaped
   * pool in the live map, inflating {@code totalActiveStake} and lowering <b>every</b> pool's σ —
   * see {@code LedgerState.clearDelegationsTo} and lode/research/consensus/sigma-drift-saga.md
   * §σ-6). It is <em>not</em> yet established that it was the only cause: the mainnet/preprod
   * wedges were cleared by this switch, never by an {@code [hdr-diag]} capture, because the switch
   * short-circuits the reject before the diagnostic can print. The evidence gate and the
   * monitor-then-enforce sequence for removing this flag in production are in
   * lode/plan/leadership-enforcement-flip.md — do not flip a live network on this comment alone.
   */
  private static final boolean ENFORCE_LEADERSHIP =
      !Boolean.getBoolean("cardano.bean.peer.leadership.off");

  private final long snapshotEpoch;
  private final Map<String, PoolDistribution.PoolStake> stakeByPoolId;
  private final EpochSchedule epochs;
  private final long randomnessStabilisationWindow;
  private final HeaderCrypto crypto;
  private final int maxHistory;

  private PraosNonces nonces;
  private long currentEpoch;
  private final Map<String, Long> opcertCounters;
  private final Deque<Step> steps = new ArrayDeque<>();

  /**
   * The slot of the last header folded into {@link #nonces} — the per-slot idempotency guard,
   * mirroring {@link HeaderMonitor}. The multi-peer follow can re-deliver a header already folded
   * (catch-up→live overlap, batch re-fetch, a roll-forward over already-seen blocks); re-folding
   * would <b>double-count</b> its VRF contribution into the evolving/candidate nonce and corrupt
   * the next self-evolved epoch nonce η (the live G1 keystone class — the HeaderMonitor already
   * guards it). {@link #foldBlock} skips a header at or before this slot; {@link #rollbackTo}
   * rewinds it to the rollback point so the re-adopted fork tail folds again.
   * Follow-thread-confined.
   */
  private long lastFoldedSlot = Long.MIN_VALUE;

  /**
   * The live per-epoch stake-pool distribution (the shared ledger-state tracker), preferred over
   * the static snapshot distribution past the snapshot epoch (G1b). Shared across peers'
   * validators: the leadership σ for epoch E is the set/mark snapshot frozen ~1 epoch earlier,
   * identical across the short (≤k) candidate forks the multi-peer follow compares, so the
   * adopted-chain tracker's per-epoch distribution is the correct σ for any peer's candidate header
   * in that epoch. Empty until wired (then leadership outside the snapshot epoch is deferred, the
   * prior behaviour).
   */
  private Optional<PoolDistributionSource> liveDistribution = Optional.empty();

  /** Wire the live per-epoch stake distribution (the ledger-state tracker). Call after seeding. */
  public void setLiveDistribution(PoolDistributionSource source) {
    this.liveDistribution = Optional.ofNullable(source);
  }

  /**
   * Where an inbound header that fails crypto validation is logged + counted — attributed to the
   * issuing pool (the only peer identity at the header layer). The owner directive: a KES / VRF /
   * op-cert failure on a peer's header is attributable even with the {@code DIAG} trace off, so the
   * adversary's action is visible and the peer de-peerable. Defaults to the process-wide sink.
   */
  private ProtocolViolationLog violations = ProtocolViolationLog.shared();

  /** Route header-crypto rejections through {@code violations} (defaults to the shared sink). */
  public void setViolationLog(ProtocolViolationLog violations) {
    this.violations = violations;
  }

  PeerHeaderValidator(
      PraosNonces seedNonces,
      long seedEpoch,
      Map<String, Long> seedOcertCounters,
      long snapshotEpoch,
      Map<String, PoolDistribution.PoolStake> stakeByPoolId,
      EpochSchedule epochs,
      long randomnessStabilisationWindow,
      HeaderCrypto crypto,
      int maxHistory) {
    this.nonces = seedNonces;
    this.currentEpoch = seedEpoch;
    this.opcertCounters = new HashMap<>(seedOcertCounters); // a private, per-peer copy
    this.snapshotEpoch = snapshotEpoch;
    this.stakeByPoolId = stakeByPoolId;
    this.epochs = epochs;
    this.randomnessStabilisationWindow = randomnessStabilisationWindow;
    this.crypto = crypto;
    this.maxHistory = maxHistory;
  }

  /**
   * Build a production validator seeded from a snapshot, wiring {@link HeaderValidator#verify} as
   * the crypto chain. {@code stakeByPoolId} is derived from {@code poolDistr} once.
   */
  public static PeerHeaderValidator forSnapshot(
      PraosNonces seedNonces,
      long seedEpoch,
      Map<String, Long> seedOcertCounters,
      long snapshotEpoch,
      PoolDistribution poolDistr,
      EpochSchedule epochs,
      Ratio activeSlotCoeff,
      long randomnessStabilisationWindow,
      long slotsPerKesPeriod,
      int maxKesEvolutions,
      int maxHistory) {
    Map<String, PoolDistribution.PoolStake> byPool = new HashMap<>();
    for (PoolDistribution.PoolStake p : poolDistr.pools()) {
      byPool.put(HEX.formatHex(p.poolId()), p);
    }
    HeaderCrypto crypto =
        (rawHeader, epochNonce, sigma, checkLeadership) ->
            HeaderValidator.verify(
                rawHeader,
                epochNonce,
                sigma,
                activeSlotCoeff,
                slotsPerKesPeriod,
                maxKesEvolutions,
                checkLeadership);
    return new PeerHeaderValidator(
        seedNonces,
        seedEpoch,
        seedOcertCounters,
        snapshotEpoch,
        byPool,
        epochs,
        randomnessStabilisationWindow,
        crypto,
        maxHistory);
  }

  /**
   * Evolve the validator through {@code trustedHeaders} (already-adopted on-chain blocks from the
   * snapshot to the peer's intersection) <em>without</em> re-validating them — they are already on
   * our chain. This brings the nonce/epoch/opcert state current at the fragment's anchor, the floor
   * below which we never roll back. Must be called before any {@link #verify}.
   */
  public void fastForwardThrough(Iterable<BlockHeader> trustedHeaders) {
    for (BlockHeader h : trustedHeaders) {
      if (!h.isParsed()) {
        continue; // skip only unparsed (pre-Conway) eras; Conway AND Dijkstra fold into η/σ state
      }
      tickTo(epochs.epochOf(h.slot()));
      opcertCounters.put(HEX.formatHex(h.issuerVkeyHash()), h.opcertCounter());
      foldBlock(h);
    }
  }

  @Override
  public boolean verify(BlockHeader header) {
    if (!header.isParsed()) {
      return false; // reject only unparsed (pre-Conway) eras
    }
    // Conway AND Dijkstra share the 10-field Praos header layout, so the VRF/KES/opcert/leadership
    // checks below are era-agnostic. Gating on isConway() here rejected every Dijkstra header, so
    // on
    // the pv-12 Musashi net the per-peer fragment never extended and the multi-peer follow adopted
    // nothing (the committed tip froze; the single-peer HeaderMonitor is monitor-only so it did not
    // regress). #110.
    long slot = header.slot();
    String issuerHex = HEX.formatHex(header.issuerVkeyHash());
    long counter = header.opcertCounter();

    // Capture the pre-apply state for the undo-log, then tick to the header's epoch (the VRF check
    // needs the right epoch nonce).
    PraosNonces prevNonces = nonces;
    long prevEpoch = currentEpoch;
    tickTo(epochs.epochOf(slot));

    // CONS-5: the operational-cert counter must satisfy m ≤ n ≤ m+1 against this issuer's last
    // counter (a smaller n is a replayed/rotated-out KES key; a larger one skips ahead).
    Long m = opcertCounters.get(issuerHex);
    boolean opcertOk = m == null || (counter >= m && counter <= m + 1);

    // Leadership (σ): prefer the live per-epoch distribution (maintained past the snapshot epoch,
    // G1b); fall back to the static snapshot distribution (snapshot epoch only) when unwired or
    // unanswered for this epoch. An issuer absent from the in-force distribution has σ = 0 → the
    // σ-independent crypto chain is verified with the evolved nonce.
    PoolDistribution.PoolStake stake = null;
    Optional<PoolDistribution> livePd =
        liveDistribution.flatMap(src -> src.poolDistributionForEpoch(currentEpoch));
    if (livePd.isPresent()) {
      for (PoolDistribution.PoolStake p : livePd.get().pools()) {
        if (HEX.formatHex(p.poolId()).equals(issuerHex)) {
          stake = p;
          break;
        }
      }
    } else if (currentEpoch == snapshotEpoch) {
      stake = stakeByPoolId.get(issuerHex);
    }
    // #149: assert the leader-stake threshold only when this epoch's σ is SETTLED + immutable. The
    // header-first follow can reach an epoch's headers before the ledger settles that epoch's stake
    // snapshot (a fresh `mark` a reorg could re-freeze — the #35 "self-frozen mark drops
    // delegations" class); asserting leadership on it false-rejects canonical blocks and wedges the
    // follow (lode/research/consensus). Beyond the source's settled frontier we verify only the
    // σ-independent ocert/KES/VRF chain — leadership is re-asserted at the live tip, where the
    // frontier always covers the current epoch. Static/snapshot sources default to MAX_VALUE (no
    // fold race ⇒ always assert). The read is race-free: leadership is judged only against a σ the
    // frontier has proven immutable. See PoolDistributionSource#leadershipSettledEpoch.
    long settledFrontier =
        liveDistribution.map(PoolDistributionSource::leadershipSettledEpoch).orElse(Long.MAX_VALUE);
    boolean checkLeadership =
        ENFORCE_LEADERSHIP && stake != null && currentEpoch <= settledFrontier;
    Ratio sigma =
        stake != null ? Ratio.of(stake.stakeNumerator(), stake.stakeDenominator()) : Ratio.ZERO;
    boolean cryptoOk =
        crypto.verify(header.rawHeader(), nonces.epoch().value(), sigma, checkLeadership);

    if (!opcertOk || !cryptoOk) {
      // Attribute the crypto failure to the issuing pool (the header-layer peer identity) so it is
      // logged + counted regardless of the DIAG trace — the owner directive. The detail names the
      // failed check: the operational-cert counter rule, or the KES/VRF/op-cert crypto chain.
      String failed =
          !opcertOk && !cryptoOk
              ? "opcert-counter + crypto-chain"
              : !opcertOk ? "opcert-counter (CONS-5)" : "KES/VRF/op-cert crypto chain";
      violations.record(
          new ProtocolViolation(
              "issuer:" + issuerHex,
              ProtocolViolationType.HEADER_CRYPTO,
              "header slot " + slot + " failed " + failed));
      if (DIAG) {
        byte[] eta = nonces.epoch().value();
        long srcEpoch =
            liveDistribution.map(PoolDistributionSource::currentEpoch).orElse(Long.MIN_VALUE);
        String snap =
            srcEpoch == Long.MIN_VALUE
                ? "?"
                : currentEpoch == srcEpoch ? "set" : currentEpoch == srcEpoch + 1 ? "mark" : "none";
        System.err.printf(
            "[hdr-diag] peer-validator REJECT slot %d issuer %s… counter %d (recorded m=%s):"
                + " opcertOk=%b cryptoOk=%b | σ=%s leadershipChecked=%b (snap=%s headerEpoch=%d"
                + " ledgerEpoch=%d settledFrontier=%d) η=%s…%n",
            slot,
            issuerHex.substring(0, Math.min(12, issuerHex.length())),
            counter,
            m == null ? "none" : Long.toString(m),
            opcertOk,
            cryptoOk,
            sigma,
            checkLeadership,
            snap,
            currentEpoch,
            srcEpoch,
            settledFrontier,
            HEX.formatHex(eta, 0, Math.min(8, eta.length)));
      }
      nonces = prevNonces; // a rejected header must not advance the nonce
      currentEpoch = prevEpoch;
      return false;
    }

    // Admit: advance the opcert counter, fold the block into the nonce, and record the undo step.
    opcertCounters.put(issuerHex, counter);
    foldBlock(header);
    steps.addLast(new Step(slot, prevNonces, prevEpoch, issuerHex, m != null, m == null ? 0L : m));
    while (steps.size() > maxHistory) {
      steps.removeFirst(); // drop the oldest; reorgs never roll back past k
    }
    return true;
  }

  /**
   * Rewind the validator to {@code pointSlot} (the common ancestor of a peer's RollBackward),
   * undoing every header strictly after it — the nonce/epoch/opcert state is restored exactly as of
   * that point. Call alongside {@link CandidateFragment#rollback}.
   */
  public void rollbackTo(long pointSlot) {
    while (!steps.isEmpty() && steps.peekLast().slot() > pointSlot) {
      Step s = steps.removeLast();
      nonces = s.prevNonces();
      currentEpoch = s.prevEpoch();
      if (s.hadPrevCounter()) {
        opcertCounters.put(s.issuerHex(), s.prevCounter());
      } else {
        opcertCounters.remove(s.issuerHex());
      }
    }
    // Rewind the idempotency cursor to the rollback point (always a folded block on the shared
    // chain, never below the fast-forward floor): a header on the re-adopted fork at a slot > this
    // must fold again, so the guard must not still hold the pre-rollback tip slot.
    if (lastFoldedSlot > pointSlot) {
      lastFoldedSlot = pointSlot;
    }
  }

  /** Advance the maintained nonce across any epoch boundaries up to {@code epoch}. */
  private void tickTo(long epoch) {
    while (currentEpoch < epoch) {
      nonces = nonces.tickEpoch();
      currentEpoch++;
    }
  }

  /** Fold one block's VRF output + lab nonce into the evolving/candidate nonce. */
  private void foldBlock(BlockHeader header) {
    // Idempotency guard: a re-delivered header (catch-up→live overlap, batch re-fetch, roll-forward
    // over already-seen blocks) at or before the last folded slot must NOT re-fold —
    // double-counting
    // its VRF contribution corrupts the next self-evolved epoch nonce η (mirrors HeaderMonitor).
    // The
    // block was already folded on its first delivery; verify's opcert/undo bookkeeping is a no-op
    // for the duplicate (its recorded prev-nonce equals the unchanged current nonce).
    if (header.slot() <= lastFoldedSlot) {
      return;
    }
    // The lab nonce is the header's PREV-hash (the parent's hash) cast directly to a nonce —
    // ouroboros-consensus reupdateChainDepState: praosStateLabNonce = prevHashToNonce(hvPrevHash
    // b),
    // NOT this header's own hash (the genesis successor's empty prev-hash → the neutral nonce). lab
    // becomes the next epoch boundary's lastEpochBlock, so using the own hash here off-set every
    // self-computed epoch nonce by one block (the same bug HeaderMonitor fixed; the constant-hash
    // test fixture masked it here). See lode/research/crypto/praos-nonce.md.
    byte[] prev = header.prevHash();
    Nonce labNonce = (prev == null || prev.length == 0) ? Nonce.NEUTRAL : new Nonce(prev);
    nonces =
        nonces.applyBlock(
            header.vrfOutput(),
            labNonce,
            header.slot(),
            epochs.firstSlotOf(currentEpoch + 1),
            randomnessStabilisationWindow);
    lastFoldedSlot = header.slot();
  }

  /**
   * The slot of the highest header folded into η so far ({@link Long#MIN_VALUE} before any fold) —
   * the idempotency-guard cursor. Read by {@link MultiPeerFollower} to assert a fast-forward fold
   * actually reached its anchor (a truncated fold = a store gap, not a valid seed).
   */
  long lastFoldedSlot() {
    return lastFoldedSlot;
  }

  /**
   * The current epoch nonce η this validator has evolved to (folding every header of its
   * candidate). After the cross-peer fork choice adopts this peer's run, this is the selected
   * chain's η — the follower publishes it to the producer (see {@link LiveEpochNonce}). The
   * returned array is the internal reference; callers must not mutate it. Also used by tests.
   */
  byte[] epochNonce() {
    return nonces.epoch().value();
  }

  /**
   * The η projected for the <b>next</b> epoch (candidate ⭒ last-epoch-block). Determined once the
   * chain is past the randomness-stabilisation window; used to compute the upcoming epoch's
   * leadership schedule from the live state (see {@code LeadershipScheduleEmitter}).
   */
  byte[] nextEpochNonce() {
    return nonces.nextEpochNonce().value();
  }

  /** The epoch this validator's candidate tip is in (pairs with {@link #epochNonce()}). */
  long currentEpoch() {
    return currentEpoch;
  }

  /**
   * The full Praos nonce state this validator has evolved to — the whole {@link PraosNonces} tuple
   * (epoch/evolving/candidate/lab/lastEpochBlock), not just the epoch nonce {@link #epochNonce()}
   * exposes. Persisted (with {@link #currentEpoch()} + {@link #opcertCountersSnapshot()} + the tip
   * point) as a {@link PraosNonceCheckpoint} so a resume seeds a fresh validator at the tip's
   * ACTUAL state — the #78 fix — instead of re-deriving it from the snapshot over a multi-epoch
   * gap. {@code PraosNonces} is an immutable record (its {@code Nonce}s defensively copy), so this
   * shares no mutable state.
   */
  PraosNonces praosNonces() {
    return nonces;
  }

  /**
   * A snapshot copy of this validator's per-issuer operational-cert counters — the CONS-5 baseline,
   * carried in a {@link PraosNonceCheckpoint} so a resumed validator enforces {@code m ≤ n ≤ m+1}
   * against the counters in force at the checkpoint point rather than the (stale) snapshot's.
   */
  Map<String, Long> opcertCountersSnapshot() {
    return new HashMap<>(opcertCounters);
  }
}
