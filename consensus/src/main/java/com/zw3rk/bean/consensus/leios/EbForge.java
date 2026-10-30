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
package com.zw3rk.bean.consensus.leios;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosRbFields;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import java.util.ArrayList;
import java.util.List;

/**
 * Assembles the Endorser Block (and its RB-header announcement) a VRF-elected producer forges in
 * Linear Leios (CIP-0164; M8.4) — the freeze-independent half of "forge RB+EB". Given the
 * producer's mempool transaction references and the {@code S_EB-tx} byte budget, it greedily packs
 * references (in mempool order, keeping dependent txs ordered) until the next would exceed the
 * budget, then announces the resulting EB via {@link LeiosRbFields} (its hash + structure size).
 *
 * <p>This is the EB/announcement assembly only; the surrounding RB block-body assembly + KES
 * signing over the Dijkstra header is the gated, byte-exact part (M8.4 live, on the testnet CDDL).
 * The referenced transactions are diffused/served separately ({@code LeiosFetch}).
 */
public final class EbForge {

  private EbForge() {}

  /** The forge output: the EB to diffuse, and the RB-header fields announcing it. */
  public record ForgeResult(EndorserBlock eb, LeiosRbFields rbFields) {}

  /**
   * Forge an EB from {@code candidates} (in priority order) within {@code maxEbTxBytes}, and the RB
   * fields announcing it. {@code certifiesPrevious} sets the {@code certified_eb} bit (true when
   * this RB also embeds a certificate for an earlier EB).
   */
  public static ForgeResult forge(
      List<EndorserBlock.TxRef> candidates, long maxEbTxBytes, boolean certifiesPrevious) {
    if (maxEbTxBytes < 0) {
      throw new IllegalArgumentException("maxEbTxBytes must be non-negative: " + maxEbTxBytes);
    }
    List<EndorserBlock.TxRef> packed = new ArrayList<>();
    long total = 0;
    for (EndorserBlock.TxRef ref : candidates) {
      if (total + ref.txSize() > maxEbTxBytes) {
        break; // budget exhausted; keep mempool order (don't reorder to fit a smaller later tx)
      }
      packed.add(ref);
      total += ref.txSize();
    }
    return announce(packed, certifiesPrevious);
  }

  /**
   * {@code encodeLeiosEbMaxFramingSize}: the widest EB map header, {@code cborIntBytesSize
   * (maxBound :: Word32)} = 5 (ouroboros-consensus {@code 5cc95f4c}, {@code
   * ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Leios/Types.hs:256-257}).
   */
  private static final long EB_MAX_FRAMING_BYTES = 5;

