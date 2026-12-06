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

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.LongAdder;

/**
 * Boot-time rebuild of the from-genesis cert / stake / pool state (#117).
 *
 * <p>On a from-genesis node (no Mithril snapshot) {@code FullNodeMain.buildLedgerStateTracker}
 * seeds the {@link LedgerStateTracker} at GENESIS — epoch 0, only the bootstrap pool. But the
 * node's UTxO overlay is <b>durable</b>, so the live follow does not restart from genesis: it
 * RESUMES FROM THE TIP. The tracker is a follow {@link BlockSink}, so it then only ever sees blocks
 * from the resume point forward and <b>never folds the historical pool-registration /
 * stake-delegation certificates</b> (a pool registered tens of thousands of blocks back, e.g.
 * magic-164 epoch 21). The symptom: every pool reads {@code registered=false} / σ=0 in σ-watch
 * ({@code ProducerWiring}), so a from-genesis producer is never VRF-elected and cannot register
 * pools / compute σ live.
 *
 * <p>This driver closes the gap. Before the live follow starts, it replays the local durable chain
 * — the {@link ChainDb}, spanning the settled {@code ImmutableDb} + the volatile fragment — in
 * chain order from the oldest block we hold up to the tip, folding each block through {@link
 * LedgerStateTracker#applyBlock}. It is:
 *
 * <ul>
 *   <li><b>fold-only</b> — the blocks are already settled / trusted in the local store, so there is
 *       no re-validation (no witness / phase-1 / header checks): just the stake / cert fold;
 *   <li><b>CertState-only</b> — it does NOT touch the persisted UTxO overlay (which is already
 *       correct — the resume reconciliation in {@code FullNodeMain} handles it);
 *   <li><b>idempotent per point</b> — {@code applyBlock} skips any block at or before the tracker's
 *       current point, so the live follow re-applying the resume tail does no double-fold.
 * </ul>
 *
 * <p>A true cold from-genesis boot (an empty store) folds nothing and the live follow builds the
 * state forward from origin, exactly as before.
 *
 * <p>The fold path is the production {@code applyBlock} (so Dijkstra arm-8 blocks fold via {@code
 * isParsed}); memory stays bounded because the tracker's rollback journal is capped at {@code k}
 * blocks ({@code LedgerState#enableJournal}), so a {@code ~10^5}-block replay retains only the last
 * {@code k} undo frames, not all of them.
 *
 * <p><b>#193 (RCA #189) — Endorser-Block certs ARE now replayed on boot.</b> The 2-arg {@link
 * #rebuild(ChainDb, LedgerStateTracker)} reads only the ranking-block bytes from the {@link
 * ChainDb} ({@code StoredBlock#body}), so on a Linear Leios net a stake / pool / delegation cert
 * that landed in an <em>Endorser Block</em> (not the RB) is NOT rebuilt by it — the EB tx bodies
 * are not in the ChainDb (whose Leios cert segments hold no txs). This was the #189 defect: because
 * the EB tx bodies were retained only in memory (the live {@code LeiosProducerService#ebTxsBySlot}
 * / {@code LeiosRelayStore#ebTxs} maps), every from-genesis restart dropped all EB-carried
 * delegations → pools read {@code delegators=0 / σ=0} → the node would not VRF-elect them → ~45% of
 * leios forging capacity non-deterministically disabled between restarts. The fix persists those EB
 * tx bodies to a durable, keyed-by-slot sidecar ({@code com.zw3rk.bean.storage.EbTxStore})
 * alongside the ChainDb as the live fold adopts each RB, and the boot path passes {@code
 * ebTxStore::get} to the 3-arg {@code rebuild(ChainDb, LedgerStateTracker, ClosureResolver)} below
 * — so an EB-carried cert is rebuilt deterministically on every restart, exactly as the live
 * follow's 3-arg EB fold (#167, {@code EbFoldingBlockSink} over the tracker) applies it.
 * Preview/Preprod (Conway, non-Leios) are unaffected — no EBs, so the sidecar is off and the boot
 * path stays RB-only.
 */
public final class FromGenesisCertStateReplay {

  /** AD13: replays that stopped early on a refused read or an un-foldable record (never wedge). */
  private static final LongAdder REPLAY_STOPPED = new LongAdder();

  /** AD13: how many rebuilds stopped early since start (monotonic counter). */
  static long replayStoppedCount() {
    return REPLAY_STOPPED.sum();
  }

  private static final System.Logger LOG =
      System.getLogger(FromGenesisCertStateReplay.class.getName());

  /**
   * Emit a progress line every this many folded blocks (a long replay is ~10^5 Dijkstra blocks).
   */
  private static final long PROGRESS_EVERY = 20_000L;

