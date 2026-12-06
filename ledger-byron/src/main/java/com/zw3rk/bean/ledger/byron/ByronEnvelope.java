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
package com.zw3rk.bean.ledger.byron;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.util.concurrent.atomic.LongAdder;

/**
 * The one reader of a Byron block's outer {@code [tag, block]} envelope, shared by {@link ByronTx}
 * and {@link ByronUpdates} (AD181, AD182) so the two folds cannot drift.
 *
 * <p>Upstream decodes the block whole: the outer array is exactly two items ({@code
 * decodeListLenCanonicalOf 2}), the item after tag 0 is the boundary block (so {@code [0]} alone is
 * refused), and nothing follows it. Bean used to discard the arity, skip the boundary block's
 * element, and ignore trailing bytes, folding blocks the node refuses.
 *
 * <p><b>Count first.</b> A new refusal of block-carried data has no clean history scan yet, so the
 * strict check is gated by {@code -Dcardano.bean.byron.envelope.enforce=true} (default off). Off, a
 * malformed envelope is counted ({@link #disagreements()}) and read the legacy way; on, it throws
 * {@link CborException}.
 */
final class ByronEnvelope {

  /** System property turning the strict envelope check from count-only into a refusal. */
  static final String ENFORCE_PROPERTY = "cardano.bean.byron.envelope.enforce";

  private static final LongAdder DISAGREEMENTS = new LongAdder();

  /**
   * The envelope's era tag, the arity it declared, and the block item ({@code null} only when the
   * boundary arm's block element is absent or unreadable on the lenient path, or the tag is neither
   * 0 nor 1).
   */
  record Opened(long arity, long tag, MemorySegment block) {}

  private ByronEnvelope() {}

  /** How many envelopes were not exactly {@code [tag, block]} (arity, missing block, trailing). */
  static long disagreements() {
    return DISAGREEMENTS.sum();
  }

  /**
   * Read {@code [tag, block]} from {@code rawBlock}. Throws {@link CborException} only for what the
   * legacy readers also refused, or, when the gate is on, for an envelope that is not exactly two
   * items with the block read whole and nothing after it.
   */
  static Opened open(byte[] rawBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawBlock));
    long arity = r.readArrayHeader();
    long tag = r.readUInt();
    MemorySegment block = null;
    boolean wellFormed = arity == 2;
    if (tag == 1) {
      block = r.readRawItem(); // the main arm always read its block
    } else if (tag == 0) {
      try {
        block = r.readRawItem(); // the boundary arm used to skip this element
      } catch (RuntimeException missing) {
        wellFormed = false;
      }
    }
    if ((tag == 0 || tag == 1) && wellFormed && r.hasRemaining()) {
      wellFormed = false;
    }
    if (!wellFormed) {
      DISAGREEMENTS.increment();
      if (Boolean.getBoolean(ENFORCE_PROPERTY)) {
        throw new CborException("a Byron block must be exactly [tag, block] with nothing after it");
      }
    }
    return new Opened(arity, tag, block);
  }
}
