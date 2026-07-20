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
import com.zw3rk.bean.ledger.byron.ByronBlock;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * The streaming validate-and-store core of the from-genesis sync (M8-net, stage 1). A batch of
 * era-tagged blocks (as BlockFetch delivers them, in chain order) is:
 *
 * <ol>
 *   <li><b>ledger-validated</b> — UTXOW witnesses + ADA conservation, via the proven {@link
 *       MultiEraReplay} (the 37.5-min from-genesis engine);
 *   <li><b>chain-linked</b> — each block's {@code prev_hash} must equal the previously stored
 *       block's header hash (continuity; a break is counted, never silently accepted);
 *   <li><b>stored</b> — appended to the {@link ImmutableDb} in chain order, keyed by header hash,
 *       so the settled chain is rebuilt from the network and survives a restart.
 * </ol>
 *
 * <p>Block numbers in the store are this builder's own monotonic counter (bean's ImmutableDb format
 * is independent of the network's block numbering — it only requires +1 per append). Consensus
 * (header) enforcement is layered separately (the staking-ledger long pole); this core does the
 * ledger + structural-continuity half.
 *
 * <p>All eras: segwit (Shelley→Conway, arms 2–7) via {@link EraHeaderPoint}; Byron (arms 0/1, EBB +
 * main) via {@link ByronBlock} — we hold the full block, so its slot/hash/prev_hash come straight
 * from the proven full-block decode (no separate header decode needed). Byron slots-per-epoch is a
 * network parameter (mainnet 21600).
 *
 * <p>Not thread-safe: drive from one sync thread (the {@link MultiEraReplay} fold is sequential).
 */
public final class ChainStore implements SyncStore {

  /** Byron slots per epoch on mainnet/Preprod (the {@code ProtocolConstants.k * 10} schedule). */
  public static final long MAINNET_BYRON_SLOTS_PER_EPOCH = 21600;

  private final MultiEraReplay replay;
  private final ImmutableDb db;
  private final long byronSlotsPerEpoch;

  private long nextBlockNo;
  private byte[] lastHash; // header hash of the last stored block; null when the store is empty
  private long storedBlocks;
  private long chainLinkViolations;

  /** Mainnet-default Byron epoch length (21600). */
  public ChainStore(MultiEraReplay replay, ImmutableDb db) {
    this(replay, db, MAINNET_BYRON_SLOTS_PER_EPOCH);
  }

  public ChainStore(MultiEraReplay replay, ImmutableDb db, long byronSlotsPerEpoch) {
    this.replay = replay;
    this.db = db;
    this.byronSlotsPerEpoch = byronSlotsPerEpoch;
    // Resume: continue numbering after the stored TIP — `tip.blockNo()+1`, exactly what
    // ImmutableDb.append expects next. NOT db.size() (the distinct-hash count): if a buggy run ever
    // re-appended already-stored blocks, their duplicate hashes leave size() frozen below the tip,
    // so size() would mis-number the next append and crash with an out-of-order append (M8-net
    // #28).
    this.nextBlockNo = db.tip().map(b -> b.blockNo() + 1).orElse(0L);
    this.lastHash = db.tip().map(ImmutableDb.StoredBlock::hash).orElse(null);
  }

  /**
   * The ChainSync intersect point to resume the header stream from — the stored tip (its slot +
   * header hash) — or empty for a fresh store. Resuming the header stream <em>at the tip</em> (not
   * at {@link Point#ORIGIN}) is what makes a restart fetch only the new blocks instead of
   * re-streaming the whole chain from genesis and re-appending what is already stored (M8-net #28).
   */
  public Optional<Point> resumePoint() {
    return db.tip().map(b -> Point.at(b.slotNo(), b.hash()));
  }

  /** The block number the next {@link #applyAndStore} append will use (the resumed tip + 1). */
  public long nextBlockNo() {
    return nextBlockNo;
  }

  /** One block's chain-point metadata + its verbatim header bytes (for re-serving). */
  private record Meta(long slot, byte[] hash, byte[] prevHash, byte[] header) {}

