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

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;

/**
 * One block as the CardanoTransactions / CardanoDatabase backfill and incremental paths need it —
 * the common shape {@code HistoryBackfill} (reading Mithril's own archives) and bean's own settled
 * store both produce, so {@code TxRangeRootStore} and {@code ImmutableDigestCache} population code
 * is written once against this type regardless of which source fed it (interface freeze S0, {@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md} §4 I5).
 *
 * @param blockNo the block number ({@code multi_era_block.number()} upstream; draft §3.2
 *     "Unverified" flags whether an EBB shifts this — it must not)
 * @param slot the absolute slot (an EBB shares its successor's slot, matching {@link
 *     ImmutableBlock})
 * @param hash the block's 32-byte identity hash
 * @param prevHash the predecessor block's 32-byte hash, or a zero-length array only for the very
 *     first block a source can produce (the archive's configured genesis anchor, or bean's own
 *     store's earliest retained block — never for any other block)
 * @param txHashes every transaction hash in this block, in on-chain order, <b>including</b>
 *     phase-2-invalid ({@code is_valid=false}) transactions (draft §3.2, REVIEW L3) — empty for a
 *     block with no transactions (including every EBB)
 * @param rawBlock the verbatim block bytes this source read (an archive {@code .chunk} item, or
 *     bean's own {@link com.zw3rk.bean.storage.ImmutableDb.StoredBlock#body}) — kept so a
 *     consumer that also needs the bytes (e.g. {@link ImmutableFileReconstructor}) never re-fetches
 */
public record BlockSource(
    long blockNo, long slot, byte[] hash, byte[] prevHash, List<byte[]> txHashes, byte[] rawBlock) {

  /** Every hash in this record is a 32-byte Blake2b-256 identity, per {@link ImmutableBlock}. */
  public static final int HASH_SIZE = 32;

  public BlockSource {
    if (blockNo < 0) {
      throw new IllegalArgumentException("blockNo must be non-negative: " + blockNo);
    }
    if (slot < 0) {
      throw new IllegalArgumentException("slot must be non-negative: " + slot);
    }
    if (hash == null || hash.length != HASH_SIZE) {
      throw new IllegalArgumentException(
          "hash must be " + HASH_SIZE + " bytes, got " + (hash == null ? "null" : hash.length));
    }
    if (prevHash == null || (prevHash.length != 0 && prevHash.length != HASH_SIZE)) {
      throw new IllegalArgumentException(
          "prevHash must be empty (genesis) or "
              + HASH_SIZE
              + " bytes, got "
              + (prevHash == null ? "null" : prevHash.length));
    }
    for (byte[] txHash : txHashes) {
      if (txHash == null || txHash.length != HASH_SIZE) {
        throw new IllegalArgumentException(
            "every tx hash must be "
                + HASH_SIZE
                + " bytes, got "
                + (txHash == null ? "null" : txHash.length));
      }
    }
    if (rawBlock == null) {
      throw new IllegalArgumentException("rawBlock must not be null");
    }
    // byte[]-copy rule: a record must not alias its caller's arrays, at any depth — clone the
    // scalar fields and every element of the tx-hash list before freezing it.
    hash = hash.clone();
    prevHash = prevHash.clone();
    rawBlock = rawBlock.clone();
    List<byte[]> copiedTxHashes = new ArrayList<>(txHashes.size());
    for (byte[] txHash : txHashes) {
      copiedTxHashes.add(txHash.clone());
    }
    txHashes = List.copyOf(copiedTxHashes); // defensive + immutable
  }

  /** True for the first block a {@link BlockSourceStream} can produce (no known predecessor). */
  public boolean isGenesisOrAnchor() {
    return prevHash.length == 0;
  }

  /**
   * Value equality over every field, with {@link Arrays#equals(byte[], byte[])} for {@code hash},
   * {@code prevHash} and {@code rawBlock}, and element-wise {@link Arrays#equals(byte[], byte[])}
   * for {@code txHashes} (the record's default would compare every {@code byte[]} — direct or
   * inside the list — by reference, per the byte[]-copy rule).
   */
  @Override
  public boolean equals(Object o) {
    if (!(o instanceof BlockSource b)) {
      return false;
    }
    if (blockNo != b.blockNo
        || slot != b.slot
        || !Arrays.equals(hash, b.hash)
        || !Arrays.equals(prevHash, b.prevHash)
        || !Arrays.equals(rawBlock, b.rawBlock)
        || txHashes.size() != b.txHashes.size()) {
      return false;
    }
    for (int i = 0; i < txHashes.size(); i++) {
      if (!Arrays.equals(txHashes.get(i), b.txHashes.get(i))) {
        return false;
      }
    }
    return true;
  }

  @Override
  public int hashCode() {
    int h = Long.hashCode(blockNo);
    h = 31 * h + Long.hashCode(slot);
    h = 31 * h + Arrays.hashCode(hash);
    h = 31 * h + Arrays.hashCode(prevHash);
    for (byte[] txHash : txHashes) {
      h = 31 * h + Arrays.hashCode(txHash);
    }
    h = 31 * h + Arrays.hashCode(rawBlock);
    return h;
  }

  @Override
  public String toString() {
    HexFormat hex = HexFormat.of();
    return "BlockSource[blockNo="
        + blockNo
        + ", slot="
        + slot
        + ", hash="
        + hex.formatHex(hash)
        + ", prevHash="
        + (prevHash.length == 0 ? "(none)" : hex.formatHex(prevHash))
        + ", txHashes="
        + txHashes.size()
        + ", rawBlock="
        + rawBlock.length
        + "B]";
  }
}
