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
package com.zw3rk.bean.node.mithril;


/**
 * The cardano-node {@code ImmutableDB} chunk geometry — the single, chain-wide {@code ChunkSize}
 * that decides which chunk file a slot lands in and its relative-slot index within that file. This
 * is the model bean must reproduce byte-for-byte to reconstruct {@code NNNNN.chunk/.primary/
 * .secondary} for the Mithril {@code CardanoDatabase} digest (design phase S2,
 * {@code lode/plan/bean-native-mithril.md} §2; ground truth {@code lode/research/mithril/REVIEW.md}
 * §3.2).
 *
 * <h2>Source-cited semantics (ouroboros-consensus)</h2>
 *
 * <ul>
 *   <li>{@code Storage/ImmutableDB/Chunks/Internal.hs} — {@code data ChunkSize = ChunkSize
 *       chunkCanContainEBB numRegularBlocks}. The total relative slots in a chunk is {@code
 *       numRegularBlocks} when {@code !canContainEBB}, else {@code numRegularBlocks + 1} (relative
 *       slot 0 is reserved for a possible EBB). {@code maxRelativeIndex = canContainEBB ?
 *       numRegularBlocks : numRegularBlocks - 1}.
 *   <li>{@code Chunks/Layout.hs} — {@code chunkSlotForRegularBlock}: {@code (chunk, withinChunk) =
 *       slot `divMod` numRegularBlocks}, relative index {@code = canContainEBB ? withinChunk + 1 :
 *       withinChunk}. {@code chunkSlotForBoundaryBlock} (an EBB) always maps to relative slot 0.
 *   <li>The whole chain uses <b>one</b> chunk size — {@code
 *       HardFork/Combinator/Node/InitStorage.hs}: "We use the chunk info from the first era". For
 *       {@code CardanoBlock} that first era is Byron, so the chunk size is the Byron genesis {@code
 *       EpochSlots = 10 * k} <em>even for a network with no real Byron blocks</em>, and {@code
 *       simpleChunkInfo} always sets {@code canContainEBB = true}.
 * </ul>
 *
 * <h2>Per-network chunk size (verified)</h2>
 *
 * <ul>
 *   <li><b>mainnet / preprod</b> — Byron {@code k = 2160} ⇒ {@code numRegularBlocks = 21600}.
 *   <li><b>preview</b> — Byron {@code k = 432} ⇒ {@code numRegularBlocks = 4320}. Confirmed
 *       empirically against a real preview {@code 27201} trio: block slot {@code 117508327 / 4320 =
 *       27201} (the file number) and relative slot {@code (slot mod 4320) + 1 = 8} (the first filled
 *       primary offset). Note this is the ImmutableDB <em>chunk</em> size (4320), <b>not</b> the
 *       preview <em>epoch</em> length (86400) that {@link com.zw3rk.bean.consensus.runtime.EpochSchedule}
 *       carries for the governance trigger — the two are different constants for a Byron-less net
 *       (this resolves the S3 {@code immutableFileNumber}-proxy gap flagged in {@link
 *       BeanMithrilChainObserver}).
 * </ul>
 *
 * @param numRegularBlocks the number of regular block slots in a chunk (the Byron genesis {@code 10 *
 *     k})
 * @param canContainEbb whether relative slot 0 is reserved for an epoch-boundary block (always true
 *     for {@code CardanoBlock}, whose first era is Byron)
 */
public record ImmutableChunkInfo(long numRegularBlocks, boolean canContainEbb) {

  public ImmutableChunkInfo {
    if (numRegularBlocks <= 0) {
      throw new IllegalArgumentException("numRegularBlocks must be positive: " + numRegularBlocks);
    }
  }

  /** The last valid relative-slot index within a chunk (inclusive). */
  public long maxRelativeIndex() {
    return canContainEbb ? numRegularBlocks : numRegularBlocks - 1;
  }

  /** The chunk (file) number a regular block's absolute {@code slot} lands in. */
  public long chunkNoOfSlot(long slot) {
    return slot / numRegularBlocks;
  }

  /**
   * The relative-slot index of a regular block within its chunk. Byron reserves relative slot 0 for
   * the EBB, so a regular block sits at {@code (slot mod numRegularBlocks) + 1} when {@link
   * #canContainEbb}.
   */
  public long relativeSlotOfRegularBlock(long slot) {
    long withinChunk = slot % numRegularBlocks;
    return canContainEbb ? withinChunk + 1 : withinChunk;
  }

  /**
   * The absolute first slot of {@code chunkNo} for a regular block — the inverse of {@link
   * #chunkNoOfSlot}, used to bucket bean's stored blocks into chunks.
   */
  public long firstSlotOfChunk(long chunkNo) {
    return chunkNo * numRegularBlocks;
  }

  /**
   * The chunk geometry for a named Cardano network, from the network's Byron genesis {@code 10 * k}.
   * Only the networks with a settled/verified constant are supported; pass an explicit {@code
   * ImmutableChunkInfo} for any other.
   */
  public static ImmutableChunkInfo forNetwork(String network) {
    return switch (network) {
      case "mainnet", "preprod" -> new ImmutableChunkInfo(21_600, true);
      case "preview" -> new ImmutableChunkInfo(4_320, true);
      default ->
          throw new IllegalArgumentException(
              "no verified ImmutableDB chunk size for network '"
                  + network
                  + "' — supply an explicit ImmutableChunkInfo (numRegularBlocks = Byron genesis"
                  + " 10*k, canContainEbb = true for CardanoBlock)");
    };
  }
}
