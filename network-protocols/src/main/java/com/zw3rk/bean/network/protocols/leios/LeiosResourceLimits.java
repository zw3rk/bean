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
package com.zw3rk.bean.network.protocols.leios;

/**
 * Shared decoded-resource limits for the pre-freeze Linear Leios wire, per {@link WireGeneration}.
 *
 * <p>The un-suffixed constants are the {@link WireGeneration#W36} values, the limits bean has
 * always applied; the {@code W41_} constants are the rc-2026w41 values.
 */
public final class LeiosResourceLimits {

  private LeiosResourceLimits() {}

  /**
   * Maximum transactions or references in one Endorser Block.
   *
   * <p>Derived by pinned upstream revision {@code
   * ouroboros-consensus@e013c2003613af1bf675350572fa0b6752ae56ea} in {@code LeiosDemoTypes.hs}: a
   * 500,000-byte EB budget divided by the 36-byte minimum reference, after message and sequence
   * overhead.
   */
  public static final int MAX_TXS_PER_EB = 13_888;

  /** Largest Word16 bitmap chunk accepted by the same pinned upstream implementation. */
  public static final int MAX_BITMAP_CHUNK = MAX_TXS_PER_EB / Long.SIZE;

  /** Number of strictly ascending chunks in the inclusive {@link #MAX_BITMAP_CHUNK} domain. */
  public static final int MAX_BITMAP_ENTRIES = MAX_BITMAP_CHUNK + 1;

  /**
   * Maximum committee votes accepted in one decoded LeiosNotify vote batch ({@code MsgLeiosVotes}).
   *
   * <p>Defense in depth, <b>not</b> a pinned upstream constant: the demo server sends singleton
   * batches and a Leios committee is three orders of magnitude smaller than this, so the ceiling
   * constrains only an adversary that declares a huge array count to drive an allocation or a loop.
   * Set to the same {@code MAX_LIST_ITEMS} value the CIP-0164 codecs use for a decoded list. Re-pin
   * against the real committee bound at the wire freeze.
   */
  public static final int MAX_VOTES_PER_MESSAGE = 65_536;

  /**
   * rc-2026w41 {@code maxLeiosEbBytesSize}: the design ceiling on one EB's reference list
   * (ouroboros-consensus {@code 5cc95f4c}, {@code LeiosDemoOnlyTestFetch.hs:217-218}).
   */
  public static final int W41_MAX_EB_BYTES = 600_000;

  /**
   * rc-2026w41 {@code maxLeiosTxsRequestBytesSize}: the transaction bytes one {@code
   * MsgLeiosBlockTxs} may carry ({@code LeiosDemoOnlyTestFetch.hs:231-232} at {@code 5cc95f4c}).
   */
  public static final int W41_MAX_TXS_REQUEST_BYTES = 500_000;

  /**
   * {@code encodeLeiosEbMaxFramingSize}: the widest EB map header, {@code cborIntBytesSize
   * (maxBound :: Word32)} = 5 ({@code Leios/Types.hs:256-257} at {@code 5cc95f4c}).
   */
  private static final int EB_MAX_FRAMING_BYTES = 5;

  /**
   * {@code encodeLeiosEbItemSize 0}: the smallest reference, a 32-byte hash as a byte string (2 +
   * 32) and a one-byte size ({@code Leios/Types.hs:222-226} at {@code 5cc95f4c}).
   */
  private static final int EB_MIN_ITEM_BYTES = 35;

  /**
   * rc-2026w41 {@code maxTxsPerEb = (maxLeiosEbBytesSize - framing) div minItemSize} = 17,142
   * ({@code LeiosDemoTypes.hs:2640-2650} at {@code 5cc95f4c}).
   */
  public static final int W41_MAX_TXS_PER_EB =
      (W41_MAX_EB_BYTES - EB_MAX_FRAMING_BYTES) / EB_MIN_ITEM_BYTES;

  /**
   * rc-2026w41 {@code maxBitmapEntries maxTxs = (maxTxs + 63) div 64} = 268; a chunk index must be
   * below it ({@code LeiosDemoOnlyTestFetch.hs:455-456, 488-490} at {@code 5cc95f4c}).
   */
  public static final int W41_MAX_BITMAP_ENTRIES = (W41_MAX_TXS_PER_EB + 63) / 64;