  /**
   * Forge an EB under the Leios wire generation {@code wire}.
   *
   * <p>{@link WireGeneration#W36}: exactly {@link #forge(List, long, boolean)}; {@code
   * maxReferencesBytes} is not read.
   *
   * <p>{@link WireGeneration#W41} (rc-2026w41, ouroboros-consensus {@code 5cc95f4c}): the packed
   * prefix also keeps its reference list within {@link #w41ReferencesCapacity} of {@code
   * maxReferencesBytes}. Upstream charges each transaction {@code encodeLeiosEbItemSize} of its
   * size ({@link #referenceBytes}; {@code txEbMeasureDijkstra}, {@code
   * ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Mempool.hs:835-842})
   * against {@code leiosReferencesCapacity maxEndorserBlockReferencesSize} ({@code
   * leiosEndorserBlockCapacity}, {@code :846-871}), next to the closure's byte budget, and takes
   * the longest mempool prefix within both ({@code splitAfterTxSizeOn}, {@code
   * ouroboros-consensus/src/ouroboros-consensus/Ouroboros/Consensus/Mempool/Impl/Common.hs:684-689},
   * {@code Mempool/TxSeq.hs:223-231}). So the EB's {@code encodeLeiosEbSize} never exceeds {@code
   * min(maxReferencesBytes, 600000)}, which the forge asserts ({@code
   * Shelley/Ledger/Forge.hs:176-183}). The EB stays within bean's {@link
   * LeiosResourceLimits#MAX_TXS_PER_EB} references too, the bound every bean EB holds.
   *
   * @param maxReferencesBytes {@code maxEndorserBlockReferencesSize} in force for the EB's slot
   */
  public static ForgeResult forge(
      WireGeneration wire,
      List<EndorserBlock.TxRef> candidates,
      long maxEbTxBytes,
      long maxReferencesBytes,
      boolean certifiesPrevious) {
    if (!wire.atLeast(WireGeneration.W41)) {
      return forge(candidates, maxEbTxBytes, certifiesPrevious);
    }
    if (maxEbTxBytes < 0) {
      throw new IllegalArgumentException("maxEbTxBytes must be non-negative: " + maxEbTxBytes);
    }
    long capacity = w41ReferencesCapacity(maxReferencesBytes);
    List<EndorserBlock.TxRef> packed = new ArrayList<>();
    long total = 0;
    long references = 0;
    for (EndorserBlock.TxRef ref : candidates) {
      long reference = referenceBytes(ref.txSize());
      if (packed.size() == LeiosResourceLimits.MAX_TXS_PER_EB
          || total + ref.txSize() > maxEbTxBytes
          || references + reference > capacity) {
        break; // the longest prefix within every budget, in mempool order
      }
      packed.add(ref);
      total += ref.txSize();
      references += reference;
    }
    return announce(packed, certifiesPrevious);
  }

  /**
   * The bytes an rc-2026w41 EB's reference list may take, given {@code
   * maxEndorserBlockReferencesSize}: {@code leiosReferencesCapacity} ({@code
   * Leios/Types.hs:263-267}, the parameter less the {@value #EB_MAX_FRAMING_BYTES}-byte map header,
   * and zero for a parameter smaller than that) of the parameter clamped to {@code
   * maxLeiosEbBytesSize} = {@value LeiosResourceLimits#W41_MAX_EB_BYTES} ({@code
   * LeiosDemoOnlyTestFetch.hs:217-218}). Upstream never sees a larger parameter, because {@code
   * guardLeiosWireLimit} ({@code Shelley/Ledger/Mempool.hs:884-899}) refuses to run with one; the
   * clamp keeps the forge within what the W41 wire carries even so.
   */
  public static long w41ReferencesCapacity(long maxReferencesBytes) {
    long limit = Math.max(0L, Math.min(maxReferencesBytes, LeiosResourceLimits.W41_MAX_EB_BYTES));
    return limit - Math.min(limit, EB_MAX_FRAMING_BYTES);
  }

  /**
   * {@code encodeLeiosEbItemSize}: the bytes one reference takes in the EB's map, a 32-byte hash as
   * a byte string (34) and the size as a minimal CBOR unsigned integer ({@code
   * Leios/Types.hs:222-226}, {@code cborIntBytesSize}, {@code :276-281}).
   */
  public static long referenceBytes(long txSize) {
    return 34 + cborIntBytesSize(txSize);
  }

  /** {@code cborIntBytesSize}: the minimal CBOR head of an unsigned integer, 1, 2, 3 or 5 bytes. */
  private static long cborIntBytesSize(long n) {
    if (n < 24) {
      return 1;
    }
    if (n < 0x100) {
      return 2;
    }
    if (n < 0x10000) {
      return 3;
    }
    return 5;
  }

  /** The EB of {@code packed} and the RB-header fields announcing it. */
  private static ForgeResult announce(List<EndorserBlock.TxRef> packed, boolean certifiesPrevious) {
    // PERF-BYTES-4-4: encode once; the id and the announced size both come off these bytes.
    EndorserBlock eb = new EndorserBlock(packed);
    byte[] encoded = eb.encode();
    long ebStructSize = encoded.length; // announced_eb_size (uint32)
    LeiosRbFields rbFields =
        LeiosRbFields.announcing(Blake2b.hash256(encoded), ebStructSize, certifiesPrevious);
    return new ForgeResult(eb, rbFields);
  }
}