  private FromGenesisCertStateReplay() {}

  /**
   * WS93 diagnostic (default off): a verifier the replay CONSULTS for every certificate it walks,
   * in the fold, while the tracker is in the certificate's epoch, so a journaling verifier records
   * a real verdict for each historical certificate. Observation only: the replay's posture stays
   * accept-all whatever this returns. {@code null} (the default) consults nothing.
   */
  private static volatile EbFoldingBlockSink.CertVerifier replayCertObserver;

  /** Install (or clear, with {@code null}) the {@link #replayCertObserver}. */
  static void setReplayCertObserver(EbFoldingBlockSink.CertVerifier observer) {
    replayCertObserver = observer;
  }

  /**
   * Fold every locally-stored block (oldest → tip) through {@code tracker}, rebuilding the cert /
   * stake / pool state the resuming follow would otherwise miss. Returns the number of blocks
   * folded (0 when the store is empty — a cold from-genesis boot).
   *
   * <p>Iterates by block number across the settled + volatile stores ({@link ChainDb#atNumber}),
   * one read per block. A pure read of the chain store; the live follow has not started, so no
   * concurrent writer touches the tracker.
   */
  public static long rebuild(ChainDb chainDb, LedgerStateTracker tracker) {
    // No EB source: RB-only fold (a non-Leios net; the Leios boot path passes EbTxStore::get to the
    // 3-arg overload — see the #193 note in the class doc). This drops EB-carried certs by design
    // and
    // is only used where there are none (Conway) or in tests pinning the RB-only baseline.
    return rebuild(chainDb, tracker, EbFoldingBlockSink.ClosureResolver.NONE);
  }

  /**
   * As {@link #rebuild(ChainDb, LedgerStateTracker)} but <b>EB-aware</b> (#137): for each replayed
   * ranking block, {@code ebClosure} resolves the transaction bodies of the Endorser Block(s) that
   * RB anchors, and they are folded through {@code tracker}'s 3-arg {@link
   * BlockSink#applyBlock(LedgerPoint, byte[], java.util.List)} — the SAME EB-cert fold the live
   * follow performs via {@link EbFoldingBlockSink}.
   *
   * <p><b>Why.</b> On a Linear Leios net (magic-164) most stake / pool / delegation certs are
   * confirmed inside an EB, not the RB. The RB-only 2-arg rebuild therefore dropped every
   * EB-carried delegation on a warm restart, so a from-genesis producer read {@code σ=0} for those
   * pools (the from-genesis twin of the #167/#173 live-path gaps — the "18 of 20 bean pools carry
   * no σ" symptom). Folding the anchored EB txs here closes that: a pool whose only delegation
   * landed in an EB is credited on boot, exactly as the live follow credits it.
   *
   * <p><b>Boot wiring (#193).</b> This folds the EB txs the resolver supplies. {@code FullNodeMain}
   * backs {@code ebClosure} with {@code EbTxStore::get} — the durable, keyed-by-(announce slot, EB
   * hash) sidecar the live fold writes each adopted RB's EB tx bodies into — so a warm from-genesis
   * restart replays every EB-carried cert from disk (the #193 fix). A <em>cold</em> from-genesis
   * sync (empty sidecar) folds EB certs live as it passes them (#173); a non-Leios net supplies no
   * EB txs, so this reduces to the RB-only fold. This is the boot-path seam EB persistence plugs
   * into.
   */
  public static long rebuild(
      ChainDb chainDb, LedgerStateTracker tracker, EbFoldingBlockSink.ClosureResolver ebClosure) {
    return rebuild(chainDb, tracker, ebClosure, EbFoldingBlockSink.ClosureFetcher.NONE);
  }

  /**
   * As above with the WP9 targeted on-demand closure fetch: a historical CertRB whose closure is
   * missing from the sidecar pulls it from the network mid-replay (depositing at the standard
   * populate point) instead of going straight to the loud body-only skip.
   */
  public static long rebuild(
      ChainDb chainDb,
      LedgerStateTracker tracker,
      EbFoldingBlockSink.ClosureResolver ebClosure,
      EbFoldingBlockSink.ClosureFetcher closureFetcher) {
    return rebuildThrough(chainDb, tracker, ebClosure, closureFetcher);
  }