  /**
   * rc-2026w41 byte limit of the {@code StBusy StBlock} state, so of one {@code MsgLeiosBlock}:
   * {@code addSafetyMargin maxLeiosEbBytesSize} = 660,000 ({@code
   * LeiosDemoOnlyTestFetch.hs:234-246} at {@code 5cc95f4c}; {@code addSafetyMargin x = x + x div
   * 10}, ouroboros-network {@code 96ee6e0e} {@code
   * cardano-diffusion/lib/Cardano/Network/NodeToNode.hs:327-328}).
   */
  public static final int W41_MAX_BLOCK_MESSAGE_BYTES = W41_MAX_EB_BYTES + W41_MAX_EB_BYTES / 10;

  /**
   * rc-2026w41 byte limit of the {@code StBusy StBlockTxs} state, so of one {@code
   * MsgLeiosBlockTxs}: {@code addSafetyMargin maxLeiosTxsRequestBytesSize} = 550,000 (same lines).
   */
  public static final int W41_MAX_BLOCK_TXS_MESSAGE_BYTES =
      W41_MAX_TXS_REQUEST_BYTES + W41_MAX_TXS_REQUEST_BYTES / 10;

  /**
   * The most references (or transactions) one EB message may carry under <em>any</em> wire
   * generation: the bound a decoded or constructed record is held to before a generation is known.
   * Each generation's own, smaller-or-equal bound is applied when a message is encoded or decoded.
   */
  public static final int MAX_TXS_PER_EB_ANY_WIRE = Math.max(MAX_TXS_PER_EB, W41_MAX_TXS_PER_EB);

  /** The most bitmap entries any wire generation admits; see {@link #MAX_TXS_PER_EB_ANY_WIRE}. */
  public static final int MAX_BITMAP_ENTRIES_ANY_WIRE =
      Math.max(MAX_BITMAP_ENTRIES, W41_MAX_BITMAP_ENTRIES);

  /** No per-message codec byte cap: the generation leaves the bound to the mux ingress limit. */
  public static final int NO_MESSAGE_BYTE_CAP = Integer.MAX_VALUE;

  /**
   * The LeiosNotify / LeiosFetch wire a peer speaks: its tag tables and its decoded-resource
   * limits. Leios has no version negotiation for these two mini-protocols, so the caller picks the
   * generation from the network's armed Leios generation; it is never read off the wire.
   *
   * <ul>
   *   <li>{@link #W36}: the wire of every generation before rc-2026w41 (the prototype-2026w35 and
   *       w36 respin lines; ouroboros-consensus {@code 7db3f7c0}, whose LeiosNotify and LeiosFetch
   *       tags {@code cbd10033} keeps). Its limits are the ones bean has always applied.
   *   <li>{@link #W41}: rc-2026w41 (ouroboros-consensus {@code 5cc95f4c}): both protocols renumber
   *       their tags from 0, LeiosNotify gains {@code MsgQuit} and {@code MsgCanceled}, and
   *       LeiosFetch takes the 600 kB ceiling: at most {@value #W41_MAX_TXS_PER_EB} and at least
   *       one reference per EB, bitmap chunks below {@value #W41_MAX_BITMAP_ENTRIES}, and {@value
   *       #W41_MAX_BLOCK_MESSAGE_BYTES} / {@value #W41_MAX_BLOCK_TXS_MESSAGE_BYTES} bytes per
   *       {@code MsgLeiosBlock} / {@code MsgLeiosBlockTxs}.
   *   <li>{@link #W42}: rc-2026w42. Ordered after {@link #W41}, with the same limits and the same
   *       tag numbers. {@code MsgLeiosBlockTxs} decodes both the tag pin {@code [4, [*
   *       #6.24(bytes)]]} and the published-binary {@code [4, point, bitmaps, [* bytes]]}. The
   *       answer shape is per remote host, on the node's relay store, defaulting to the tag pin.
   *       Every other LeiosFetch and LeiosNotify message stays on the W41 table, so {@code
   *       atLeast(W41)} still selects those rules.
   *   <li>{@link #W49}: rc-2026w49. Ordered after {@link #W42}, with the same limits and the
   *       same tag numbers, but only the frozen shapes: {@code MsgLeiosBlock} is {@code [2,
   *       #6.24(eb)]}, the request bitmap maps chunk index to 8-byte bitstring, {@code
   *       MsgLeiosBlockTxs} is the non-empty tag pin only, and {@code MsgLeiosVotes} carries
   *       1..16 votes. {@code atLeast(W41)} still selects the shared table; {@code atLeast(W49)}
   *       selects the frozen shapes.
   * </ul>
   */
  public enum WireGeneration {
    W36(MAX_TXS_PER_EB, 0, MAX_BITMAP_ENTRIES, NO_MESSAGE_BYTE_CAP, NO_MESSAGE_BYTE_CAP),
    W41(
        W41_MAX_TXS_PER_EB,
        1,
        W41_MAX_BITMAP_ENTRIES,
        W41_MAX_BLOCK_MESSAGE_BYTES,
        W41_MAX_BLOCK_TXS_MESSAGE_BYTES),
    /** Same limits and tag numbers as {@link #W41}. {@code MsgLeiosBlockTxs} is the W42 shape. */
    W42(
        W41_MAX_TXS_PER_EB,
        1,
        W41_MAX_BITMAP_ENTRIES,
        W41_MAX_BLOCK_MESSAGE_BYTES,
        W41_MAX_BLOCK_TXS_MESSAGE_BYTES),
    /**
     * {@code rc-2026w49} (ouroboros-leios {@code b7e5a9447}, the {@code leios-main} freeze).
     * LeiosNotify uses the W41 tag table with votes held to 1..16 per batch ({@code
     * maxLeiosVotesPerMessage}); LeiosFetch uses the same tags with the frozen shapes: {@code
     * MsgLeiosBlock} carries the EB CBOR-in-CBOR ({@code #6.24}), the transaction-request bitmap
     * is a map of chunk index to 8-byte bitstring, and {@code MsgLeiosBlockTxs} is the tag pin
     * only ({@code [4, [* #6.24(bytes)]]}, non-empty) — the published-binary echo shape is
     * refused. Same decoded-resource limits as {@link #W41}/{@link #W42}.
     */
    W49(
        W41_MAX_TXS_PER_EB,
        1,
        W41_MAX_BITMAP_ENTRIES,
        W41_MAX_BLOCK_MESSAGE_BYTES,
        W41_MAX_BLOCK_TXS_MESSAGE_BYTES);

