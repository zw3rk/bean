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
package com.zw3rk.bean.storage;

import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * When to seal the active segment of the chunked {@link ImmutableDb} (ADR-0013). A segment seals —
 * is finalised, and a fresh one opened — when <em>any</em> configured limit is reached:
 *
 * <ul>
 *   <li><b>byteBudget</b> — the segment has grown to this many bytes ({@link Long#MAX_VALUE} ⇒ no
 *       size limit);
 *   <li><b>spanSlots</b> — the incoming block is this many slots past the segment's first block
 *       ({@code 0} ⇒ no span limit); and
 *   <li><b>epochAlignSlots</b> — the incoming block is in a later epoch than the segment's first
 *       block, where {@code epoch = slot / epochAlignSlots} ({@code 0} ⇒ no epoch alignment).
 * </ul>
 *
 * <p>The <b>default</b> ({@link #defaultPolicy}) is a 512 MB byte budget that <em>also</em> breaks
 * at the epoch boundary, so chunks are ≤ budget <em>and</em> epoch-aligned — predictable disk, fine
 * pruning granularity, and boundaries that line up with ledger/nonce checkpoints. Smaller chunks
 * tighten how closely a retention window can be honoured (pruning is whole-chunk).
 */
public record SealPolicy(long byteBudget, long spanSlots, long epochAlignSlots) {

  /** The default byte budget — predictable disk granularity across networks. */
  public static final long DEFAULT_BYTE_BUDGET = 512L << 20; // 512 MiB

  public SealPolicy {
    if (byteBudget <= 0) {
      throw new IllegalArgumentException("byteBudget must be positive: " + byteBudget);
    }
    if (spanSlots < 0 || epochAlignSlots < 0) {
      throw new IllegalArgumentException("spanSlots/epochAlignSlots must be non-negative");
    }
  }

  /** Never seal by policy — the whole chain stays in one segment (API-preserving default). */
  public static SealPolicy unlimited() {
    return new SealPolicy(Long.MAX_VALUE, 0, 0);
  }

  /** The default: a 512 MB byte budget that also breaks at each epoch boundary. */
  public static SealPolicy defaultPolicy(long epochLengthSlots) {
    return new SealPolicy(DEFAULT_BYTE_BUDGET, 0, Math.max(0, epochLengthSlots));
  }

  /**
   * Should the active segment seal <em>before</em> appending a block at {@code incomingSlot}? An
   * empty segment ({@code activeByteLen <= 0}) never seals — otherwise a seal would spawn an
   * endless run of empty segments.
   */
  public boolean shouldSeal(long activeByteLen, long activeFirstSlot, long incomingSlot) {
    if (activeByteLen <= 0) {
      return false;
    }
    if (activeByteLen >= byteBudget) {
      return true;
    }
    if (spanSlots > 0 && incomingSlot - activeFirstSlot >= spanSlots) {
      return true;
    }
    return epochAlignSlots > 0
        && Math.floorDiv(incomingSlot, epochAlignSlots)
            > Math.floorDiv(activeFirstSlot, epochAlignSlots);
  }

  private static final Pattern BYTES = Pattern.compile("(\\d+)(b|kb|mb|gb)");
  private static final Pattern SPAN =
      Pattern.compile("(\\d+)(h|hrs?|hours?|d|days?|epochs?|slots?)");

  /**
   * Parse an {@code --immutable-chunk} spec into a single-limit policy: a byte size ({@code 512MB},
   * {@code 1GB}) or a span ({@code 1epoch}, {@code 234slots}, {@code 6h}, {@code 1d}). The combined
   * "byte budget + epoch break" lives in {@link #defaultPolicy}, used when the flag is omitted.
   *
   * @param epochLengthSlots slots per epoch (for the {@code epochs} unit; rejected if non-positive)
   * @throws IllegalArgumentException for a null/malformed spec or an overflowing amount
   */
  public static SealPolicy parse(String spec, long epochLengthSlots) {
    if (spec == null) {
      throw new IllegalArgumentException("chunk spec is null");
    }
    String s = spec.trim().toLowerCase(Locale.ROOT);
    Matcher bytes = BYTES.matcher(s);
    if (bytes.matches()) {
      long n = parseAmount(s, bytes.group(1));
      long mult =
          switch (bytes.group(2)) {
            case "b" -> 1L;
            case "kb" -> 1L << 10;
            case "mb" -> 1L << 20;
            case "gb" -> 1L << 30;
            default -> throw new IllegalArgumentException("unknown size unit in '" + spec + "'");
          };
      return new SealPolicy(safeMul(spec, n, mult), 0, 0);
    }
    Matcher span = SPAN.matcher(s);
    if (span.matches()) {
      long n = parseAmount(s, span.group(1));
      long slots =
          switch (span.group(2)) {
            case "slot", "slots" -> n;
            case "h", "hr", "hrs", "hour", "hours" -> safeMul(spec, n, 3_600L);
            case "d", "day", "days" -> safeMul(spec, n, 86_400L);
            case "epoch", "epochs" -> {
              if (epochLengthSlots <= 0) {
                throw new IllegalArgumentException("epoch-based chunking needs the epoch length");
              }
              yield safeMul(spec, n, epochLengthSlots);
            }
            default -> throw new IllegalArgumentException("unknown span unit in '" + spec + "'");
          };
      if (slots <= 0) {
        throw new IllegalArgumentException("chunk span must be positive: '" + spec + "'");
      }
      return new SealPolicy(Long.MAX_VALUE, slots, 0);
    }
    throw new IllegalArgumentException(
        "invalid chunk spec '" + spec + "' — expected e.g. 512MB, 1GB, 1epoch, 21600slots, 6h");
  }

  private static long parseAmount(String spec, String digits) {
    try {
      return Long.parseLong(digits);
    } catch (NumberFormatException e) {
      throw new IllegalArgumentException("chunk amount out of range in '" + spec + "'", e);
    }
  }

  private static long safeMul(String spec, long a, long b) {
    try {
      return Math.multiplyExact(a, b);
    } catch (ArithmeticException e) {
      throw new IllegalArgumentException("chunk size overflow in '" + spec + "'", e);
    }
  }
}
