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
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;
import com.zw3rk.bean.node.mithril.ImmutableBlock;
import com.zw3rk.bean.node.mithril.ImmutableChunkInfo;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import com.zw3rk.bean.node.mithril.MithrilImmutableDigester;
import com.zw3rk.bean.storage.ImmutableDb;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Consumer;

/**
 * The peer tool's gate (C7, option 1B of the import residue design; owner ruling 2026-10-14, "Per
 * chunk, before storing"): the blocks the peers serve are held per immutable chunk, the chunk's
 * three files are rebuilt from them byte for byte ({@link MithrilImmutableDigester}, the Mithril
 * signer's own reconstruction), and only when all three equal the Mithril-certified files ({@link
 * CertifiedChunkDigests#requireTrio}) are the chunk's blocks handed to the {@link ChainStore}. At
 * most one chunk is held.
 *
 * <p><b>Why the rebuilt files are the certified ones.</b> A cardano-node serves a block over
 * BlockFetch as the raw bytes it reads from its own chunk file: ouroboros-consensus {@code
 * blockFetchServer} streams {@code getSerialisedBlockWithPoint} ({@code
 * MiniProtocol/BlockFetch/Server.hs:84-85} at {@code 0ce94ef21}), which is {@code Serialised <$>
 * GetRawBlock} ({@code Storage/ChainDB/API.hs:665-667}), the block's byte range of the chunk file
 * ({@code Storage/ImmutableDB/Impl/Iterator.hs:638}), sent as CBOR-in-CBOR ({@code
 * HardFork/Combinator/Serialisation/SerialiseNodeToNode.hs:136-140}: {@code encodeNodeToNode _ _ =
 * Serialise.encode}). {@link FromGenesisSync} strips that tag and stores the bytes inside, so the
 * blocks of a chunk, concatenated, are the chunk file. Every byte of a block is therefore covered,
 * the Byron body included: a Byron body swapped under its genuine header (which the chain link and
 * the fold cannot see) changes the chunk file and is refused here (X30).
 *
 * <p><b>Where a run ends.</b> The newest chunks are not certified yet. When the first block of a
 * chunk past the certified tip arrives, the last certified chunk is checked and stored and the
 * store throws {@link CertifiedTipReached}: the import stops there and the node's own follow takes
 * the rest. Blocks held when a run ends otherwise (a {@code --max}, a peer at its tip) belong to a
 * chunk that is not complete; they are not stored, and the next run fetches them again.
 *
 * <p><b>A chunk with no block</b> (the chain skipped it; preprod has 164) must be certified as the
 * empty trio. A store that already holds the first blocks of the chunk the next block falls in (a
 * run that ended mid-chunk with an older build, or a crash during an append) has that stored part
 * read back and checked with the rest; a store pruned below it cannot be checked and is refused.
 *
 * <p>Per-phase timer, default off ({@code -Dcardano.bean.sync.certify.timers=true}): block decode,
 * chunk rebuild, SHA-256 compare, store, and the most bytes held ({@link #timerLine}).
 *
 * <p>Not thread-safe: driven from the one store thread of {@link FromGenesisSync}, like {@link
 * ChainStore}.
 */
public final class CertifiedChunkStore implements SyncStore {

  /**
   * The import reached the certified tip: the last certified chunk is stored, and nothing past it
   * will be. A normal end of an import run, never a refusal of what was served.
   */
  public static final class CertifiedTipReached extends RuntimeException {
    CertifiedTipReached(long lastChunk) {
      super(
          "reached the certified tip: chunk "
              + lastChunk
              + " is the newest chunk the Mithril-certified list covers");
    }
  }

  private final ChainStore store;
  private final ImmutableDb db;
  private final CertifiedChunkDigests certified;
  private final ImmutableChunkInfo info;
  private final MithrilImmutableDigester digester;
  private final boolean timed;

  private final List<ImmutableBlock> held = new ArrayList<>(); // the blocks of heldChunk, in order
  private int heldStored; // the leading held blocks the store already holds (a resumed chunk)
  private long heldBytes;
  private long heldChunk = -1; // -1 until the first block of this run
  private boolean tipReached;
  private long chunksStored;

  private long decodeNanos;
  private long rebuildNanos;
  private long compareNanos;
  private long storeNanos;
  private long heldBytesMax;

  public CertifiedChunkStore(
      ChainStore store, ImmutableDb db, CertifiedChunkDigests certified, ImmutableChunkInfo info) {
    this(store, db, certified, info, Boolean.getBoolean(CertifiedChunkSource.TIMERS_PROPERTY));
  }

