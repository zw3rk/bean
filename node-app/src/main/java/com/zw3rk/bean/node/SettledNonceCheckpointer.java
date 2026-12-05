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

import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Maintains the persisted {@link PraosNonceCheckpoint} at the chain store's <b>settled</b> tip —
 * the write side of the #78 fix. It folds the settled (immutable, never-rolled-back) header chain
 * forward from its seed point exactly as {@link PeerHeaderValidator#fastForwardThrough} does — in
 * fact it reuses a {@code PeerHeaderValidator} as the fold engine, so the evolved η is
 * byte-identical to what the per-peer follow validators compute — and after each advance writes the
 * settled tip's {@link PraosNonces}/epoch/op-cert-counter state to disk. On a later resume the
 * per-peer validators seed from that checkpoint instead of re-deriving η from the snapshot over a
 * possibly-gapped chain (which VRF-false-rejects the canonical tip and wedges the follow — the
 * production outage).
 *
 * <p><b>Contiguity guard.</b> The fold starts at the seed point's successor and each block must
 * chain to the previous (its prev-hash == the running cursor hash). If the store's earliest settled
 * block does <em>not</em> descend from the seed point (a stale db vs a swapped-in older snapshot,
 * or a multi-epoch gap), the checkpointer refuses to fold a wrong η and writes <em>no</em>
 * checkpoint — so the resume-time {@link MultiPeerFollower} seed-gap guard fails loud instead of
 * the follow silently wedging on a bogus η.
 *
 * <p>{@link #advance} is called from a single background task, and only ever reads the settled
 * store and folds forward, so it never contends with the volatile fork choice. {@link #advance} and
 * {@link #opcertCountersSnapshot} are both {@code synchronized} against each other — the latter is
 * read from an N2C query thread ({@code GetCBOR(DebugChainDepState)}, e.g. {@code cardano-cli query
 * kes-period-info}), a genuine second thread this class did not originally need to guard against.
 * The lock is cheap here: {@code advance} runs at most every 15s and a query is a rare,
 * human-triggered event, so this is not a hot-path lock (unlike the per-header validation the
 * multi-peer follow's per-peer {@link PeerHeaderValidator}s do, which this class does not touch).
 */
final class SettledNonceCheckpointer {

  private static final HexFormat HEX = HexFormat.of();
  private static final System.Logger LOG =
      System.getLogger(SettledNonceCheckpointer.class.getName());

  /** No-op crypto: {@code fastForwardThrough} never validates, so the fold needs no real crypto. */
  private static final PeerHeaderValidator.HeaderCrypto NO_CRYPTO =
      (rawHeader, epochNonce, sigma, checkLeadership, registeredVrfKeyHash) -> true;

  private final PeerHeaderValidator folder;
  private final Path checkpointFile;

  // The cursor: the last point folded through. Initially the seed point (which may be the unstored
  // snapshot base); after the first advance it is always a stored settled block.
  private byte[] cursorHash;
  private long cursorSlot;
  private long cursorBlockNo; // Long.MIN_VALUE until the first stored block is folded
  private boolean gapReported;

  /**
   * RT2: the checkpoint {@link #advance} last wrote, or {@code null} before the first write. It is
   * the state a restart would seed its per-peer validators from, so the running follower seeds new
   * peers from it too ({@link MultiPeerFollower#setLiveValidatorSeed}). That lets history retention
   * prune below the boot seed without stranding the peers that connect later.
   */
  private volatile PraosNonceCheckpoint latest;

  /** H1: set by {@link #sealAtSettledTip}; from then on {@link #advance} writes nothing. */
  private boolean sealed;

  /**
   * P4a — from-genesis mode: there is NO seed point below the earliest stored block, so the
   * contiguity guard has nothing to check against until the first block is folded. Set only by
   * {@link #fromGenesis}; every snapshot/checkpoint-seeded instance keeps the guard armed from the
   * first block, which is what catches a stale db vs a swapped-in snapshot.
   */
  private boolean awaitingGenesisRoot;

  /**
   * @param seedNonces the Praos nonce state at {@code seedPointHash} (snapshot, or a loaded prior
   *     checkpoint)
   * @param seedEpoch the epoch in force at the seed point
   * @param seedOcert the per-issuer op-cert counters in force at the seed point
   * @param seedPointHash the seed point's block hash (the snapshot base — unstored — or a
   *     checkpoint tip)
   * @param seedBlockNo the seed point's block number, or {@code Long.MIN_VALUE} for the unstored
   *     snapshot base (so the first settled block, at any number, is folded)
   * @param epochs the network epoch schedule
   * @param stabilityWindow the randomness-stabilisation window (slots)
   * @param checkpointFile where the checkpoint sidecar is written
   */
  SettledNonceCheckpointer(
      PraosNonces seedNonces,
      long seedEpoch,
      Map<String, Long> seedOcert,
      byte[] seedPointHash,
      long seedBlockNo,
      EpochSchedule epochs,
      long stabilityWindow,
      Path checkpointFile) {
    this.folder =
        new PeerHeaderValidator(
            seedNonces,
            seedEpoch,
            seedOcert,
            Long.MIN_VALUE, // no snapshot-epoch static-stake leadership — fold never calls crypto
            Map.of(),
            epochs,
            stabilityWindow,
            NO_CRYPTO,
            1);
    this.checkpointFile = checkpointFile;
    this.cursorHash = seedPointHash.clone();
    this.cursorSlot =
        seedEpoch; // overwritten on the first fold; only cursorHash matters until then
    this.cursorBlockNo = seedBlockNo;
  }

  /**
   * P4a — the <b>from-genesis</b> checkpointer: fold the settled chain from η₀ (there is no
   * snapshot and no prior checkpoint to seed from) and persist a {@link PraosNonceCheckpoint} at
   * the settled tip. That checkpoint is the object the per-peer validators must be seeded from:
   * point + Praos nonce state + epoch + op-cert counters <b>at that exact point</b>, anchored at
   * the settled tip which is never rolled back. Seeding them from {@code chainDb.tip()} instead
   * pairs fold-cursor state with a volatile, rollback-able, possibly self-forged point — and {@code
   * PeerHeaderValidator.fastForwardThrough} assumes its state corresponds exactly to its seed point
   * (see {@code lode/plan/leios-fork-recovery.md} §P4).
   *
   * <p>The op-cert baseline is a real one: {@code fastForwardThrough} fills the counters from every
   * folded header, where the from-genesis seed used an empty map.
   */
  static SettledNonceCheckpointer fromGenesis(
      PraosNonces genesisNonces, EpochSchedule epochs, long stabilityWindow, Path checkpointFile) {
    SettledNonceCheckpointer c =
        new SettledNonceCheckpointer(
            genesisNonces,
            0L,
            Map.of(),
            new byte[0], // no seed point exists below genesis
            Long.MIN_VALUE,
            epochs,
            stabilityWindow,
            checkpointFile);
    c.awaitingGenesisRoot = true;
    return c;
  }

  /**
   * Fold any newly-settled blocks (from the cursor to the store's settled tip) into the running
   * Praos state and, if it advanced, rewrite the checkpoint at the new settled tip. Cheap and
   * idempotent: a no-op when nothing settled since the last call. Best-effort — any failure is
   * swallowed (a missing checkpoint only costs the fast-resume, never correctness: the resume falls
   * back to the snapshot seed under the seed-gap guard).
   */
  synchronized void advance(ChainDb chainDb) {
    advance(chainDb, advanceCeiling.getAsLong());
  }

  /**
   * The periodic fold's slot ceiling, read on every {@link #advance(ChainDb)}; no bound by default.
   * With HC21 past points on, the node bounds it by the UTxO sink's anchor-bounded persist point,
   * so η never runs past the block the shutdown can seal (an η already past the ceiling cannot be
   * sealed, and the three shutdown files would then name different blocks).
   */
  private volatile java.util.function.LongSupplier advanceCeiling = () -> Long.MAX_VALUE;

  /** Bound the periodic fold; {@code null} removes the bound. */
  void setAdvanceCeiling(java.util.function.LongSupplier ceiling) {
    this.advanceCeiling = ceiling == null ? () -> Long.MAX_VALUE : ceiling;
  }

  /** As {@link #advance(ChainDb)}, folding no block whose slot is above {@code ceilingSlot}. */
  private void advance(ChainDb chainDb, long ceilingSlot) {
    if (sealed) {
      return; // H1: the shutdown alignment named the final checkpoint; nothing may move it
    }
    try {
      Optional<StoredBlock> settled = chainDb.settledTip();
      if (settled.isEmpty()) {
        return; // nothing settled yet
      }
      long settledNo = settled.get().blockNo();
      if (cursorBlockNo != Long.MIN_VALUE && settledNo <= cursorBlockNo) {
        return; // already checkpointed at or past the settled tip
      }
      // Where the walk starts: the successor of the cursor. When the cursor is the unstored
      // snapshot
      // base, get(cursorHash) is empty and we start at the store's earliest retained block,
      // guarding
      // that it descends from the seed (else a gap — see class doc).
      boolean cursorStored = chainDb.get(cursorHash).isPresent();
      Optional<StoredBlock> cur = cursorStored ? chainDb.next(cursorHash) : chainDb.next(null);
      boolean advanced = false;
      while (cur.isPresent()
          && cur.get().blockNo() <= settledNo
          && cur.get().slotNo() <= ceilingSlot) {
        StoredBlock b = cur.get();
        BlockHeader h = BlockHeader.decode(b.header());
        // Contiguity: every folded block must chain from the cursor. A mismatch at the very first
        // block off the seed is the seed gap (stale db vs snapshot) — refuse and write nothing.
        if (awaitingGenesisRoot) {
          // From genesis the earliest retained block IS the root of everything we can fold; there
          // is no seed below it to chain from. But eta evolves from EVERY block since genesis
          // (TPraos Updn.hs:60), so the root is only valid if it is block 0: a front-pruned store
          // (history retention) would fold a suffix from eta-zero into a wrong eta and replace a
          // correct file. Refuse and write nothing, so any prior checkpoint stays the seed.
          if (b.blockNo() != 0 || !chainDb.holdsGenesis()) {
            if (!gapReported) {
              LOG.log(
                  System.Logger.Level.WARNING,
                  String.format(
                      "[nonce-checkpoint] from-genesis fold refused: the oldest retained block %s"
                          + " (block %d) is not block 0 — a front-pruned store cannot rebuild eta"
                          + " from eta-zero; keeping any existing checkpoint.",
                      HEX.formatHex(b.hash()), b.blockNo()));
              gapReported = true;
            }
            break;
          }
          // Adopt it and arm the guard for every block after.
          awaitingGenesisRoot = false;
        } else if (!Arrays.equals(h.prevHash(), cursorHash)) {
          if (!gapReported) {
            LOG.log(
                System.Logger.Level.WARNING,
                String.format(
                    "[nonce-checkpoint] #78 SEED GAP: settled block %s (slot %d) does not descend"
                        + " from the seed point %s — not writing a checkpoint (a stale db vs"
                        + " snapshot).",
                    HEX.formatHex(b.hash()), b.slotNo(), HEX.formatHex(cursorHash)));
            gapReported = true;
          }
          break;
        }
        // Fold EVERY header the follow path folds. fastForwardThrough itself skips only an
        // un-parsed (pre-Conway) era — Conway AND Dijkstra both carry the Praos header_body and
        // both evolve η (#110). An `isConway()` gate here (written for #78's Conway-only snapshot
        // path) silently stopped the fold at the Conway→Dijkstra hard fork while the cursor below
        // ran on to the settled tip, so the checkpoint's STATE was ~27 epochs behind the POINT it
        // names — and every validator seeded from it rejected the network's next header
        // (HEADER_CRYPTO; the P4a outage, Regression_seed_checkpoint_state_matches_its_
        // point).
        folder.fastForwardThrough(List.of(h));
        if (h.isParsed() && folder.lastFoldedSlot() != b.slotNo()) {
          // Fail closed. The cursor is about to name a block the fold did not account for, so the
          // checkpoint would pair one point with another point's state — the invariant
          // PeerHeaderValidator.fastForwardThrough depends on. Writing nothing costs only the
          // fast-resume; writing this would wedge the follow.
          LOG.log(
              System.Logger.Level.WARNING,
              String.format(
                  "[nonce-checkpoint] STATE/POINT SKEW: settled block %s (slot %d, era %s) was not"
                      + " folded (η is still at slot %d) — not writing a checkpoint whose state"
                      + " does not correspond to its point.",
                  HEX.formatHex(b.hash()),
                  b.slotNo(),
                  h.era().map(Object::toString).orElse("?"),
                  folder.lastFoldedSlot()));
          break;
        }
        cursorHash = b.hash();
        cursorSlot = b.slotNo();
        cursorBlockNo = b.blockNo();
        advanced = true;
        cur = chainDb.next(b.hash());
      }
      if (advanced) {
        PraosNonceCheckpoint written =
            new PraosNonceCheckpoint(
                cursorSlot,
                cursorHash,
                folder.currentEpoch(),
                folder.praosNonces(),
                folder.opcertCountersSnapshot());
        written.writeTo(checkpointFile);
        latest = written; // RT2: only a checkpoint that reached the file seeds live validators
      }
    } catch (RuntimeException best) {
      // Best-effort: a checkpoint is an optimisation, never a correctness dependency.
      LOG.log(System.Logger.Level.WARNING, "[nonce-checkpoint] advance skipped: " + best);
    }
  }

  /**
   * H1: fold to the settled tip, but to no block above {@code ceilingSlot} (the point the UTxO
   * overlay has applied, so the overlay can be persisted at the same block), write the checkpoint
   * there, and stop writing for the rest of the process. Returns the stored block the η file now
   * names, or empty when the file does not name the cursor (nothing settled yet, a gap, or η
   * already past the ceiling). The shutdown hook then persists the UTxO overlay and the settled
   * ledger checkpoint at this same block, so a TRUST restart finds all three at one point ({@code
   * LedgerCheckpointResume.validate} predicates 1 and 3). Without the seal the nonce thread kept
   * rewriting η at a newer settled tip, and a clean stop left the three apart.
   *
   * <p>Round-2 A: an abandoned worker — one the shutdown runner interrupted on the step timeout
   * and which acquires this monitor only afterwards — returns empty without writing. The flag is
   * the runner's abandonment signal (interrupts never arrive here otherwise: this is called only
   * from the hook's seal worker); writing then would be the third file at a third point.
   */
  synchronized Optional<StoredBlock> sealAtSettledTip(ChainDb chainDb, long ceilingSlot) {
    if (Thread.currentThread().isInterrupted()) {
      // Round-2 A: this worker was abandoned — the shutdown runner interrupts a seal worker it
      // times out on the 30 s bound (see FullNodeMain.runBoundedShutdownSteps), and an interrupt
      // does not free a thread parked on this monitor entry, so it can arrive here only after
      // the overlay/ledger steps already ran past it (skipping their re-writes, keeping the
      // on-disk bundle the aligned 60 s one). Writing η now would move the third file alone and
      // refuse the next boot's TRUST resume — abandon the write. sealed is still set: the seal
      // window is over and nothing may move η afterwards (the nonce thread's final flush at
      // MultiPeerFollowBoot:913 is a no-op from here on).
      sealed = true;
      return Optional.empty();
    }
    advance(chainDb, ceilingSlot);
    sealed = true;
    if (cursorBlockNo == Long.MIN_VALUE || cursorSlot > ceilingSlot) {
      return Optional.empty(); // nothing folded yet, or η already past what the overlay applied
    }
    Optional<PraosNonceCheckpoint> onDisk = PraosNonceCheckpoint.readFrom(checkpointFile);
    if (onDisk.isEmpty()
        || onDisk.get().slot() != cursorSlot
        || !Arrays.equals(onDisk.get().hash(), cursorHash)) {
      return Optional.empty();
    }
    return chainDb.get(cursorHash);
  }

  /** The checkpoint {@link #advance} last wrote in this process, if any (RT2). */
  Optional<PraosNonceCheckpoint> latestCheckpoint() {
    return Optional.ofNullable(latest);
  }

  /**
   * A snapshot of the per-issuer op-cert counters folded so far — bean's real, current {@code
   * ocertCounters} for the SETTLED (never-rolled-back) chain, the same map {@link #advance}
   * persists into the {@link PraosNonceCheckpoint}. The source {@code FullNodeMain#followMultiPeer}
   * binds into the N2C query surface (see class doc for the synchronization note).
   */
  synchronized Map<String, Long> opcertCountersSnapshot() {
    return folder.opcertCountersSnapshot();
  }

  /**
   * A snapshot of the Praos nonce state folded so far — bean's real, current nonces for the
   * SETTLED (never-rolled-back) chain ({@code epoch} seeds {@code mkInputVRF} for leadership
   * this epoch). Bound into the N2C query surface next to {@link #opcertCountersSnapshot} (same
   * synchronization note in the class doc) so {@code query leadership-schedule --current} reads
   * the chain's actual epoch nonce instead of a placeholder.
   */
  synchronized PraosNonces praosNoncesSnapshot() {
    return folder.praosNonces();
  }

  /**
   * The epoch the settled fold has reached — the epoch {@link #praosNoncesSnapshot} belongs to.
   * Read by the tag-13 settled-lag guard ({@code MultiPeerFollowBoot#tipAlignedNonces}): for the
   * first k blocks of each epoch the settled tip is still in the old epoch while the selected
   * chain (and GetEpochNo) has moved on, and serving the old η then prints a wrong slot list.
   * Same lock as the snapshot so the epoch and the nonces cannot straddle an advance.
   */
  synchronized long settledEpoch() {
    return folder.currentEpoch();
  }
}