  /**
   * WS56: the sink a from-genesis rebuild folds into — governance, σ and the RATIFY monitor, in the
   * order the live composite applies them ({@code NodeBootstrap.composeFollowSink}): the monitor's
   * pre-block capture and governance ({@link PreFoldGovernanceSink}), then σ, then the monitor. A
   * from-genesis boot has no one-shot enactor, no protocol-version enactor and no mempool state
   * that σ or governance read, and the UTxO overlay is durable, so those slots are not part of the
   * rebuild.
   *
   * <p>Folding the three together is what makes a warm restart reach the state a cold fold reaches:
   * the deposit returns σ asks for at a boundary, the proposal and committee hot-key prunes, the
   * committee the chain enacted, the parameters RATIFY reads, the enacted major and the monitor's
   * own pulser freezes are all functions of these blocks and of this state (the pulser is part of
   * the epoch state and is re-snapshotted from it at every boundary: cardano-ledger {@code
   * a8202cd7f3} {@code Conway/Rules/Epoch.hs:298-301,376}, {@code Conway/Governance.hs:469-507}).
   * Rebuilt from σ alone, they restarted at genesis on every warm boot (WS52 H1).
   *
   * @param governance the governance tracker, or {@code null}: σ alone, as before
   * @param monitor the RATIFY monitor, or {@code null} when this boot has no RATIFY seed
   */
  static BlockSink stateFold(
      LedgerStateTracker sigma, GovernanceTracker governance, RatifyMonitor monitor) {
    if (governance == null) {
      return sigma;
    }
    List<BlockSink> sinks = new ArrayList<>();
    sinks.add(new PreFoldGovernanceSink(monitor, governance)); // WS94: the tick, monitor or not
    sinks.add(sigma);
    if (monitor != null) {
      sinks.add(monitor);
    }
    return new CompositeBlockSink(sinks);
  }

