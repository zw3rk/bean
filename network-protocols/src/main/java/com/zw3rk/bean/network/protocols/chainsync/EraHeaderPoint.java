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
package com.zw3rk.bean.network.protocols.chainsync;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;

/**
 * The chain-{@link com.zw3rk.bean.network.protocols.Point Point} inputs extracted from a
 * block header — {@code blockNo}, {@code slot}, {@code prevHash}, and the {@code headerHash} that
 * names the block on the wire. This is what a from-genesis sync needs from each ChainSync header to
 * drive BlockFetch, for <em>every</em> era — unlike {@link BlockHeader}, which fully parses Conway
 * only.
 *
 * <p><b>Segwit eras (Shelley→Conway, arms 2–7) share a common front.</b> Whether TPraos
 * (Shelley/Allegra/Mary/Alonzo) or Praos (Babbage/Conway), the header is {@code [header_body,
 * body_signature]} and {@code header_body} begins with the same three fields — {@code block_number,
 * slot, prev_hash} — and the block's identity hash is {@code Blake2b-256} of the header CBOR. So
 * one decoder covers all five+ segwit eras (verified by chain-linkage: each block's {@code
 * prev_hash} equals the previous block's {@code headerHash}).
 *
 * <p>Byron (arms 0/1) has a different header shape and a tagged hash convention (see {@code
 * ByronBlock}); it is handled separately and is <em>not</em> decoded here.
 *
 * <p><b>Mutability:</b> the {@code byte[]} accessors return the record's internal references — do
 * not mutate them.
 */
public record EraHeaderPoint(
    int eraArm, long blockNo, long slot, byte[] prevHash, byte[] headerHash) {

  private static final byte[] EMPTY_HASH = new byte[0];

  public EraHeaderPoint {
    prevHash = prevHash.clone();
    headerHash = headerHash.clone();
  }

  /**
   * Whether this header has a predecessor (false only for the very first block — nil prev_hash).
   */
  public boolean hasPrev() {
    return prevHash.length > 0;
  }

  /**
   * Decode the chain-point fields from a bare segwit era header — the {@code [header_body,
   * body_signature]} CBOR (already era-resolved, not era-tagged). The point hash is {@code
   * Blake2b-256} of exactly these bytes (the on-chain block identity).
   *
   * @param eraArm the cardanoBlock union arm this header came from (informational; the field layout
   *     is identical across segwit eras)
   * @throws IllegalArgumentException for a Byron arm (0/1) — Byron headers are not decoded here
   */
  public static EraHeaderPoint fromSegwitHeader(int eraArm, byte[] headerCbor) {
    if (eraArm < 2) {
      throw new IllegalArgumentException(
          "fromSegwitHeader does not handle Byron arm " + eraArm + " (different header/hash)");
    }
    byte[] headerHash = Blake2b.hash256(headerCbor);
    CborReader h = new CborReader(MemorySegment.ofArray(headerCbor));
    h.readArrayHeader(); // header = [header_body, body_signature]
    h.readArrayHeader(); // header_body (TPraos/Praos both start block_number, slot, prev_hash, …)
    long blockNo = h.readUInt(); // 0 block_number
    long slot = h.readUInt(); // 1 slot
    byte[] prevHash = readPrevHash(h); // 2 prev_hash ($hash32 / nil at the chain start)
    return new EraHeaderPoint(eraArm, blockNo, slot, prevHash, headerHash);
  }

  /** prev_hash is a 32-byte hash, or nil for the first block (then an empty array). */
  private static byte[] readPrevHash(CborReader h) {
    if (h.peekMajorType() == 7) {
      h.readNull();
      return EMPTY_HASH;
    }
    return h.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }
}
