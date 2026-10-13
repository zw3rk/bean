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
package com.zw3rk.bean.node.sync;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ChainDb;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.List;

/**
 * The {@link SyncStore} that TURBO catch-up (lode/plan/turbo-snapshot-residue.md) advances over the
 * settled residue {@code [S, T−k]} of a snapshot-boot node — the <b>live</b> node's three durable
 * components, driven from the reused {@link FromGenesisSync} parallel-fetch pipeline:
 *
 * <ol>
 *   <li><b>witnesses</b> — each in-order settled batch is verified by {@link MultiEraReplay}'s
 *       per-signature libsodium pass, run across cores (the serial follower verifies per block on
 *       one core). The accept set is exactly cardano-node's. A batch that fails verification
 *       <b>halts</b> the catch-up <em>before</em> any live state is touched (the follower then
 *       takes over and re-validates conventionally).
 *   <li><b>UTxO</b> — each block folds into the live {@link SnapshotUtxoLsm} in chain order (the
 *       full Conway TxOut fold, idempotent per point). Settled history is linear (no reorg), so
 *       this reuses the plain forward apply — none of the multi-fork/rollback machinery the
 *       volatile follower needs.
 *   <li><b>store</b> — each block appends to the live {@link ChainDb} (raw bytes, keyed by header
 *       hash, network block number), so the follower resumes from a populated chain and the relay
 *       can backhaul.
 * </ol>
 *
 * <p><b>Praos nonce — the load-bearing handoff.</b> The follower's leader election needs the epoch
 * nonce folded through <em>every</em> header S→T−k; advancing the UTxO/store without it would
 * freeze the nonce at the snapshot epoch and false-reject (or mis-forge on) the live chain. The
 * <b>single-peer</b> path folds it here per block through the injected {@link HeaderNonceFold} —
 * the {@code HeaderMonitor}'s per-header fold — so at handoff the nonce sits at T−k where the
 * follower continues. The <b>multi-peer</b> path, whose nonce lives in per-peer validators, instead
 * supplies a no-op {@code HeaderNonceFold} here and writes a {@code PraosNonceCheckpoint} at T−k
 * <em>after</em> the run ({@code TurboResidueNonceCheckpoint}, folding the on-disk chain — so the
 * handoff is crash-robust rather than coupled to the store apply).
 *
 * <p>Not thread-safe — driven from the single {@link FromGenesisSync} store thread.
 *
 * <p><b>Not on the node path any more.</b> The node's settled catch-up uses {@link
 * SettledCatchUpStore}, which runs the follower's checks and folds through the composed core sink.
 * This class advances the UTxO directly, checks only witnesses and decodes with {@code
 * MultiEraReplay}; the fast-sync plan (section 2, V1 to V10) records why that is unsound for a
 * node. It remains only as the fixture of the engine tests that predate the stage.
 */
public final class ResidueLedgerStore implements SyncStore {

  /**
   * Advance the Praos epoch nonce by one settled header (the era-tagged block carries it).
   * Production wires the single-peer {@code HeaderMonitor}'s per-header fold (decode + fold +
   * VRF/KES monitor); a no-op is only ever valid in a test that asserts the store/UTxO advance in
   * isolation.
   */
  @FunctionalInterface
  public interface HeaderNonceFold {
    void fold(byte[] eraTaggedBlock);
  }

  /**
   * Verify a whole settled batch's vkey witnesses, returning the number that failed (0 = all
   * valid). Production wraps a {@link MultiEraReplay} via {@link #batchVerifier(MultiEraReplay)}; a
   * test supplies a lambda.
   */
  @FunctionalInterface
  public interface WitnessBatchVerifier {
    long verify(List<byte[]> eraTaggedBlocks);
  }

  /**
   * A {@link WitnessBatchVerifier} over a {@link MultiEraReplay} (per-signature libsodium, across
   * cores). Reuses the proven whole-batch witness pass; its coin-only fold over an unseeded map is
   * harmless (every input dangles, so no conservation check runs) and drives the same verified
   * path.
   */
  public static WitnessBatchVerifier batchVerifier(MultiEraReplay replay) {
    return blocks -> {
      long before = replay.witnessViolations();
      replay.applyBlocks(blocks);
      return replay.witnessViolations() - before;
    };
  }

