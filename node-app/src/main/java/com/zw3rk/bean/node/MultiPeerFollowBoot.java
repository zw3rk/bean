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

import static com.zw3rk.bean.node.FullNodeMain.checkpointStateMatchesPoint;
import static com.zw3rk.bean.node.FullNodeMain.followEpochSchedule;
import static com.zw3rk.bean.node.FullNodeMain.networkSystemStart;
import static com.zw3rk.bean.node.FullNodeMain.resumableCheckpoint;
import static com.zw3rk.bean.node.GovernanceBoot.enactedProtocolMajor;
import static com.zw3rk.bean.node.GovernanceBoot.maxBlockHeaderSize;

import com.zw3rk.bean.consensus.MultiPeerSelection;
import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.StrictWireValidation;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.protocols.PendingHeaderBuffer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import com.zw3rk.bean.node.localclient.ChainNodeQueryState;
import com.zw3rk.bean.node.localclient.SnapshotNodeQueryState;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.node.relay.TentativeHeaderPipelining;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.LongFunction;

/**
 * The multi-peer follow stage of {@link FullNodeMain}: builds and runs the {@link
 * MultiPeerFollower} over the configured peers.
 *
 * <p>ARCH-GOD: moved verbatim out of {@code FullNodeMain} (a pure move; no behaviour change). The
 * logger keeps {@code FullNodeMain}'s name so the log lines are unchanged.
 */
final class MultiPeerFollowBoot {

  // The logger keeps FullNodeMain's name so every moved log line reads exactly as before.
  private static final System.Logger LOG = System.getLogger(FullNodeMain.class.getName());

  private MultiPeerFollowBoot() {}

  /**
   * AR4-02: the receive-side body-size ceiling from the served (enactment-tracked) pparams. A
   * memoized supplier re-parses only when the served CBOR changes (Enact rewrites it), so the
   * per-block cost is a reference compare. 0 (unwired query state) leaves the ceiling disabled. One
   * source for the follower and for the settled catch-up stage (review R7).
   */
  static java.util.function.LongSupplier maxBlockBodySizeSource(SnapshotNodeQueryState qs) {
    return new java.util.function.LongSupplier() {
      private byte[] cachedCbor;
      private long cachedMax;

      @Override
      public synchronized long getAsLong() {
        byte[] cbor = qs.protocolParametersCbor();
        if (cbor == null) {
          return 0;
        }
        if (cbor != cachedCbor) {
          try {
            cachedMax =
                com.zw3rk.bean.ledger.conway.SnapshotLoader.protocolParamsFromArray(cbor)
                    .maxBlockBodySize();
          } catch (RuntimeException e) {
            cachedMax = 0; // unparsable ⇒ do not enforce (never wedge the follow)
          }
          cachedCbor = cbor;
        }
        return cachedMax;
      }
    };
  }

  /**
   * R6/F2: the tag-13 (GetCBOR DebugChainDepState) settled-lag guard. The settled checkpointer
   * folds only to the settled tip — k blocks behind — so for the first k blocks of each epoch it
   * still serves η<sub>N</sub> while GetEpochNo (read off the live tip) already says N+1, and
   * {@code cardano-cli --current} then prints a WRONG slot list (before the checkpointer binding,
   * tag-13 answered NeutralNonce and the CLI refused — safe). The supplier serves the settled
   * nonces only while the settled fold's epoch still matches the chain tip's epoch — the same
   * {@code epochOf(chainDb tip slot)} quantity GetEpochNo computes; on a mismatch it answers {@code
   * null} (NeutralNonce ⇒ the CLI refuses, the pre-binding safe behaviour) instead of a stale η.
   * The comparison is against the chain tip, not the first adoption: between the stage-12 bind and
   * the first adoption a restart in the first k blocks of an epoch would otherwise serve
   * η<sub>N</sub> against GetEpochNo N+1 for those seconds. An unreadable tip (empty store, {@code
   * Long.MIN_VALUE}) refuses too — fail-closed.
   */
  static java.util.function.Supplier<PraosNonces> tipAlignedNonces(
      java.util.function.Supplier<PraosNonces> settledNonces,
      java.util.function.LongSupplier settledEpoch,
      java.util.function.LongSupplier tipEpoch) {
    return () -> settledEpoch.getAsLong() == tipEpoch.getAsLong() ? settledNonces.get() : null;
  }

  /**
   * CON12-2: the slot-aware receive-side body-size ceiling for the multi-peer follow: the {@code
   * maxBlockBodySize} bound in force at the candidate block's slot (like single-peer {@code
   * NodeFollower}'s {@code maxBlockBodySizeAt}), so a block in a new epoch after an enacted {@code
   * maxBlockBodySize} increase is checked against the new bound. Falls back to the live tip's bound
   * when no validator is wired or it reports no bound ({@code <= 0}).
   */
  static java.util.function.LongUnaryOperator maxBlockBodySizeForSlotSource(
      SnapshotNodeQueryState qs, BlockValidator blockValidator) {
    java.util.function.LongSupplier tip = maxBlockBodySizeSource(qs);
    return slot -> {
      if (blockValidator != null) {
        long atSlot;
        try {
          atSlot = blockValidator.maxBlockBodySizeAt(slot);
        } catch (RuntimeException unreadable) {
          atSlot = 0; // unparsable ⇒ do not enforce a half-read bound (never wedge the follow)
        }
        if (atSlot > 0) {
          return atSlot;
        }
      }
      return tip.getAsLong();
    };
  }

  /**
   * The per-peer header validator exactly as a follow validator is built: {@link
   * PeerHeaderValidator#forSnapshot} over the seed, with the live distribution and, when the N2C
   * query state is bound, the enacted protocol major. One construction site for the follower and
   * for the settled catch-up stage (review R7).
   */
  static java.util.function.Supplier<PeerHeaderValidator> validatorFactory(
      PraosNonces seedNonces,
      long seedEpoch,
      Map<String, Long> seedOcert,
      long leadershipGateEpoch,
      PoolDistribution poolDistr,
      EpochSchedule epochs,
      PraosParams praos,
      PoolDistributionSource liveDistribution,
      SnapshotNodeQueryState snapshotQueryStateForOcert) {
    return validatorFactory(
        seedNonces,
        seedEpoch,
        seedOcert,
        leadershipGateEpoch,
        poolDistr,
        epochs,
        praos,
        liveDistribution,
        snapshotQueryStateForOcert,
        null);
  }

  /**
   * As above, with the header VRF-key binding posture resolved once at boot ({@code null} is
   * enforce).
   */
  static java.util.function.Supplier<PeerHeaderValidator> validatorFactory(
      PraosNonces seedNonces,
      long seedEpoch,
      Map<String, Long> seedOcert,
      long leadershipGateEpoch,
      PoolDistribution poolDistr,
      EpochSchedule epochs,
      PraosParams praos,
      PoolDistributionSource liveDistribution,
      SnapshotNodeQueryState snapshotQueryStateForOcert,
      com.zw3rk.bean.consensus.VrfKeyBinding vrfKeyBinding) {
    return validatorFactory(
        seedNonces,
        seedEpoch,
        seedOcert,
        leadershipGateEpoch,
        poolDistr,
        epochs,
        praos,
        liveDistribution,
        snapshotQueryStateForOcert,
        vrfKeyBinding,
        null);
  }

  /**
   * As above, with the Leios parameters in force per epoch. A null schedule leaves {@code
   * leiosParamsAt} null. Under the W41 header rules {@link #followMultiPeer} refuses to dial, and a
   * header that still reaches {@code verify} is refused without a {@code HEADER_CRYPTO} record
   * ({@code PARAMETERS_UNKNOWN} is this node's missing schedule). Production passes {@code
   * BootConfig.leiosParamsForEpoch()}, the schedule {@link LeiosBootWiring#leiosScheduleFor} built
   * from {@code dijkstra-genesis.json}.
   */
  static java.util.function.Supplier<PeerHeaderValidator> validatorFactory(
      PraosNonces seedNonces,
      long seedEpoch,
      Map<String, Long> seedOcert,
      long leadershipGateEpoch,
      PoolDistribution poolDistr,
      EpochSchedule epochs,
      PraosParams praos,
      PoolDistributionSource liveDistribution,
      SnapshotNodeQueryState snapshotQueryStateForOcert,
      com.zw3rk.bean.consensus.VrfKeyBinding vrfKeyBinding,
      LongFunction<LeiosParams> leiosParamsForEpoch) {
    return validatorFactory(
        seedNonces,
        seedEpoch,
        seedOcert,
        leadershipGateEpoch,
        poolDistr,
        epochs,
        praos,
        liveDistribution,
        snapshotQueryStateForOcert,
        null,
        vrfKeyBinding,
        leiosParamsForEpoch);
  }

