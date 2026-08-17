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
package com.zw3rk.bean.crypto;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.Objects;

/**
 * A Cardano <b>block/header hash</b> — {@code Blake2b-256(block-header CBOR)} — as a content-
 * identity value (32 bytes, defensive copy in/out, content equality, cached hash; see {@link
 * ContentBytes}). This is the id that goes into a {@code point} and the next block's {@code
 * prevHash}. Like {@link TxId}, it is the "real Cardano identity, not a raw SHA-256" type the D2/D3
 * cloud fix uses to verify a stored block body against its key before serving it as canonical.
 *
 * <p>A {@code BlockId} is a distinct type from a bare {@link Hash32} and from a {@link TxId}: it
 * never compares equal to either even with identical bytes.
 *
 * <p><b>Byte provenance:</b> {@code ofHeader} hashes exactly the bytes it is given; the caller must
 * pass the ORIGINAL tag-24-wrapped header CBOR, never a re-encoding: with CBOR nested in CBOR the
 * original bytes must be preserved for hashing, because block/header hashes are taken over exactly
 * those wrapped bytes and any re-encoding can change them.
 */
public final class BlockId extends ContentBytes {

  /** The Blake2b-256 block-hash width in bytes. */
  public static final int LENGTH = 32;

  private BlockId(byte[] hash32) {
    super(hash32, LENGTH, "BlockId");
  }

  /**
   * The canonical construction: {@code blockId = Blake2b-256(headerCbor)}.
   *
   * @param headerCbor the original block-header CBOR bytes (hashed as-is)
   */
  public static BlockId ofHeader(byte[] headerCbor) {
    Objects.requireNonNull(headerCbor, "headerCbor must not be null");
    return new BlockId(Blake2b.hash256(headerCbor));
  }

  /** Wrap an already-known 32-byte block hash (e.g. from a {@code point} or {@code prevHash}). */
  public static BlockId ofHash(byte[] hash32) {
    return new BlockId(hash32);
  }

  /** Wrap a 64-char hex block hash. */
  public static BlockId fromHex(String hex) {
    return new BlockId(HexFormat.of().parseHex(hex));
  }

  /**
   * The D2/D3 <b>verified bit</b> for a block body: {@code true} iff {@code claimedId} is genuinely
   * {@code Blake2b-256(headerCbor)}. Returns {@code false} for a null or wrong-length claim rather
   * than throwing.
   *
   * @param headerCbor the original block-header CBOR bytes
   * @param claimedId the id the body was stored under
   */
  public static boolean headerMatches(byte[] headerCbor, byte[] claimedId) {
    Objects.requireNonNull(headerCbor, "headerCbor must not be null");
    return Arrays.equals(Blake2b.hash256(headerCbor), claimedId);
  }
}