  private final ChainDb chainDb;
  private final SnapshotUtxoLsm utxo;
  private final WitnessBatchVerifier verifier;
  private final HeaderNonceFold nonceFold;
  private final Point snapshotPoint;

  // The header hash of the last block advanced — the continuity anchor the #200 chain-link halt
  // checks each block's prev_hash against. Seeded from the live ChainDb tip when RESUMING (a prior
  // turbo pass, or a process restart, already stored some residue), else the snapshot's hash on a
  // fresh boot (so the FIRST settled block's prev_hash is checked to link onto S — a real anchor,
  // not just "empty ChainDb accepts anything"). Seeding from the tip on a resume keeps lastHash ==
  // ChainDb.tip, so the first fetched block (which links onto the tip, not S) is not mis-flagged as
  // a break.
  private byte[] lastHash;
  private long storedBlocks;
  private long chainLinkViolations;
  private long witnessViolations;

  public ResidueLedgerStore(
      ChainDb chainDb,
      SnapshotUtxoLsm utxo,
      WitnessBatchVerifier verifier,
      HeaderNonceFold nonceFold,
      Point snapshotPoint) {
    this.chainDb = chainDb;
    this.utxo = utxo;
    this.verifier = verifier;
    this.nonceFold = nonceFold;
    this.snapshotPoint = snapshotPoint;
    byte[] snapshotAnchor =
        snapshotPoint == null || snapshotPoint.isOrigin() ? null : snapshotPoint.hash();
    this.lastHash = chainDb.tip().map(b -> b.hash()).orElse(snapshotAnchor);
  }

  @Override
  public java.util.Optional<Point> resumePoint() {
    // Resume the header stream at the live chain tip if we have already stored some residue, else
    // at
    // the snapshot point S (a fresh boot ChainDb has no blocks past S yet).
    return chainDb
        .tip()
        .map(b -> Point.at(b.slotNo(), b.hash()))
        .or(() -> java.util.Optional.ofNullable(snapshotPoint));
  }

  @Override
  public void applyAndStore(List<byte[]> eraTaggedBlocks) {
    // Phase 1 — witness verification over the whole settled batch, per signature across cores (the
    // CPU win). If any witness is invalid, HALT before touching live state: the follower will
    // re-validate the residue conventionally.
    long batchViolations = verifier.verify(eraTaggedBlocks);
    if (batchViolations > 0) {
      witnessViolations += batchViolations;
      throw new ProtocolException(
          "settled-residue batch failed witness verification ("
              + batchViolations
              + ") — halting turbo before advancing live state; the follower re-validates");
    }
    // Phase 2 — advance the live nonce, ChainDb, and LSM UTxO in strict chain order. A chain-link
    // break HALTS the catch-up BEFORE folding the non-linking block into the nonce/UTxO/store —
    // symmetric with the witness halt above, and load-bearing: turbo folds these settled headers
    // into the Praos η the producer forges with, so a gap folded into η (a short/partial/misaligned
    // fetch that slipped past the fetch guard, or a batch delivered out of continuity) would freeze
    // or corrupt the epoch nonce = an orphaned epoch (#200; the 2026-07-20 mainnet shadow's
    // chainLinkViol=80). Settled history NEVER has a real break, so this is a defence, not an
    // expected path: the follower then re-validates from the last linking tip, exactly as it does
    // after a witness halt. The linking prefix already folded is consistent (each block linked when
    // folded), so lastHash / ChainDb.tip stay in lock-step and the resume is clean.
    //
    // C20: a prev_hash that is the genesis marker (CBOR null, read as an empty array) names no
    // block. It used to be exempt from the comparison, so such a block had its header folded into
    // the nonce before the ChainDb refused it. It now links only where the anchor itself is the
    // empty hash (cardano-ledger prtlSeqChecks, TPraos/Rules/Prtcl.hs).
    for (byte[] block : eraTaggedBlocks) {
      Meta m = decodeMeta(block);
      if (lastHash != null && !Arrays.equals(m.prevHash, lastHash)) {
        chainLinkViolations++;
        throw new ProtocolException(
            "settled-residue chain-link break at block "
                + m.blockNo
                + " — its prev_hash does not link onto the stored tip; halting turbo before folding"
                + " the nonce over a gap (the follower re-validates from the tip)");
      }
      // Nonce first (mirrors the follower: header monitor folds before adopt), then store, then
      // UTxO. Reaching here means m links onto lastHash, so all three advance in lock-step.
      nonceFold.fold(block);
      boolean linked =
          chainDb.addBlock(
              new ChainDb.Block(m.blockNo, m.slot, m.hash, m.prevHash, m.ns8Header, block));
      if (!linked) {
        // Unreachable given the prev_hash check above (the ChainDb tip == lastHash on the turbo
        // path), but a defensive halt: never fold the UTxO / advance past a block the ChainDb
        // refused to link. The nonce was folded just above, so we must stop the whole run here — a
        // partially-folded block is exactly the corruption we refuse; the follower re-derives η.
        chainLinkViolations++;
        throw new ProtocolException(
            "settled-residue block "
                + m.blockNo
                + " did not extend the live ChainDb — halting"
                + " turbo (the follower re-validates from the tip)");
      }
      utxo.applyBlock(new LedgerPoint(m.slot, m.hash), block);
      lastHash = m.hash;
      storedBlocks++;
    }
  }