  /**
   * As above, with the snapshot-less boot's header-envelope sources (ZD58): when there is no
   * snapshot query state, K-OBSOLETE and HDR27-1 are armed from the sources the from-genesis
   * parameter follower bound into {@code chainQueryState} ({@link LedgerStage#armHeaderEnvelope});
   * unbound, they stay unarmed, as before.
   */
  static java.util.function.Supplier<PeerHeaderValidator> validatorFactory(
      PraosNonces seedNonces,
      long seedEpoch,
      Map<String, Long> seedOcert,
      long leadershipGateEpoch,
      PoolDistribution poolDistr,
      EpochSchedule epochs,
      PraosParams praos,
      PoolDistributionSource liveDistribution,
      SnapshotNodeQueryState snapshotQueryStateForOcert,
      ChainNodeQueryState chainQueryStateForEnvelope,
      com.zw3rk.bean.consensus.VrfKeyBinding vrfKeyBinding,
      LongFunction<LeiosParams> leiosParamsForEpoch) {
    return () -> {
      PeerHeaderValidator v =
          PeerHeaderValidator.forSnapshot(
              seedNonces,
              seedEpoch,
              seedOcert,
              leadershipGateEpoch,
              poolDistr,
              epochs,
              praos, // f, ⌈4k/f⌉, KES bounds and history depth k (KGP-RESIDUE)
              vrfKeyBinding);
      v.setLiveDistribution(liveDistribution); // G1b: leadership σ past the seed epoch
      if (snapshotQueryStateForOcert != null) { // K-OBSOLETE: upstream's ObsoleteNode check
        v.setEnactedProtocolMajor(enactedProtocolMajor(snapshotQueryStateForOcert));
        // HDR27-1: upstream's HeaderSizeTooLarge envelope check.
        v.setMaxBlockHeaderSize(maxBlockHeaderSize(snapshotQueryStateForOcert));
      } else if (chainQueryStateForEnvelope != null
          && chainQueryStateForEnvelope.enactedProtocolMajorSource() != null) {
        // ZD58: the snapshot-less boot reads both from the from-genesis parameter follower.
        v.setEnactedProtocolMajor(chainQueryStateForEnvelope.enactedProtocolMajorSource());
        v.setMaxBlockHeaderSize(chainQueryStateForEnvelope.maxBlockHeaderSizeSource());
      }
      if (leiosParamsForEpoch != null) {
        v.setLeiosParams(leiosParamsForEpoch);
      }
      return v;
    };
  }

  /**
   * HC11: declare the op-cert counter seed of every validator {@code factory} builds complete, so a
   * first-seen issuer's counter is bounded to upstream's {@code {0, 1}} (see {@link
   * PeerHeaderValidator#setOcertBaselineComplete}). Only for a snapshot boot: its counters are the
   * Haskell snapshot's own {@code PraosState} map, or a checkpoint folded forward from it over
   * Praos headers. A from-genesis seed folds no TPraos/Babbage header, so it stays first-seen.
   */
  static java.util.function.Supplier<PeerHeaderValidator> withCompleteOcertBaseline(
      java.util.function.Supplier<PeerHeaderValidator> factory) {
    return () -> {
      PeerHeaderValidator v = factory.get();
      v.setOcertBaselineComplete(true);
      return v;
    };
  }

  /**
   * ZD58: give every per-peer header validator {@code blockValidator}'s per-slot {@code
   * maxBlockHeaderSize} (the bound in force at the header's epoch, which follows enactments and the
   * frozen pulser) in place of the flat bound of the live tip. The flat bound lags a governance
   * increase: it changes only when the first block of the new epoch is folded, so a header in the
   * first slots of that epoch, sized between the old and the new bound, was refused. {@link
   * HeaderMonitor} already reads the per-slot view on a snapshot boot. Null validator: the factory
   * is returned unchanged.
   */
  static java.util.function.Supplier<PeerHeaderValidator> withPerSlotHeaderBound(
      java.util.function.Supplier<PeerHeaderValidator> factory, BlockValidator blockValidator) {
    if (blockValidator == null) {
      return factory;
    }
    return () -> {
      PeerHeaderValidator v = factory.get();
      v.setMaxBlockHeaderSizeAt(blockValidator::maxBlockHeaderSizeAt);
      return v;
    };
  }

  /**
   * The ledger gate exactly as the follower installs it: the configured mode, the strict-wire
   * posture, the ancestor reconstruction, and the network's own k read back off the store. One
   * construction site for the follower and for the settled catch-up stage (review R7). Null when
   * the gate is off or there is no validator.
   */
  static MultiPeerBranchLedgerGate configuredGate(
      BlockValidator branchBlockValidator,
      MultiPeerBranchLedgerGate.Mode gateMode,
      AnchoredBranchLedger branchAncestorLedger,
      ChainDb chainDb) {
    // An explicit -D…ledgerGate=enforce on a node with no validator refuses to boot; the default
    // (also enforce since C5) degrades with the "NOT INSTALLED" line, as the old default did.
    MultiPeerBranchLedgerGate.requireValidatorUnderEnforce(
        MultiPeerBranchLedgerGate.requestedMode(), branchBlockValidator != null);
    return MultiPeerBranchLedgerGate.configure(
        branchBlockValidator,
        gateMode,
        StrictWireValidation.enforcementConfigured(),
        branchAncestorLedger,
        // K-KPARAM (WS33 stale-pin review): bound the MONITOR queue to a quarter of THIS network's
        // k, read back off the store, not mainnet's — mainnet k/4 (540) exceeds preview's whole k
        // (432).
        chainDb.maxRollbackDepth());
  }

  /**
   * The seed of a snapshot-booted follow validator: the snapshot's nonces, epoch, op-cert counters
   * and pool distribution, or, on a resume, the persisted nonce checkpoint at a settled tip. A
   * read-only extraction of what {@link #followMultiPeer} computed inline, so the settled catch-up
   * stage seeds its validating validator exactly as a follow validator is seeded (review R7).
   */
  record SnapshotSeed(
      PraosNonces nonces,
      long epoch,
      Map<String, Long> ocert,
      long leadershipGateEpoch,
      PoolDistribution poolDistr,
      Point seedPoint,
      long seedBlockNo,
      Path checkpointFile) {}

