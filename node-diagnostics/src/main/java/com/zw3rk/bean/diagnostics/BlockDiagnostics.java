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
package com.zw3rk.bean.diagnostics;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.byron.ByronBlock;
import java.lang.foreign.MemorySegment;
import java.util.Objects;

/** Stable block-level diagnostics that do not expose an era decoder or ledger record. */
public final class BlockDiagnostics {

  private static final int MAX_BARE_BLOCK_BYTES = 16 * 1024 * 1024;

  private BlockDiagnostics() {}

  /**
   * Compute the canonical Byron block hash from a bare block.
   *
   * <p>The input is copied before decoding. Empty, oversized, truncated, malformed, and non-Byron
   * blocks fail closed with {@link IllegalArgumentException}.
   */
  public static byte[] byronBlockHash(byte[] bareBlock) {
    Objects.requireNonNull(bareBlock, "bareBlock");
    if (bareBlock.length == 0 || bareBlock.length > MAX_BARE_BLOCK_BYTES) {
      throw new IllegalArgumentException(
          "bare Byron block length must be in [1," + MAX_BARE_BLOCK_BYTES + "]");
    }
    byte[] copiedBlock = bareBlock.clone();
    try {
      validateBareBlockEnvelope(copiedBlock);
      return ByronBlock.decode(copiedBlock).hash().clone();
    } catch (IllegalArgumentException malformed) {
      throw malformed;
    } catch (RuntimeException malformed) {
      throw new IllegalArgumentException("malformed Byron block", malformed);
    }
  }

  private static void validateBareBlockEnvelope(byte[] bareBlock) {
    CborReader outer = new CborReader(MemorySegment.ofArray(bareBlock));
    if (outer.readArrayHeader() != 2) {
      throw new IllegalArgumentException("Byron block is [tag, block]");
    }
    long tag = outer.readUInt();
    if (tag != 0 && tag != 1) {
      throw new IllegalArgumentException("Byron block tag must be 0 (EBB) or 1 (main), was " + tag);
    }

    MemorySegment innerBlock = outer.readRawItem();
    if (outer.hasRemaining()) {
      throw new IllegalArgumentException("trailing bytes after Byron block");
    }

    CborReader inner = new CborReader(innerBlock);
    if (inner.readArrayHeader() != 3) {
      throw new IllegalArgumentException("Byron block payload is [header, body, extra]");
    }
    inner.readRawItem();
    inner.readRawItem();
    inner.readRawItem();
    if (inner.hasRemaining()) {
      throw new IllegalArgumentException("trailing bytes in Byron block payload");
    }
  }
}