  /**
   * Validate a batch of era-tagged blocks (in chain order) and append them to the store. The whole
   * batch's witnesses verify in one parallel pass ({@link MultiEraReplay#applyBlocks}); then each
   * block is chain-link-checked and appended.
   */
  public void applyAndStore(List<byte[]> eraTaggedBlocks) {
    // Phase 1 — ledger validation (UTXOW + conservation + UTxO fold) over the whole batch.
    replay.applyBlocks(eraTaggedBlocks);
    // Phase 2 — compute each block's (slot, hash, prevHash, header) in PARALLEL. The per-block
    // Blake2b header hash is pure + independent and was a serial store cost; the parallel map keeps
    // encounter order so the in-order append below is unchanged (M8-net #29).
    List<Meta> metas = eraTaggedBlocks.parallelStream().map(this::decodeMeta).toList();
    // Phase 3 — chain-link + persist, in order. Append the whole batch without a per-block fsync,
    // then fsync once at the end — the throughput lever for tiny (Byron) blocks, where a fsync per
    // block otherwise dominates. Crash-safe for a bulk sync: a power loss drops the un-fsync'd
    // tail,
    // which the next run re-fetches from the last stored block.
    for (int i = 0; i < metas.size(); i++) {
      Meta m = metas.get(i);
      if (lastHash != null && m.prevHash().length > 0 && !Arrays.equals(m.prevHash(), lastHash)) {
        chainLinkViolations++;
        System.out.printf(
            "[CLINK] storedBlocks=%d slot=%d prevHash=%s expectedLast=%s%n",
            storedBlocks,
            m.slot(),
            HexFormat.of().formatHex(m.prevHash(), 0, Math.min(8, m.prevHash().length)),
            HexFormat.of().formatHex(lastHash, 0, Math.min(8, lastHash.length)));
      }
      db.append(nextBlockNo, m.slot(), m.hash(), m.header(), eraTaggedBlocks.get(i), false);
      nextBlockNo++;
      storedBlocks++;
      lastHash = m.hash();
    }
    db.sync();
  }

  /** Extract (slot, hash, prevHash, header) from an era-tagged block — Byron or segwit. */
  private Meta decodeMeta(byte[] eraTaggedBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader(); // [arm, eraBlock]
    int arm = (int) r.readUInt();
    if (arm < 2) {
      // Byron (0 EBB / 1 main): the proven full-block decode gives slot/hash/prev_hash.
      ByronBlock b = ByronBlock.decode(eraTaggedBlock);
      return new Meta(
          b.absoluteSlot(byronSlotsPerEpoch), b.hash(), b.prevHash(), byronHeaderBytes(r));
    }
    r.readArrayHeader(); // eraBlock = [header, bodies, witnessSets, aux, invalid?]
    byte[] header = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    EraHeaderPoint p = EraHeaderPoint.fromSegwitHeader(arm, header);
    return new Meta(p.slot(), p.headerHash(), p.prevHash(), header);
  }

  /**
   * The verbatim Byron header bytes (element 0 of the block's {@code [header, body, extra]} inner
   * array) — for re-serving. {@code r} is positioned just past the {@code [tag, …]} arm.
   */
  private static byte[] byronHeaderBytes(CborReader r) {
    byte[] inner = r.readRawItem().toArray(ValueLayout.JAVA_BYTE); // [header, body, extra]
    CborReader ir = new CborReader(MemorySegment.ofArray(inner));
    ir.readArrayHeader();
    return ir.readRawItem().toArray(ValueLayout.JAVA_BYTE);
  }

  /** Blocks appended to the store this run + over its lifetime. */
  public long storedBlocks() {
    return storedBlocks;
  }

  /**
   * Blocks whose {@code prev_hash} did not match the previously stored block (0 on a clean chain).
   */
  public long chainLinkViolations() {
    return chainLinkViolations;
  }

  /** The underlying validating replay — for its witness/conservation counters. */
  public MultiEraReplay replay() {
    return replay;
  }

  /** Blocks that carried an invalid vkey witness — the validating replay's counter (SyncStore). */
  @Override
  public long witnessViolations() {
    return replay.witnessViolations();
  }

  /** Register the ledger-peer relay sink on the validating replay (SyncStore). */
  @Override
  public void onPoolRelays(java.util.function.Consumer<List<String>> sink) {
    replay.onPoolRelays(sink);
  }
}