  @Override
  public long storedBlocks() {
    return storedBlocks;
  }

  /**
   * A-HIGH-08: the live ChainDb tip's NETWORK block number — the durable height a restart resumes
   * from, which {@link #storedBlocks()} (a this-run counter) cannot express. Empty only for a fresh
   * boot with no residue stored past the snapshot point yet.
   */
  @Override
  public java.util.OptionalLong storedTipBlockNo() {
    return chainDb
        .tip()
        .map(b -> java.util.OptionalLong.of(b.blockNo()))
        .orElseGet(java.util.OptionalLong::empty);
  }

  @Override
  public long chainLinkViolations() {
    return chainLinkViolations;
  }

  @Override
  public long witnessViolations() {
    return witnessViolations;
  }

  /**
   * One settled block's chain metadata: network block number, slot, hashes, and the <b>ns8
   * era-tagged</b> header ({@code [telescopeIndex, #6.24(header)]}) stored in the {@link ChainDb}.
   */
  private record Meta(long blockNo, long slot, byte[] hash, byte[] prevHash, byte[] ns8Header) {}

  /**
   * Extract (blockNo, slot, hash, prevHash, ns8Header) from an era-tagged <b>segwit</b> block. The
   * snapshot-residue is post-Conway (arm ≥ 2) by construction — a Byron block cannot appear after a
   * Conway snapshot — so a pre-segwit arm is a hard error rather than a silent skip.
   *
   * <p>The header is re-wrapped into the ns8 form the live follower stores ({@code
   * MultiPeerFollower.ns8Wrap}) rather than the bare {@code eraBlock[0]} Praos header, so every
   * ChainDb reader — the ChainSync re-serve, {@code chainDbTipView}, and the settled-nonce /
   * multi-peer #78 checkpoint folds — can {@link
   * com.zw3rk.bean.network.protocols.chainsync.BlockHeader#decode} it uniformly (a bare header
   * throws on the era {@code readUInt}). The {@code cardanoBlock} arm (Conway 7) is one above the
   * ns8 telescope index (Conway 6), so it is converted via {@link Era#forBlockArm}.
   */
  private static Meta decodeMeta(byte[] eraTaggedBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader(); // [arm, eraBlock]
    int arm = (int) r.readUInt();
    if (arm < 2) {
      throw new ProtocolException(
          "unexpected pre-segwit (Byron) block arm " + arm + " in a Conway-snapshot residue");
    }
    r.readArrayHeader(); // eraBlock = [header, bodies, witnessSets, aux, invalid?]
    byte[] bareHeader = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    EraHeaderPoint p = EraHeaderPoint.fromSegwitHeader(arm, bareHeader);
    int telescopeIndex = Era.forBlockArm(arm).map(Era::telescopeIndex).orElse(arm);
    byte[] ns8Header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(telescopeIndex)
            .writeCborInCbor(bareHeader)
            .toByteArray();
    return new Meta(p.blockNo(), p.slot(), p.headerHash(), p.prevHash(), ns8Header);
  }
}