  /**
   * As {@link #rebuild(ChainDb, LedgerStateTracker, EbFoldingBlockSink.ClosureResolver,
   * EbFoldingBlockSink.ClosureFetcher)} into any sink — the same walk, the same certification-gated
   * EB fold. WS44 uses it for the one-time collateral-fee backfill, whose sink folds a scratch UTxO
   * (which records each block's forfeited collateral) and then σ.
   */
  static long rebuildThrough(
      ChainDb chainDb,
      BlockSink tracker,
      EbFoldingBlockSink.ClosureResolver ebClosure,
      EbFoldingBlockSink.ClosureFetcher closureFetcher) {
    long total = chainDb.size();
    if (total == 0) {
      return 0L; // cold from-genesis boot: nothing to replay; the live follow builds forward
    }
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "↻ from-genesis: rebuilding CertState from the local chain (%d block(s) → tracker)…",
            total));
    long folded = 0L;
    final long started = System.nanoTime();
    // WP7: drive the replay through the SAME certification-gated fold decorator the live follow
    // uses — an EB's txs apply ONLY at the direct-child CertRB (closure then the empty cert
    // block); an announced-but-never-certified EB never touches the state. Historical cert blocks
    // whose closure is missing from the sidecar first try the WP9 targeted network fetch; a
    // genuine miss HOLDS the cert block (CN26, OWNER 2026-12-06: a certifying block is never
    // applied without its closure), so the replay stops with LeiosClosureNotHeldException until
    // the closure is obtainable (the pre-WP7 slot-keyed fold silently applied UNCERTIFIED EBs
    // here, the actual divergence).
    EbFoldingBlockSink certGated =
        new EbFoldingBlockSink(
            tracker,
            ebClosure,
            /* parentAnnouncementFallback= */ null, // the replay walks from the oldest block, so
            // every announcer passes through the registry before its child
            /* closureWaitMillis= */ 0,
            // WP9: a sidecar miss triggers the targeted network fetch mid-replay; a genuine miss
            // holds the cert block (CN26) and the replay stops there.
            closureFetcher);
    // L-CERT: state the certificate posture for this path EXPLICITLY rather than inheriting a
    // default. Before, this sink was constructed and `setCertVerifier` was never called, so it ran
    // on the old accept-all field default — the from-genesis rebuild reconstructed state without
    // ever checking a certificate, silently, with no compiler error and no log line. The default is
    // now NOT_WIRED (⇒ UNVERIFIABLE ⇒ body-only), so leaving it unset would instead change what
    // this replay rebuilds.
    //
    // Accept-all is the RIGHT posture here, and only here, because the input is different: the
    // replay walks bean's OWN ChainDb — blocks bean already accepted and cert-checked on the live
    // follow path — not blocks arriving from the network. The admission boundary is the follow
    // path; re-deriving the historical committee for every epoch of local history to re-check
    // decisions already made would buy nothing.
    //
    // Two limits, stated so nobody has to rediscover them. Blocks accepted BEFORE the live path
    // began verifying were never checked, so a chain built by an older binary carries that gap
    // forward across a rebuild. And this trusts the settled store's integrity, which is S-IMM-CRC
    // (open: no block-hash/body verification in the settled block store).
    final EbFoldingBlockSink.CertVerifier observer = replayCertObserver;
    certGated.setCertVerifier(
        observer == null
            ? EbFoldingBlockSink.CertVerifier.ACCEPT_ALL
            : new EbFoldingBlockSink.CertVerifier() {
              // WS93 diagnostic: consult (journal) the observer, keep the accept-all posture.
              @Override
              public EbFoldingBlockSink.CertVerdict verify(byte[] cert, byte[] parent) {
                return verify(cert, parent, -1);
              }

              @Override
              public EbFoldingBlockSink.CertVerdict verify(
                  byte[] cert, byte[] parent, long parentSlot) {
                observer.verify(cert, parent, parentSlot);
                return EbFoldingBlockSink.CertVerdict.VALID;
              }
            });
    // next(null) yields the oldest block we hold (settled store first, else the volatile fragment);
    // then walk forward by contiguous block number.
    Optional<StoredBlock> cursor = SettledSinkReplay.readOrStop(() -> chainDb.next(null), -1L);
    // STO25-1: refuse to fold a front-pruned suffix onto the genesis seed. When history retention
    // (or a snapshot bootstrap) has removed the genesis prefix, the oldest block we hold has
    // blockNo > 0 and holdsGenesis() is false; folding the surviving tail onto the empty genesis
    // CertState/GovernanceState would silently drop every pre-prune certificate while logging
    // that the state reflects full history. Return 0L and leave the genesis seed untouched, so a
    // warm restart keeps obvious (and re-derivable) genesis state instead of corrupt tail state.
    if (cursor.isPresent() && !startsAtGenesis(cursor.get(), chainDb)) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠ from-genesis: ChainDb does not hold genesis block 0 (earliest blockNo=%d,"
                  + " holdsGenesis=%s) — refusing partial suffix CertState replay",
              cursor.get().blockNo(), chainDb.holdsGenesis()));
      return 0L;
    }
    while (cursor.isPresent()) {
      StoredBlock b = cursor.get();
      LedgerPoint point = new LedgerPoint(b.slotNo(), b.hash());
      // b.body() is the bare cardanoBlock arm — the same bytes the follow feeds applyBlock, which
      // decodes it, skips eras it does not parse (isParsed), and folds Conway + Dijkstra blocks.
      try {
        certGated.applyBlock(point, b.body());
      } catch (com.zw3rk.bean.node.leios.LeiosClosureNotHeldException held) {
        throw held; // CN26: a certifying block without its closure is held, fail-closed by design
      } catch (RuntimeException applyFailed) {
        // AD13: one un-foldable historical record must not wedge the whole boot (as
        // SettledSinkReplay's applyFailed). Stop at the last good point, count it and say so; the
        // caller sees folded < chainDb.size() and does not mark the walk complete.
        REPLAY_STOPPED.increment();
        LOG.log(
            System.Logger.Level.ERROR,
            String.format(
                "⚠ from-genesis: CertState replay stopped at slot %d (block %d) after %d block(s):"
                    + " the state is incomplete from here and is NOT marked complete: %s",
                b.slotNo(), b.blockNo(), folded, applyFailed));
        return folded;
      }
      folded++;
      if (folded % PROGRESS_EVERY == 0) {
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "↻ from-genesis: rebuilding CertState from the local chain: %d/%d block(s)…",
                folded, total));
      }
      final long next = b.blockNo() + 1;
      cursor = SettledSinkReplay.readOrStop(() -> chainDb.atNumber(next), next);
    }
    if (folded < total) {
      // AD13: the store ended (or refused a read, readOrStop logged it) before every block was
      // folded: an incomplete rebuild, counted so it is never mistaken for a full one.
      REPLAY_STOPPED.increment();
    }
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "✓ from-genesis: CertState rebuilt from %d local block(s) in %.1f s — the follow now"
                + " resumes from the tip with pools/σ reflecting full history",
            folded, (System.nanoTime() - started) / 1e9));
    return folded;
  }

  /**
   * Whether the replay may fold {@code chainDb}: it is empty (a cold boot) or it holds the genesis
   * block, so a fold from its oldest block starts from the genesis seed. A front-pruned store is
   * refused by {@link #rebuildThrough} (STO25-1); the parameter-restore authority check
   * ({@link ParamScheduleAuthority}) asks the same question so it cannot disagree with the replay.
   */
  static boolean holdsFromGenesis(ChainDb chainDb) {
    if (chainDb.size() == 0) {
      return true;
    }
    return chainDb.next(null).map(oldest -> startsAtGenesis(oldest, chainDb)).orElse(true);
  }

  private static boolean startsAtGenesis(StoredBlock oldest, ChainDb chainDb) {
    return oldest.blockNo() == 0 && chainDb.holdsGenesis();
  }
}