  CertifiedChunkStore(
      ChainStore store,
      ImmutableDb db,
      CertifiedChunkDigests certified,
      ImmutableChunkInfo info,
      boolean timed) {
    this.store = Objects.requireNonNull(store, "store");
    this.db = Objects.requireNonNull(db, "db");
    this.certified = Objects.requireNonNull(certified, "certified");
    this.info = Objects.requireNonNull(info, "info");
    this.digester = new MithrilImmutableDigester(info);
    this.timed = timed;
  }

  /**
   * One block as a chunk file holds it: its slot, whether it is a Byron epoch boundary block, its
   * epoch, its header hash, and its bytes, which are the chunk-file item. A Byron block's absolute
   * slot is counted in Byron epochs of the chunk size (the chunk size is the Byron {@code
   * EpochSlots}, {@link ImmutableChunkInfo}).
   */
  public static ImmutableBlock immutableBlock(byte[] eraTaggedBlock, ImmutableChunkInfo info) {
    CborReader r = new CborReader(MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader(); // [arm, eraBlock]
    long rawArm = r.readUInt();
    if (rawArm < 0 || rawArm > 8) {
      throw new ProtocolException(
          "[CERT] chunk block has an out-of-range cardanoBlock era arm "
              + Long.toUnsignedString(rawArm)
              + " (arms run 0–8, Dijkstra); refusing a tag that would narrow to another era");
    }
    int arm = (int) rawArm;
    if (arm < 2) {
      ByronBlock b = ByronBlock.decode(eraTaggedBlock);
      return new ImmutableBlock(
          b.absoluteSlot(info.numRegularBlocks()), b.ebb(), b.epoch(), b.hash(), eraTaggedBlock);
    }
    r.readArrayHeader(); // eraBlock = [header, ...]
    byte[] header = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    EraHeaderPoint p = EraHeaderPoint.fromSegwitHeader(arm, header);
    return new ImmutableBlock(p.slot(), false, 0, p.headerHash(), eraTaggedBlock);
  }

  @Override
  public void applyAndStore(List<byte[]> eraTaggedBlocks) {
    if (tipReached) {
      throw new CertifiedTipReached(certified.chunkCount() - 1);
    }
    long t0 = timed ? System.nanoTime() : 0;
    List<ImmutableBlock> blocks =
        eraTaggedBlocks.parallelStream().map(b -> immutableBlock(b, info)).toList();
    if (timed) {
      decodeNanos += System.nanoTime() - t0;
    }
    for (int i = 0; i < blocks.size(); i++) {
      ImmutableBlock b = blocks.get(i);
      long chunkNo = b.chunkNo(info);
      if (heldChunk < 0) {
        startAt(chunkNo);
      } else if (chunkNo < heldChunk) {
        throw new ProtocolException(
            "[CERT] a block of chunk "
                + chunkNo
                + " (slot "
                + b.slot()
                + ") follows blocks of chunk "
                + heldChunk
                + " — refusing the batch");
      } else if (chunkNo > heldChunk) {
        storeHeldChunk();
        advance(heldChunk + 1, chunkNo);
      }
      held.add(b);
      heldBytes += eraTaggedBlocks.get(i).length;
      heldBytesMax = Math.max(heldBytesMax, heldBytes);
    }
  }

  /** The first block of this run falls in {@code chunkNo}: place it against the stored tip. */
  private void startAt(long chunkNo) {
    Optional<ImmutableDb.StoredBlock> tip = db.tip();
    if (tip.isEmpty()) {
      advance(0, chunkNo);
      return;
    }
    long tipChunk = immutableBlock(tip.get().body(), info).chunkNo(info);
    if (chunkNo < tipChunk) {
      throw new ProtocolException(
          "[CERT] the first block served lies in chunk "
              + chunkNo
              + ", before the stored tip's chunk "
              + tipChunk
              + " — refusing the batch");
    }
    if (chunkNo > tipChunk) {
      advance(tipChunk + 1, chunkNo);
      return;
    }
    if (chunkNo >= certified.chunkCount()) {
      reachTip();
    }
    loadStoredPart(tip.get(), chunkNo);
    heldChunk = chunkNo;
  }

  /**
   * The store already holds the first blocks of {@code chunkNo}: read them back, so the chunk is
   * checked whole. They stay stored either way; a mismatch refuses the chunk and the run.
   */
  private void loadStoredPart(ImmutableDb.StoredBlock tip, long chunkNo) {
    Deque<ImmutableBlock> part = new ArrayDeque<>();
    long bytes = 0;
    for (long n = tip.blockNo(); n >= 0; n--) {
      long blockNo = n;
      byte[] body =
          db.atNumber(n)
              .orElseThrow(
                  () ->
                      new IllegalStateException(
                          "chunk "
                              + chunkNo
                              + " cannot be checked against the certified list: the store no"
                              + " longer holds its stored block "
                              + blockNo
                              + ". Start a new store."))
              .body();
      ImmutableBlock b = immutableBlock(body, info);
      if (b.chunkNo(info) != chunkNo) {
        break;
      }
      part.addFirst(b);
      bytes += body.length;
    }
    held.addAll(part);
    heldStored = part.size();
    heldBytes = bytes;
  }

  /**
   * The next block falls in {@code chunkNo}: every chunk from {@code next} up to it holds no block
   * and must be certified as empty, and {@code chunkNo} itself must be certified.
   */
  private void advance(long next, long chunkNo) {
    for (long k = next; k < chunkNo; k++) {
      if (k >= certified.chunkCount()) {
        reachTip();
      }
      certified.requireTrio(
          k,
          new ImmutableFileReconstructor.Trio(
              new byte[0],
              ImmutableFileReconstructor.primaryBytes(List.of(), info, true),
              new byte[0]));
    }
    if (chunkNo >= certified.chunkCount()) {
      reachTip();
    }
    heldChunk = chunkNo;
  }

  private void reachTip() {
    tipReached = true;
    throw new CertifiedTipReached(certified.chunkCount() - 1);
  }

  /**
   * A block of a later chunk arrived, so {@link #heldChunk} is complete: rebuild its files, require
   * the certified ones, then store the blocks the store does not hold yet.
   */
  private void storeHeldChunk() {
    long t0 = timed ? System.nanoTime() : 0;
    ImmutableFileReconstructor.Trio trio = digester.reconstructChunk(heldChunk, held, true);
    long t1 = timed ? System.nanoTime() : 0;
    certified.requireTrio(heldChunk, trio);
    long t2 = timed ? System.nanoTime() : 0;
    List<byte[]> fresh = new ArrayList<>(held.size() - heldStored);
    for (int i = heldStored; i < held.size(); i++) {
      fresh.add(held.get(i).body());
    }
    held.clear();
    heldStored = 0;
    heldBytes = 0;
    if (!fresh.isEmpty()) {
      store.applyAndStore(fresh);
    }
    chunksStored++;
    if (timed) {
      long t3 = System.nanoTime();
      rebuildNanos += t1 - t0;
      compareNanos += t2 - t1;
      storeNanos += t3 - t2;
    }
  }

  /** The validating store behind this check. */
  public ChainStore chainStore() {
    return store;
  }

  /** Whether the run stopped at the certified tip with the last certified chunk stored. */
  public boolean certifiedTipReached() {
    return tipReached;
  }

  /** The last chunk the certified list covers. */
  public long lastCertifiedChunk() {
    return certified.chunkCount() - 1;
  }

  /** Chunks checked and stored by this run. */
  public long chunksStored() {
    return chunksStored;
  }

  /** Blocks held (fetched, not yet stored) because their chunk is not complete. */
  public int heldBlocks() {
    return held.size() - heldStored;
  }

  /** The chunk the held blocks belong to, or -1. */
  public long heldChunk() {
    return heldChunk;
  }

  /** The check's timer line, or empty when the timer is off. */
  public String timerLine() {
    if (!timed) {
      return "";
    }
    return String.format(
        "certify: chunks=%d decode=%.1f ms rebuild=%.1f ms sha256+compare=%.1f ms store=%.1f ms"
            + " heldMax=%d bytes",
        chunksStored,
        decodeNanos / 1e6,
        rebuildNanos / 1e6,
        compareNanos / 1e6,
        storeNanos / 1e6,
        heldBytesMax);
  }

  @Override
  public Optional<Point> resumePoint() {
    return store.resumePoint();
  }

  @Override
  public long storedBlocks() {
    return store.storedBlocks();
  }

  @Override
  public long chainLinkViolations() {
    return store.chainLinkViolations();
  }

  @Override
  public long witnessViolations() {
    return store.witnessViolations();
  }

  @Override
  public void onPoolRelays(Consumer<List<String>> sink) {
    store.onPoolRelays(sink);
  }
}