  /**
   * {@link FullNodeMain#resumableCheckpoint} and, when {@code epochs} is given, the state-to-point
   * pairing check {@link FullNodeMain#checkpointStateMatchesPoint}: a poisoned sidecar left by an
   * earlier bundle (the P4a outage) is discarded loudly, so the caller falls back to the snapshot.
   */
  static Optional<PraosNonceCheckpoint> pairedResumableCheckpoint(
      ChainDb chainDb, PraosNonceCheckpoint checkpoint, EpochSchedule epochs) {
    Optional<PraosNonceCheckpoint> resumable = resumableCheckpoint(chainDb, checkpoint);
    if (resumable.isEmpty() || epochs == null || checkpointStateMatchesPoint(epochs, checkpoint)) {
      return resumable;
    }
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "⚠️ DISCARDING the nonce checkpoint at slot %d — it records epoch %d but that slot is"
                + " in epoch %d, so its state does not correspond to its point (a checkpoint from"
                + " a bundle that skipped a header era). Falling back to the snapshot seed.",
            checkpoint.slot(), checkpoint.epoch(), epochs.epochOf(checkpoint.slot())));
    return Optional.empty();
  }

  static SnapshotSeed snapshotSeed(
      byte[] snapshotStateBytes, Point snapshotPoint, ChainDb chainDb, Path dbDir) {
    return snapshotSeed(snapshotStateBytes, snapshotPoint, chainDb, dbDir, null);
  }

  /**
   * As above, refusing a checkpoint whose state does not correspond to its point (ZD62): with a
   * non-null {@code epochs}, the epoch the file records must be the epoch its slot falls in, the
   * same guard the from-genesis branch applies. A null schedule skips the pairing check.
   */
  static SnapshotSeed snapshotSeed(
      byte[] snapshotStateBytes,
      Point snapshotPoint,
      ChainDb chainDb,
      Path dbDir,
      EpochSchedule epochs) {
    // #78: on a resume, prefer a persisted Praos nonce checkpoint at a SETTLED tip over the
    // snapshot seed. Re-deriving η by fast-forwarding the on-disk chain from the snapshot is only
    // correct when the store is contiguous with the snapshot; a stale db (its earliest block
    // above
    // the snapshot — a multi-epoch gap) makes the fast-forward SKIP the gap's blocks and evolve a
    // wrong η that VRF-false-rejects the canonical tip and wedges the follow. Seeding from the
    // checkpoint's actual η removes the re-derivation entirely. Only honour a checkpoint on our
    // chain and not ahead of our tip (a stale checkpoint for a wiped/rolled-back store must not
    // seed a phantom point) — see resumableCheckpoint.
    // FX4: honor --db-dir — the checkpoint lives under this instance's state dir, not
    // db/<network>,
    // so co-located same-network instances don't share (and corrupt) one η checkpoint.
    Path nonceCheckpointFile = PraosNonceCheckpoint.defaultPath(dbDir);
    Optional<PraosNonceCheckpoint> onDiskCk =
        PraosNonceCheckpoint.readForResume(nonceCheckpointFile);
    Optional<PraosNonceCheckpoint> resumeCk =
        onDiskCk.flatMap(c -> pairedResumableCheckpoint(chainDb, c, epochs));
    if (onDiskCk.isPresent() && resumeCk.isEmpty()) {
      // A checkpoint FILE exists but was filtered out: log the miss reason so a future
      // filter-miss
      // (which re-arms the #78 re-derivation wedge) is diagnosable rather than silent.
      PraosNonceCheckpoint c = onDiskCk.get();
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "↻ #78 resume: nonce checkpoint at slot %d (epoch %d) NOT honoured — tip slot %s,"
                  + " settled slot %s, get()=%b. Falling back to the snapshot seed (a multi-epoch"
                  + " η re-derivation may follow).",
              c.slot(),
              c.epoch(),
              chainDb.tip().map(t -> Long.toString(t.slotNo())).orElse("<empty>"),
              chainDb.settledTip().map(t -> Long.toString(t.slotNo())).orElse("<empty>"),
              chainDb.get(c.hash()).isPresent()));
    }
    if (resumeCk.isPresent()) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "↻ #78 resume: seeding per-peer Praos validators from the nonce checkpoint at slot"
                  + " %d (epoch %d) — no snapshot re-derivation",
              resumeCk.get().slot(), resumeCk.get().epoch()));
    }
    return seedFrom(snapshotStateBytes, snapshotPoint, chainDb, nonceCheckpointFile, resumeCk);
  }

  /**
   * The seed that {@code checkpoint} gives, or the snapshot's own when it is empty. The pool
   * distribution and the static-stake gate epoch are the snapshot's in both cases.
   */
  private static SnapshotSeed seedFrom(
      byte[] snapshotStateBytes,
      Point snapshotPoint,
      ChainDb chainDb,
      Path nonceCheckpointFile,
      Optional<PraosNonceCheckpoint> checkpoint) {
    // The snapshot's values are loaded whether or not a checkpoint replaces them, as before.
    PraosNonces snapNonces = SnapshotLoader.loadNonces(snapshotStateBytes);
    long snapshotEpoch = SnapshotLoader.loadEpoch(snapshotStateBytes);
    Map<String, Long> snapOcert = SnapshotLoader.loadOcertCounters(snapshotStateBytes);
    PoolDistribution snapDistr = SnapshotLoader.loadPoolDistr(snapshotStateBytes);
    return new SnapshotSeed(
        checkpoint.map(PraosNonceCheckpoint::nonces).orElse(snapNonces),
        checkpoint.map(PraosNonceCheckpoint::epoch).orElse(snapshotEpoch),
        checkpoint.map(PraosNonceCheckpoint::opcertCounters).orElse(snapOcert),
        snapshotEpoch, // the static-stake gate stays keyed to the snapshot epoch
        snapDistr,
        checkpoint.map(c -> Point.at(c.slot(), c.hash())).orElse(snapshotPoint),
        checkpoint.flatMap(c -> chainDb.get(c.hash())).map(b -> b.blockNo()).orElse(Long.MIN_VALUE),
        nonceCheckpointFile);
  }

  /**
   * The seed of the SETTLED nonce checkpointer ({@link SettledNonceCheckpointer}) of a snapshot
   * boot: the state it folds the settled chain forward from. It differs from {@link #snapshotSeed},
   * the seed of the per-peer validators, in one case.
   *
   * <p>The settled catch-up stage ends with a nonce checkpoint at its handoff block H, the chain
   * tip, which is k blocks above the settled tip ({@code TurboResidueNonceCheckpoint}). The
   * per-peer validators start there. A settled checkpointer seeded there would stand still until
   * the chain had grown k blocks past H (about twelve hours on mainnet): its cursor is above the
   * settled tip. For all that time the node would write no settled nonce checkpoint, so the settled
   * ledger checkpointer, which writes only when the nonce file names its own settled point, would
   * write no ledger checkpoint and no pulser sidecar either, and a restart would replay every
   * stored block above the snapshot. A node that caught up conventionally has all three.
   *
   * <p>So this seed is one the checkpointer can fold on from at once:
   *
   * <ul>
   *   <li>a resumable checkpoint at or below the settled tip: that checkpoint (what a settled
   *       checkpointer wrote; unchanged);
   *   <li>no resumable checkpoint: the snapshot (unchanged);
   *   <li>a resumable checkpoint ABOVE the settled tip (a handoff checkpoint the checkpointer has
   *       not replaced yet, read on a restart): the snapshot, when a fold from the snapshot covers
   *       the stored chain ({@link #foldsFromSnapshot}). The first advance then writes the file at
   *       the settled tip. Otherwise the fold cannot start at the snapshot, and the checkpoint
   *       stays the seed, as before: the checkpointer writes again once the settled tip has passed
   *       it.
   * </ul>
   *
   * <p>{@link FollowStage} takes this seed BEFORE the stage runs. A checkpoint at or below the
   * settled tip is then still on disk and seeds the checkpointer even where the store does not
   * reach back to the snapshot; the stage's handoff replaces that file a moment later.
   *
   * <p>Every block in the store was confirmed by (slot, hash) with a strict majority of the probed
   * peers before the stage stored it (review R2), and the settled tip is a stored block, so a
   * checkpoint at the settled tip names a confirmed block whichever seed the fold started from.
   */
  static SnapshotSeed settledSeed(
      byte[] snapshotStateBytes, Point snapshotPoint, ChainDb chainDb, Path dbDir) {
    return settledSeed(snapshotStateBytes, snapshotPoint, chainDb, dbDir, null);
  }

  /** As above, with the state-to-point pairing check of {@link #snapshotSeed} (ZD11). */
  static SnapshotSeed settledSeed(
      byte[] snapshotStateBytes,
      Point snapshotPoint,
      ChainDb chainDb,
      Path dbDir,
      EpochSchedule epochs) {
    Path nonceCheckpointFile = PraosNonceCheckpoint.defaultPath(dbDir);
    Optional<PraosNonceCheckpoint> resumeCk =
        PraosNonceCheckpoint.readForResume(nonceCheckpointFile)
            .flatMap(c -> pairedResumableCheckpoint(chainDb, c, epochs));
    Optional<PraosNonceCheckpoint> seedCk = resumeCk;
    if (resumeCk.isPresent()) {
      PraosNonceCheckpoint c = resumeCk.get();
      String settledSlot =
          chainDb.settledTip().map(t -> Long.toString(t.slotNo())).orElse("<none>");
      if (atOrBelowSettledTip(chainDb, c)) {
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "[nonce-checkpoint] the settled checkpointer resumes from the nonce checkpoint at"
                    + " slot %d (epoch %d); settled tip slot %s",
                c.slot(), c.epoch(), settledSlot));
      } else if (foldsFromSnapshot(snapshotStateBytes, snapshotPoint, chainDb)) {
        seedCk = Optional.empty();
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "[nonce-checkpoint] the nonce checkpoint at slot %d (epoch %d) is above the settled"
                    + " tip (slot %s): a handoff checkpoint. The settled checkpointer folds from"
                    + " the snapshot and rewrites it at the settled tip",
                c.slot(), c.epoch(), settledSlot));
      } else {
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[nonce-checkpoint] the nonce checkpoint at slot %d (epoch %d) is above the settled"
                    + " tip (slot %s) and no fold from the snapshot covers the stored chain: it"
                    + " stays the seed of the settled checkpointer, which writes no settled nonce"
                    + " checkpoint (and so no ledger checkpoint) until the settled tip has passed"
                    + " it",
                c.slot(), c.epoch(), settledSlot));
      }
    }
    return seedFrom(snapshotStateBytes, snapshotPoint, chainDb, nonceCheckpointFile, seedCk);
  }

  /**
   * Whether {@code checkpoint} names a block of the durable settled chain. A checkpoint whose block
   * is no longer individually retrievable was honoured by {@link FullNodeMain#resumableCheckpoint}
   * because its slot is not above the settled tip's.
   */
  private static boolean atOrBelowSettledTip(ChainDb chainDb, PraosNonceCheckpoint checkpoint) {
    Optional<ImmutableDb.StoredBlock> settled = chainDb.settledTip();
    if (settled.isEmpty()) {
      return false;
    }
    return chainDb
        .get(checkpoint.hash())
        .map(b -> b.blockNo() <= settled.get().blockNo())
        .orElseGet(() -> checkpoint.slot() <= settled.get().slotNo());
  }

  /**
   * Whether a settled checkpointer seeded with the snapshot's nonce state at {@code snapshotPoint}
   * can fold the stored chain. Two things must hold. {@code snapshotPoint} is the snapshot's own
   * chain point: a boot that resumed its UTxO overlay hands on a later point ({@code
   * SnapshotBoot#resumeSnapshotOverlay}), and the snapshot's nonces are not the state there. And
   * the fold has a place to start, by the rule of {@link SettledNonceCheckpointer#advance}: the
   * store is empty, or it holds the snapshot's block (the fold starts at its successor), or its
   * earliest block is the snapshot's successor (the contiguity test of {@link
   * MultiPeerFollower#fastForwardToAnchor}).
   */
  private static boolean foldsFromSnapshot(
      byte[] snapshotStateBytes, Point snapshotPoint, ChainDb chainDb) {
    if (snapshotPoint == null || snapshotPoint.hash() == null) {
      return false;
    }
    try {
      LedgerPoint own = SnapshotLoader.loadChainPoint(snapshotStateBytes);
      if (own == null
          || own.slot() != snapshotPoint.slotNo()
          || !java.util.Arrays.equals(own.hash(), snapshotPoint.hash())) {
        return false;
      }
      Optional<ImmutableDb.StoredBlock> earliest = chainDb.next(null);
      return earliest.isEmpty()
          || chainDb.get(snapshotPoint.hash()).isPresent()
          || java.util.Arrays.equals(
              BlockHeader.decode(earliest.get().header()).prevHash(), snapshotPoint.hash());
    } catch (RuntimeException undecodable) {
      return false;
    }
  }

  /**
   * The settled nonce checkpointer over {@code seed} (from {@link #settledSeed}): one construction
   * site for the follower and for the catch-up parity harness.
   */
  static SettledNonceCheckpointer settledNonceCheckpointer(
      SnapshotSeed seed, EpochSchedule epochs, long stabilityWindow) {
    return new SettledNonceCheckpointer(
        seed.nonces(),
        seed.epoch(),
        seed.ocert(),
        seed.seedPoint() != null ? seed.seedPoint().hash() : new byte[0],
        seed.seedBlockNo(),
        epochs,
        stabilityWindow,
        seed.checkpointFile());
  }

  /**
   * W42-DEV-2. The W41 header rules judge every Dijkstra header. With no Leios schedule that
   * judgment is {@code PARAMETERS_UNKNOWN}, which is this node's missing configuration, and {@link
   * PeerHeaderValidator} then refuses every such header. Returning false from {@code verify} ends
   * the ChainSync consume cycle, so the mux reconnects on our own boot. Refuse here, before any
   * peer is dialled. {@link PraosHeaderCodec.Rules#UP_TO_W36} does not run those checks, so a null
   * schedule stays the historical behaviour, including the live W36 producer.
   */
  static void requireLeiosScheduleWhenW41HeadersAreJudged(
      LongFunction<LeiosParams> leiosParamsForEpoch) {
    if (leiosParamsForEpoch == null && PraosHeaderCodec.isLeiosRules(PraosHeaderCodec.rules())) {
      throw new IllegalStateException(
          "W41/W49 Leios header rules are armed, but this follow has no Leios parameter schedule."
              + " That is this node's configuration, not a peer's header. Refusing to dial."
              + " Pass BootConfig.leiosParamsForEpoch() from dijkstra-genesis.json.");
    }
  }

  /**
   * Experimental multi-peer follow ({@code --peers}): run bean's own Praos fork choice across N
   * peers' candidate chains via {@link MultiPeerFollower}, each peer's headers enforce-validated by
   * its own {@link PeerHeaderValidator} seeded from the snapshot — or, on a snapshot-less net, from
   * the genesis-derived nonce fold (producer or keyless relay). Requires one of the two seeds. Off
   * the default path — gated on the fork-choice soak (F3). Stage 1: every peer connection now also
   * diffuses (serves our chain + push/pull the shared mempool over the same mux via {@code
   * N2nDuplex}).
   */
  static void followMultiPeer(
      List<String> peers,
      NetworkTarget target,
      String network,
      ChainDb chainDb,
      Path dbDir,
      BlockSink followSink,
      // RCA option 3 (utxo-reorg-view-corruption): the deep-re-anchor UTxO self-heal hook, wired to
      // the trusted deep-re-anchor executor so a rollback below the settled overlay's flushed
      // frontier re-derives the live UTxO from local storage. Null off the off-heap LSM path.
      ChainDbReorgExecutor.DeepReanchorGuard deepReanchorGuard,
      PoolDistributionSource liveDistribution,
      byte[] snapshotStateBytes,
      Point snapshotPoint,
      // FS-W4b: the seed of the settled nonce checkpointer, taken by FollowStage BEFORE the settled
      // catch-up stage could write its handoff checkpoint (see settledSeed). Null on a boot without
      // a snapshot, and for a caller that runs no stage: it is then taken here.
      SnapshotSeed settledNonceSeed,
      Mempool mempool,
      LiveEpochNonce liveEpochNonce,
      TipEvents tipEvents,
      java.util.function.BooleanSupplier running,
      java.util.function.Supplier<List<String>> dynamicPeers,
      java.util.concurrent.atomic.AtomicReference<MultiPeerFollower> followerRef,
      DiffusionObserver diffusion,
      ConsumerRegistry consumers,
      // #170: the shared per-peer RttTracker (built in main so the DiffusionTracker reads the same
      // instance the follower records into). Replaces the tracker this method used to construct
      // locally, so the RTT signal is now visible to the forge-pull-detail telemetry too.
      com.zw3rk.bean.network.protocols.keepalive.RttTracker rttTracker,
      NodeConfig.PeerGovernorMode peerGovernorMode,
      List<String> configuredRoots,
      java.util.function.Supplier<java.util.Set<String>> bigLedgerView,
      boolean warmPool,
      int hotTarget,
      int followPipelineDepth,
      NodeConfig.PeerRankMode peerRank,
      // #171 multi-peer producer equal-height self-abandon: on a producing node that cannot diffuse
      // its own forge (no --relay ⇒ the NAT'd leios/magic-164 edge producer), the selection
      // abandons
      // our own equal-height private fork for the network's competing branch instead of applying
      // the
      // strict VRF tiebreak (which would strand the producer on a 100%-orphan fork; see
      // MultiPeerSelection). OFF for a pure follower and for a relayed producer (preview/preprod),
      // whose forges reach the network and must keep the tiebreak they legitimately win.
      boolean abandonOwnForkAtEqualHeight,
      // E53: our own relays' peer addresses, never evidence that the network holds our blocks.
      java.util.function.Supplier<java.util.Set<String>> ownRelays,
      // From-genesis multi-peer seed (magic-164/leios): there is NO Mithril snapshot to load the
      // per-peer validators from, so on a snapshot-less net the seed comes from the trusted
      // from-genesis nonce fold (#119) + live pool distribution (#117 CertState) instead — the SAME
      // state the producer forges over, so the validators accept exactly the chain it builds on.
      // Non-null on any snapshot-less peered boot (FollowStage builds the identical genesis-derived
      // engine for a keyless relay too); null on the snapshot path.
      FromGenesisEpochNonce fromGenesisSeed,
      Optional<ShelleyGenesis> shelleyGenesis,
      // K-FPARAM / C-KESGEN: the node's one set of Praos constants (the forge's too).
      PraosParams praos,
      // #168 (LX2): the shared network header-format detector, fed each committed switch's
      // canonical
      // tip format so a producer in --leios-header-mode auto auto-switches its forge (null ⇒ off).
      com.zw3rk.bean.consensus.LeiosHeaderFormatDetector leiosHeaderDetector,
      java.util.function.Supplier<LeiosProducerService> leiosProducer,
      // #169 (Lat-1): the shared opportunistic-announce buffer, so the chain we serve to each
      // outbound-duplex peer rolls a forged header forward at forge-time (null ⇒ fast path off).
      PendingHeaderBuffer announceBuffer,
      // P0: the shared tentative-header pipelining — the SAME instance every production serve-path
      // reader consults (built once per ChainDb in StorageStage). The follower publishes each
      // Praos-validated, body-hash-verified single-block forward extension into it pre-commit.
      // Null ⇒ the pre-P0 pure post-commit serve path.
      TentativeHeaderPipelining tentativePipelining,
      // The N2C query surface (exactly one non-null — see N2cWiring.QueryDispatch) to bind the real
      // per-issuer op-cert counters into, once this method's SettledNonceCheckpointer exists:
      // closes
      // the GetCBOR(DebugChainDepState) exposure gap so `query kes-period-info` stops reading "No
      // blocks minted so far" for a pool that has, in fact, minted.
      SnapshotNodeQueryState snapshotQueryStateForOcert,
      ChainNodeQueryState chainQueryStateForOcert,
      // A1: the SAME configured BlockValidator the single-peer follow enforces with. Before this,
      // followMultiPeer took no validator at all and the multi-peer branch commit ran with no
      // ledger stage whatsoever. Null keeps the pre-A1 behaviour for callers that have none.
      BlockValidator branchBlockValidator,
      // L-A1: exact-ancestor reconstruction for branches that do not extend our tip (null ⇒ those
      // branches are STATE_UNAVAILABLE).
      AnchoredBranchLedger branchAncestorLedger,
      // WS57 L2d: publish the gate this method builds so /metrics can read its counters (validated/
      // divergent/unavailable/refused, and the async MONITOR_DROPPED/MONITOR_STALE/judged/worker-
      // fault counts) — set once below, read lazily at scrape time. Null-safe: a caller with no
      // metrics surface passes null and nothing here changes.
      java.util.concurrent.atomic.AtomicReference<MultiPeerBranchLedgerGate> ledgerGateRef,
      // #202: the header VRF-key binding posture, resolved once at boot (null ⇒ enforce).
      com.zw3rk.bean.consensus.VrfKeyBinding vrfKeyBinding,
      // Fast-sync plan W0: the per-phase timers of the catch-up path (off unless
      // -Dcardano.bean.sync.timers=true).
      com.zw3rk.bean.node.sync.SyncTimers syncTimers,
      // LF4: the genesis-derived Leios schedule. Null under the W41 header rules refuses this
      // follow before any peer is dialled (W42-DEV-2). UP_TO_W36 does not judge those checks.
      LongFunction<LeiosParams> leiosParamsForEpoch,
      // Seal ceiling: the periodic η fold's slot bound (the UTxO sink's anchor-bounded persist
      // point with HC21 past points on); null for no bound.
      java.util.function.LongSupplier nonceFoldCeiling) {
    requireLeiosScheduleWhenW41HeadersAreJudged(leiosParamsForEpoch);
    // The per-peer validator seed — from the snapshot (the common case) or, on a snapshot-less net
    // (magic-164/leios), from the from-genesis nonce fold + live distribution (built by the ledger
    // for a producer, by FollowStage for a keyless relay — the identical genesis-derived engine).
    final PraosNonces seedNonces;
    final long seedEpoch;
    final Map<String, Long> seedOcert;
    final long leadershipGateEpoch; // the static-stake leadership gate's reference epoch
    final PoolDistribution poolDistr;
    // The per-peer validator's epoch schedule — genesis-derived on a snapshot-less net, per-magic
    // table otherwise. See followEpochSchedule for the full rationale and the live failure it pins;
    // same guard shape as the from-genesis branch below.
    final EpochSchedule epochs =
        followEpochSchedule(fromGenesisSeed != null, shelleyGenesis, network);
    // K-FPARAM: the genesis f, the same instance the forge elects with — no longer a compiled 1/20.
    final Ratio activeSlotCoeff = praos.activeSlotCoeff();
    final long stabilityWindow = praos.randomnessStabilisationWindow();
    final Point seedPoint;
    final SettledNonceCheckpointer nonceCheckpointer; // #78 (snapshot) / P4a (from-genesis) writer

    if (snapshotStateBytes != null) {
      SnapshotSeed seed = snapshotSeed(snapshotStateBytes, snapshotPoint, chainDb, dbDir, epochs);
      seedNonces = seed.nonces();
      seedEpoch = seed.epoch();
      seedOcert = seed.ocert();
      leadershipGateEpoch = seed.leadershipGateEpoch(); // static-stake gate: the snapshot epoch
      poolDistr = seed.poolDistr();
      seedPoint = seed.seedPoint();
      // #78 write side: fold the settled chain forward and rewrite the checkpoint at the settled
      // tip, so the NEXT resume can seed from it. Best-effort background task; a missing checkpoint
      // only costs the fast-resume, never correctness (the resume falls back under the seed-gap
      // guard). FS-W4b: its seed is NOT the validators' seed above when that one is the handoff
      // checkpoint of the settled catch-up stage, which is k blocks above the settled tip.
      nonceCheckpointer =
          settledNonceCheckpointer(
              settledNonceSeed != null
                  ? settledNonceSeed
                  : settledSeed(snapshotStateBytes, snapshotPoint, chainDb, dbDir, epochs),
              epochs,
              stabilityWindow);
    } else if (fromGenesisSeed != null && shelleyGenesis.isPresent()) {
      // From-genesis multi-peer seed. #117's CertState replay backs the live pool distribution;
      // the per-peer validators are seeded from a SETTLED Praos checkpoint built here (P4a below),
      // not from the #119 fold engine's state at the volatile tip.
      ShelleyGenesis sg = shelleyGenesis.get();
      // P4a (lode/plan/leios-fork-recovery.md) — a state-consistent SETTLED CHECKPOINT, not the
      // volatile tip. The seed used to be assembled from three independent reads (η and epoch from
      // the live fold engine, the POINT from chainDb.tip()) with an EMPTY op-cert baseline, and
      // that point is volatile, rollback-able and possibly self-forged. PeerHeaderValidator
      // .fastForwardThrough assumes its state corresponds EXACTLY to its seed point, so the pairing
      // replays already-accounted headers across an epoch boundary; and MultiPeerFollower refuses
      // (and bans, for the process lifetime) every peer whose intersection is below that point —
      // the fork trap that made an ordinary ≤k fork terminal. Fold the SETTLED chain from η₀ into
      // one PraosNonceCheckpoint (point + η + epoch + op-cert counters at that exact point) and
      // seed from it. The settled tip is never rolled back, so ordinary ≤k forks are above it.
      Path nonceCheckpointFile = PraosNonceCheckpoint.defaultPath(dbDir);
      SettledNonceCheckpointer genesisCheckpointer =
          SettledNonceCheckpointer.fromGenesis(
              fromGenesisSeed.genesisNonces(), epochs, stabilityWindow, nonceCheckpointFile);
      genesisCheckpointer.advance(chainDb);
      Optional<PraosNonceCheckpoint> onChainCk =
          PraosNonceCheckpoint.readForResume(nonceCheckpointFile)
              .flatMap(c -> resumableCheckpoint(chainDb, c));
      // A checkpoint is only a seed if its STATE is the state AT its POINT. A file left by an
      // older bundle can pair one point with another point's η/epoch (the P4a outage: "slot
      // 2666222 (epoch 3)" for a slot in epoch 30), and seeding from it rejects every subsequent
      // header. Refuse it here too, not just at the write side.
      Optional<PraosNonceCheckpoint> settledCk =
          onChainCk.filter(c -> checkpointStateMatchesPoint(epochs, c));
      if (onChainCk.isPresent() && settledCk.isEmpty()) {
        PraosNonceCheckpoint c = onChainCk.get();
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "⚠️ from-genesis multi-peer: DISCARDING the settled checkpoint at slot %d — it"
                    + " records epoch %d but that slot is in epoch %d, so its state does not"
                    + " correspond to its point (a checkpoint from a bundle that skipped a header"
                    + " era).",
                c.slot(), c.epoch(), epochs.epochOf(c.slot())));
      }
      if (settledCk.isPresent()) {
        PraosNonceCheckpoint c = settledCk.get();
        seedNonces = c.nonces();
        seedEpoch = c.epoch();
        seedOcert = new HashMap<>(c.opcertCounters());
        seedPoint = Point.at(c.slot(), c.hash());
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "🌐 from-genesis multi-peer: seeding per-peer Praos validators from the SETTLED"
                    + " checkpoint at slot %d (epoch %d, %d op-cert counters) — state and point are"
                    + " one object, so a ≤k fork never lands below the seed (P4a)",
                c.slot(), c.epoch(), c.opcertCounters().size()));
      } else {
        // No settled chain yet (a cold from-genesis boot) or the checkpoint could not be honoured.
        // Fall back to the pre-P4a pairing, loudly: it is the volatile tip, so a below-seed
        // intersection can still refuse a peer until the first blocks settle.
        seedNonces = fromGenesisSeed.praosNonces();
        seedEpoch = fromGenesisSeed.currentEpoch();
        seedOcert = new HashMap<>();
        Optional<ImmutableDb.StoredBlock> tip = chainDb.tip();
        seedPoint = tip.map(t -> Point.at(t.slotNo(), t.hash())).orElse(null);
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "⚠️ from-genesis multi-peer: NO settled Praos checkpoint (settled tip %s) — falling"
                    + " back to the volatile-tip seed at epoch %d. A peer intersecting below it is"
                    + " refused until the chain settles (P4a).",
                chainDb.settledTip().map(t -> Long.toString(t.slotNo())).orElse("<none>"),
                seedEpoch));
      }
      leadershipGateEpoch = seedEpoch; // leadership σ tracks the live distribution from this epoch
      poolDistr =
          liveDistribution
              .poolDistributionForEpoch(seedEpoch)
              .orElseGet(() -> new PoolDistribution(List.of(), 0L));
      // Keep the checkpointer live: the periodic task below advances it as the chain settles, so
      // the NEXT boot resumes from a current settled checkpoint rather than re-folding from η₀.
      nonceCheckpointer = genesisCheckpointer;
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🌐 from-genesis multi-peer: k=%d, %d pools in the leadership distribution",
              sg.securityParam(), poolDistr.pools().size()));
    } else {
      throw new IllegalStateException(
          "--peers requires either --snapshot (the per-peer header validators are seeded from the"
              + " snapshot) or the from-genesis seed (a snapshot-less net with --shelley-genesis,"
              + " producer or keyless relay)");
    }
    // Close the GetCBOR(DebugChainDepState) exposure gap: nonceCheckpointer's folder already holds
    // the real per-issuer op-cert counters for bean's settled chain (seeded from the snapshot's own
    // PraosState.ocertCounters / the from-genesis η₀, advanced by every settled header since) —
    // bind
    // it into whichever N2C query state is live, so `query kes-period-info` stops reading "No
    // blocks
    // minted so far" for a pool that has, in fact, minted.
    // R7/N1: the tip side is the chain tip's epoch — the quantity GetEpochNo computes —
    // not the first adoption. A null liveEpochNonce (non-producing follower) keeps the raw
    // binding, as before.
    java.util.function.LongSupplier tipEpoch =
        () -> chainDb.tip().map(t -> epochs.epochOf(t.slotNo())).orElse(Long.MIN_VALUE);
    java.util.function.Supplier<PraosNonces> tag13Nonces =
        liveEpochNonce == null
            ? nonceCheckpointer::praosNoncesSnapshot
            : tipAlignedNonces(
                nonceCheckpointer::praosNoncesSnapshot, nonceCheckpointer::settledEpoch, tipEpoch);
    if (snapshotQueryStateForOcert != null) {
      snapshotQueryStateForOcert.bindOcertCounters(nonceCheckpointer::opcertCountersSnapshot);
      snapshotQueryStateForOcert.bindPraosNonces(tag13Nonces);
    } else if (chainQueryStateForOcert != null) {
      chainQueryStateForOcert.bindOcertCounters(nonceCheckpointer::opcertCountersSnapshot);
      chainQueryStateForOcert.bindPraosNonces(tag13Nonces);
    }
    java.util.function.Supplier<PeerHeaderValidator> validatorFactory =
        validatorFactory(
            seedNonces,
            seedEpoch,
            seedOcert,
            leadershipGateEpoch,
            poolDistr,
            epochs,
            praos,
            liveDistribution,
            snapshotQueryStateForOcert,
            chainQueryStateForOcert,
            vrfKeyBinding,
            leiosParamsForEpoch);
    validatorFactory = withPerSlotHeaderBound(validatorFactory, branchBlockValidator); // ZD58
    if (snapshotStateBytes != null) {
      validatorFactory = withCompleteOcertBaseline(validatorFactory); // HC11: snapshot seed only
    }
    if (nonceCheckpointer != null) {
      nonceCheckpointer.setAdvanceCeiling(nonceFoldCeiling);
      Thread.ofVirtual()
          .name("nonce-checkpoint")
          // WS78: node-wide (a checkpointer): an unhandled failure halts.
          .uncaughtExceptionHandler(NodeFatal.HANDLER)
          .start(
              () -> {
                while (running.getAsBoolean()) {
                  nonceCheckpointer.advance(chainDb);
                  try {
                    Thread.sleep(15_000);
                  } catch (InterruptedException e) {
                    break;
                  }
                }
                nonceCheckpointer.advance(chainDb); // final flush at shutdown
              });
    }
    // Live churn (--ledger-peers) re-selects the followed set periodically; old peer threads drain
    // while new ones start, so the concurrent count briefly exceeds the steady-state target. Give
    // the registry a churn-cycle of headroom so a freshly-selected peer is never refused at the
    // bound (reaping frees a retired peer's slot, so the steady state stays ~peers.size()).
    int maxPeers = dynamicPeers != null ? peers.size() * 2 : peers.size();
    // Share ONE RttTracker between the factory (which records per-peer KeepAlive RTT on each
    // outbound connection), the SHADOW-stage governor (which reads the smoothed EWMA to rank peer
    // quality), and — since #170 — the DiffusionTracker's per-pull RTT view. It is now passed IN
    // (constructed in main) rather than built here, so all three read the same measurements.
    // Peer-selection-governor rollout (peer-governor-rollout.md): in SHADOW mode the follow loop
    // computes + logs the governor's would-be peer decision each reconcile cycle, reading the
    // shared RTT tracker for the latency signal and treating the configured --peers roots as local
    // roots. OFF (the default) is a complete no-op — zero change to live peer selection.
    final var rttTrackerFinal = rttTracker;
    MultiPeerFollower.RttView rttView =
        peer -> {
          Optional<Duration> s = rttTrackerFinal.smoothed(peer);
          return s.isPresent()
              ? java.util.OptionalDouble.of((double) s.get().toNanos())
              : java.util.OptionalDouble.empty();
        };
    // #77 follow-path fail-open + #183 trusted-peer re-anchor: tell the follower which peers are
    // the
    // operator's trust anchors. A header-validation false-reject served by a seed (or a quorum of
    // distinct peers) fails OPEN — alert + hold, never ban-all-and-wedge (the tonight-outage
    // amplifier; FailOpenDecision) — and a >k deep-fork from a trusted seed RE-ANCHORS onto its
    // authoritative chain instead of banning it and wedging (TrustedPeerReanchorPolicy). The trust
    // anchors are the configured --peers roots AND the single --target relay (both are operator-
    // chosen), keyed by the host:port the multi-peer follow uses.
    java.util.Set<String> trustAnchors = new java.util.LinkedHashSet<>();
    if (configuredRoots != null) {
      trustAnchors.addAll(configuredRoots);
    }
    // The single --target relay bean dials is also an operator-chosen trust anchor (keyed by the
    // host:port the multi-peer follow uses). Inert when it is not in the peer set.
    if (target != null && target.host() != null) {
      trustAnchors.add(target.host() + ":" + target.port());
    }
    // REUSE-4 (2026-07-13 review §REUSE-4): all follow wiring is now supplied ONCE at
    // construction as an immutable MultiPeerConfig instead of nine post-construction setters —
    // each builder call below is the exact former follower.setXxx(...), behaviour-preserving. The
    // nullable feeds (bigLedgerView / tipEvents / leiosHeaderDetector / liveEpochNonce) normalise
    // to
    // their no-op default inside the config, so the former "if (x != null) setX(x)" guards are
    // gone.
    // #23 liveness watch: ONE shared shed switch, handed to BOTH the follow loop (which engages it
    // on a self-inflicted stall — see MultiPeerFollower.livenessTick) and the diffusion factory
    // below (whose per-peer MempoolTxProviders read it and pause serving while it is engaged). It
    // starts released, so it can only ever throttle after the watchdog fires on a sustained stall.
    LivenessShedController livenessShed = new LivenessShedController();
    // Fix 1 (adopt-side stale-own-fork re-anchor; RCA
    // lode/research/consensus/2026-07-22-leios-sustained-load-tip-wedge.md §6): the wall-clock slot
    // the follower's fork-lock escape needs to prove bean is far behind (a 1s SlotClock anchored at
    // the net's systemStart — magic-164/leios runs 1s slots from genesis; an unknown start ⇒
    // Long.MIN_VALUE ⇒ the escape never arms). The rollout mode comes from
    // -Dcardano.bean.follow.staleForkReanchor (default OFF), staged monitor→enforce like the
    // forge-side ahead-fork veto.
    LocliBlockFetchTrace.installFromBoot(target.magic(), shelleyGenesis);
    java.util.function.LongSupplier followWallClockSlot =
        networkSystemStart(target.magic(), shelleyGenesis)
            .map(
                start -> {
                  SlotClock c = new SlotClock(start, Duration.ofSeconds(1));
                  return (java.util.function.LongSupplier) () -> c.currentSlot(Clock.systemUTC());
                })
            .orElse(() -> Long.MIN_VALUE);
    MultiPeerSelection.StaleForkReanchorMode staleForkReanchorMode =
        MultiPeerSelection.StaleForkReanchorMode.parse(
            System.getProperty("cardano.bean.follow.staleForkReanchor"));
    if (staleForkReanchorMode != MultiPeerSelection.StaleForkReanchorMode.OFF) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🛡 stale-fork-reanchor (adopt-side fork-lock escape): mode=%s — a strictly-higher"
                  + " stale own-fork (far behind wall-clock + sustained drought + a fresher network"
                  + " candidate) %s",
              staleForkReanchorMode.name().toLowerCase(java.util.Locale.ROOT),
              staleForkReanchorMode == MultiPeerSelection.StaleForkReanchorMode.ENFORCE
                  ? "is actively re-anchored onto the fresher network candidate"
                  : "logs a would-re-anchor line (monitor)"));
    }
    MultiPeerConfig followConfig =
        MultiPeerConfig.builder()
            // Peer-selection-governor SHADOW rollout: reads the shared RTT tracker; the configured
            // --peers roots are the governor's protected local roots. OFF (default) is a no-op.
            .peerGovernor(
                peerGovernorMode,
                rttView,
                configuredRoots == null
                    ? java.util.Set.of()
                    : java.util.Set.copyOf(configuredRoots))
            .seedPeers(java.util.Set.copyOf(trustAnchors))
            // #64: warm/hot follow-loop split (--warm-pool). OFF (default) keeps every connected
            // peer
            // hot — byte-identical to the flat connect-all follow.
            .warmPool(warmPool, hotTarget)
            // adoption-latency.md: pipelined ChainSync depth. 1 (default) is the legacy synchronous
            // consume (byte-identical); >1 keeps that many MsgRequestNext in flight per peer,
            // cutting
            // the recovery lag that makes the producer forge on a stale, orphaned tip.
            .pipelineDepth(followPipelineDepth)
            // #110: keep the deep-rollback guard (and each candidate fragment's window) in
            // lock-step with the committed store's k. K-KPARAM: read it back OFF the store rather
            // than re-deriving it, so the follower's BAN-vs-re-anchor verdict cannot drift from
            // the bound the store itself enforces — whatever network this is.
            .securityParamK(chainDb.maxRollbackDepth())
            // adoption-latency.md Part B / Increment 3: tip-delivery-ranked retention + slow-tip
            // eviction. ADOPTION (default) is byte-identical; TIP_DELIVERY anchors to the fastest
            // tip
            // deliverers. Never touches chain adoption.
            .peerRank(peerRank)
            // #59: live big-ledger backbone the FLAG/ENFORCE trim never sheds (null -> Set::of
            // no-op).
            .bigLedgerView(bigLedgerView)
            // #137: publish adopted tips so the producer's event-driven late-spin is woken the
            // instant
            // the follow recovers. Harmless (no awaiter) when not producing.
            .tipEvents(tipEvents)
            // #168 (LX2): observe each committed switch's canonical-tip header format for the
            // auto-detect forge switch. Harmless when not producing.
            .leiosHeaderDetector(leiosHeaderDetector)
            // Producer η feed: publish the selected chain's η after each adoption (the
            // multi-peer equivalent of NodeFollower feeding the HeaderMonitor). No-op (null ->
            // empty)
            // when not producing.
            .liveEpochNonce(liveEpochNonce)
            // #197: the network's block density (f / slot-seconds; 0.05 across the nets bean
            // follows — 1 s slots) lets the stall response and the #23 liveness watch tell a WEDGE
            // (zero blocks over a freeze whose expectation clears BLIND_RECOVERY_EXPECTED_BLOCKS —
            // the Cause-B all-peers ChainSync freeze) from a genuinely quiet stretch, so a blunt
            // reconnect / diffusion shed is taken only on evidence. Recalibrated 2026-08-12: the
            // evidence is the expectation over the freeze ACTUALLY OBSERVED, not over the fixed
            // 150 s window — the latter was the constant 7.5 on every net bean runs, which made the
            // escalation unconditional and cost ~3.4 blunt reconnects/day on ordinary 154-217 s
            // mainnet inter-block gaps.
            .activeSlotsPerSecond(
                activeSlotCoeff.numerator().doubleValue()
                    / activeSlotCoeff.denominator().doubleValue())
            // #23 liveness watch: feed the read-only mempool depth (the "is the node busy?" signal)
            // and the shared shed switch. If a ~50 tx/s flood freezes the tip while the mempool
            // stays non-empty, the follow loop sheds tx-diffusion (via livenessShed, read by the
            // factory below) until the tip advances — so a full mempool can never wedge the node.
            .mempoolDepth(
                mempool == null
                    ? null
                    // PERF-11: the LOCK-FREE depth. mempool::size is synchronized, and wiring the
                    // selection tick to it let transaction ingest block chain selection — every
                    // BLOCKED thread in a flood jstack was this probe waiting on the mempool
                    // monitor. Depth is a heuristic; one committed mutation of staleness is fine.
                    : mempool::sizeLockFree)
            .livenessShed(livenessShed)
            // RCA option 3: the deep-re-anchor UTxO self-heal hook (null ⇒ no self-heal, off the
            // off-heap LSM path). The follower passes it to the trusted deep-re-anchor executor.
            .deepReanchorGuard(deepReanchorGuard)
            // Fix 1 (adopt-side stale-own-fork re-anchor): the wall-clock source + rollout mode.
            .wallClockSlot(followWallClockSlot)
            .staleForkReanchor(staleForkReanchorMode)
            .ownRelays(ownRelays)
            // P0: publish into the shared per-ChainDb pipelining the serve-path readers consult, so
            // a body-hash-verified single-block forward extension diffuses pre-commit (null ⇒ the
            // pre-P0 post-commit serve path, byte-identical to before).
            .tentativePipelining(tentativePipelining)
            .build();
    // CON-2: the same wall-clock slot ceilings every per-peer header validator — a pre-mined
    // future chain is refused before it can enter a candidate fragment (or evolve its nonce).
    // Unknown clock (no systemStart) fails open inside the validator, as before this fix.
    java.util.function.Supplier<PeerHeaderValidator> unclockedFactory = validatorFactory;
    validatorFactory =
        () -> {
          PeerHeaderValidator v = unclockedFactory.get();
          v.setWallClockSlot(followWallClockSlot);
          return v;
        };
    MultiPeerFollower follower =
        new MultiPeerFollower(
            chainDb,
            new ReorgCoordinator(chainDb, followSink),
            new MultiPeerSelection(
                com.zw3rk.bean.consensus.ChainOrder.conway(), abandonOwnForkAtEqualHeight),
            validatorFactory,
            maxPeers,
            // Stage 1 diffusion: every peer connection also serves our chain (forged blocks
            // diffuse)
            // and pushes/pulls the shared mempool over the same mux (N2nDuplex via the factory).
            MultiPeerFollower.tcpFactory(
                target.magic(),
                // #169 (Lat-1): serve outbound-duplex peers from the fast path too, so a multi-peer
                // producer (e.g. leios) rolls its forged header forward at forge-time.
                // Genesis-rooted on a snapshot-less from-genesis boot (the FullNodeMain n2nReader
                // rule): while our store is empty the origin is the honest intersect for a
                // duplex peer, and answering IntersectNotFound instead makes a full-duplex peer
                // (e.g. Dingo) tear the whole connection down on its client side — aborting our
                // own follow fragment on the same mux before block 0 can land.
                new ChainDbChainReader(
                    chainDb,
                    false,
                    announceBuffer,
                    tentativePipelining,
                    fromGenesisSeed != null && snapshotStateBytes == null),
                mempool,
                diffusion,
                consumers,
                rttTracker,
                // LF-8 (#187): tag diffused txids/txs with the LIVE tip era arm, so a leios
                // producer
                // past the Conway→Dijkstra fork diffuses its (reshaped, 3-element) mempool txs
                // under
                // the Dijkstra arm — else the peer routes the 3-element body to its Conway GenTx
                // decoder, DeserialiseFailure-s, and the pool-reg tx never lands. Mirrors the
                // single-peer NodeFollower path's () -> currentEraIndex(chainDb).
                NodeFollower.cachedEraIndexSupplier(chainDb),
                // #23: the SAME shed switch the follow loop engages — while it is engaged every
                // outbound duplex pauses TxSubmission2 serving, shedding the load starving
                // consensus.
                livenessShed::shedding,
                // ZD222: only the operator-configured peers (--peers roots and the target) keep
                // the unbounded post-AwaitReply wait; discovered peers get upstream's per-state
                // ChainSync timeouts.
                java.util.Set.copyOf(trustAnchors)::contains),
            seedPoint, // #78: the fold's seed point — the nonce checkpoint's settled tip, or the
            // snapshot base — so a resume never re-derives η across a stale-db gap
            5_000,
            followConfig);
    // A2.4 of the de-static plan: follower.ingestActivity(...) is deliberately left unwired
    // here — its default is already TxIngestActivity.shared(), byte-identical to today, and
    // threading a registry through this method's already-large parameter list for a value that
    // resolves to the same object was not worth it.
    // #76: publish the follower so the sticky wrapper (built before the follower existed) can read
    // per-peer tip-delivery recency through followerRef. Null when --peers is static (no wrapper).
    if (followerRef != null) {
      followerRef.set(follower);
    }
    // H1: the shutdown hook seals this checkpointer and aligns the overlay and ledger checkpoints
    // with the block it names (ShutdownCheckpointAlignment).
    if (nonceCheckpointer != null) {
      follower.setNonceCheckpointSeal(
          ceiling -> nonceCheckpointer.sealAtSettledTip(chainDb, ceiling));
    }
    // RT2: seed every later peer from the newest settled nonce checkpoint this process wrote, built
    // exactly as a restart builds its seed from that file (the checkpoint's η, epoch and op-cert
    // counters; the snapshot's static-stake gate epoch and pool distribution; the same wrappers).
    // History retention then prunes below the boot seed without banning the peers that connect
    // afterwards; the pruner's floor is this seed (MultiPeerFollower#validatorSeedFloorSlot).
    if (snapshotStateBytes != null && nonceCheckpointer != null) {
      final java.util.concurrent.atomic.AtomicReference<MultiPeerFollower.ValidatorSeed> liveSeed =
          new java.util.concurrent.atomic.AtomicReference<>();
      follower.setLiveValidatorSeed(
          () -> {
            Optional<PraosNonceCheckpoint> ck =
                nonceCheckpointer
                    .latestCheckpoint()
                    .filter(c -> checkpointStateMatchesPoint(epochs, c));
            if (ck.isEmpty()) {
              return Optional.empty();
            }
            PraosNonceCheckpoint c = ck.get();
            MultiPeerFollower.ValidatorSeed cached = liveSeed.get();
            if (cached != null && java.util.Arrays.equals(cached.point().hash(), c.hash())) {
              return Optional.of(cached);
            }
            java.util.function.Supplier<PeerHeaderValidator> fromCheckpoint =
                withCompleteOcertBaseline(
                    withPerSlotHeaderBound(
                        validatorFactory(
                            c.nonces(),
                            c.epoch(),
                            new HashMap<>(c.opcertCounters()),
                            leadershipGateEpoch,
                            poolDistr,
                            epochs,
                            praos,
                            liveDistribution,
                            snapshotQueryStateForOcert,
                            chainQueryStateForOcert,
                            vrfKeyBinding,
                            leiosParamsForEpoch),
                        branchBlockValidator));
            MultiPeerFollower.ValidatorSeed fresh =
                new MultiPeerFollower.ValidatorSeed(
                    Point.at(c.slot(), c.hash()),
                    () -> {
                      PeerHeaderValidator v = fromCheckpoint.get();
                      v.setWallClockSlot(followWallClockSlot);
                      return v;
                    });
            liveSeed.set(fresh);
            return Optional.of(fresh);
          });
    }
    // A1: install the ledger gate on every reorg executor this follower builds. Default posture is
    // ENFORCE since C5 (-Dcardano.bean.multipeer.ledgerGate=off|monitor|enforce): a branch is
    // judged
    // before it is adopted, and a branch that fails phase-1 is refused. Monitor (explicit opt-in)
    // is persist-only and is deliberately NOT a claim that the branch was validated.
    // L-A1: the decision lives in MultiPeerBranchLedgerGate.configure so a test drives the same
    // code, and EVERY outcome is logged — including the two that used to be silent (no validator,
    // and mode=off), because a safety gate that is quietly not installed reads exactly like one
    // that is.
    MultiPeerBranchLedgerGate.Mode gateMode = MultiPeerBranchLedgerGate.configuredMode();
    MultiPeerBranchLedgerGate gate =
        configuredGate(branchBlockValidator, gateMode, branchAncestorLedger, chainDb);
    if (gate != null) {
      follower.setBranchLedgerValidator(gate);
    }
    follower.setSyncTimers(syncTimers);
    // D-BSIZE: every verified fork block's declared block_body_size is judged by the same validator
    // (count-only unless -Dcardano.bean.blockBodySize.blockEnforce=true). No validator ⇒ no judge.
    if (branchBlockValidator != null) {
      follower.setBlockBodySizeJudge(branchBlockValidator::judgeBlockBodySize);
    }
    // WS57 L2d: publish the gate (or its absence) for /metrics, regardless of mode — an OFF/
    // unwired gate then simply reads as no series rather than stale ones from an earlier boot.
    if (ledgerGateRef != null) {
      ledgerGateRef.set(gate);
    }
    LOG.log(
        gate == null ? System.Logger.Level.WARNING : System.Logger.Level.INFO,
        MultiPeerBranchLedgerGate.installReport(gateMode, branchBlockValidator != null));
    // Register an announcing RB from the ChainSync HEADER rather than waiting for its block to be
    // applied — the header is validated whole slots earlier, and on magic-164 that lag ran 4-6
    // slots against a [announce+3, announce+7] vote window. Gated OFF by default inside the
    // follower (-Dcardano.bean.leios.announce.fromHeader); wiring it here is inert until armed.
    follower.setLeiosAnnouncementSink(leiosProducer);
    // AR4-02: wire the receive-side body-size ceiling from the served (enactment-tracked) pparams.
    // A memoized supplier re-parses only when the served CBOR changes (Enact rewrites it), so the
    // per-block cost is a reference compare. 0 (unwired query state) leaves the ceiling disabled.
    if (snapshotQueryStateForOcert != null) {
      follower.setMaxBlockBodySize(maxBlockBodySizeSource(snapshotQueryStateForOcert));
      // CON12-2: the per-slot bound in force at each candidate block's slot.
      follower.setMaxBlockBodySizeForSlot(
          maxBlockBodySizeForSlotSource(snapshotQueryStateForOcert, branchBlockValidator));
    }
    // #177 (recalibrated to peer-ahead-by-height): the follow loop's FAST stall watchdog now keys
    // on a peer being ahead BY HEIGHT (a validated candidate chain higher than our frozen tip) —
    // read from the follower's own registry — rather than a wall-clock slot lag, so no wall-clock
    // source needs wiring here. The old SlotClock source mis-fired on a low-density net (a current
    // head is legitimately far behind wall-clock every inter-block gap) and reconnect-thrashed.
    if (dynamicPeers != null) {
      long reconcileMillis = 60_000L;
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⛓⛓ multi-peer follow with bean's own Praos fork choice + LIVE ledger-peer churn "
                  + "(re-selecting every %ds; experimental --ledger-peers) + N2N diffusion: "
                  + "%d initial peer(s): %s",
              reconcileMillis / 1000, peers.size(), peers));
      follower.follow(dynamicPeers, running, reconcileMillis);
    } else {
      // FOLLOW-9 (2026-07-13 review §A): the static --peers overload now routes through the same
      // dynamic reconcile loop as --ledger-peers (a constant supplier), so it carries the full
      // stall-
      // watchdog + health-tick + reconnect recovery machinery — no longer the watchdog-less join.
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "⛓⛓ multi-peer follow over %d peer(s) with bean's own Praos fork choice "
                  + "+ N2N block/mempool diffusion + stall-watchdog/health recovery (--peers): %s",
              peers.size(), peers));
      follower.follow(peers, running);
    }
  }
}