    private final int maxTxsPerEb;
    private final int minTxsPerEb;
    private final int maxBitmapEntries;
    private final int maxBlockMessageBytes;
    private final int maxBlockTxsMessageBytes;

    WireGeneration(
        int maxTxsPerEb,
        int minTxsPerEb,
        int maxBitmapEntries,
        int maxBlockMessageBytes,
        int maxBlockTxsMessageBytes) {
      this.maxTxsPerEb = maxTxsPerEb;
      this.minTxsPerEb = minTxsPerEb;
      this.maxBitmapEntries = maxBitmapEntries;
      this.maxBlockMessageBytes = maxBlockMessageBytes;
      this.maxBlockTxsMessageBytes = maxBlockTxsMessageBytes;
    }

    /** The most references in one EB, and the most transactions in one {@code MsgLeiosBlockTxs}. */
    public int maxTxsPerEb() {
      return maxTxsPerEb;
    }

    /**
     * The fewest references in one EB: 1 under W41 (an empty EB is refused, {@code
     * LeiosDemoTypes.hs:1272-1279} at {@code 5cc95f4c}); 0 under W36, as {@code 7db3f7c0}'s decoder
     * and bean always accepted it.
     */
    public int minTxsPerEb() {
      return minTxsPerEb;
    }

    /** The most entries in one {@code TxBitmaps} map. */
    public int maxBitmapEntries() {
      return maxBitmapEntries;
    }

    /** The largest bitmap chunk index: one below {@link #maxBitmapEntries()}. */
    public int maxBitmapChunk() {
      return maxBitmapEntries - 1;
    }

    /** The most bytes one {@code MsgLeiosBlock} may take, or {@link #NO_MESSAGE_BYTE_CAP}. */
    public int maxBlockMessageBytes() {
      return maxBlockMessageBytes;
    }

    /** The most bytes one {@code MsgLeiosBlockTxs} may take, or {@link #NO_MESSAGE_BYTE_CAP}. */
    public int maxBlockTxsMessageBytes() {
      return maxBlockTxsMessageBytes;
    }

    /**
     * Whether this wire is {@code earlier} or a later one. {@code W42.atLeast(W41)} holds, so a
     * rule introduced on the rc-2026w41 table applies to W42 until a later batch splits the bytes.
     * {@code W36.atLeast(W41)} does not.
     */
    public boolean atLeast(WireGeneration earlier) {
      java.util.Objects.requireNonNull(earlier, "earlier");
      return compareTo(earlier) >= 0;
    }
  }
}
