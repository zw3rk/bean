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
 * A Cardano <b>transaction id</b> — {@code Blake2b-256(transaction body CBOR)} — as a content-
 * identity value (32 bytes, defensive copy in/out, content equality, cached hash; see {@link
 * ContentBytes}). This is the "real Cardano identity, not a raw SHA-256" type the D2/D3 cloud fix
 * needs: the coordinator or a passive observer must verify a stored body against <em>this</em> id
 * before serving
 * it as canonical (the 2026-07-15 CLOUD-01/D2 finding).
 *
 * <p>A {@code TxId} is a distinct type from a bare {@link Hash32}: it never compares equal to a
 * {@link Hash32} or a {@link BlockId} carrying the same 32 bytes, so it cannot be confused for
 * another kind of hash when used as a map key.
 *
 * <p><b>Byte provenance:</b> {@code ofBody} hashes exactly the bytes it is given; the caller must
 * pass the canonical transaction-body CBOR — the original bytes, never a re-encoding: with CBOR
 * nested in CBOR the original bytes must be preserved for hashing.
 */
public final class TxId extends ContentBytes {

  /** The Blake2b-256 txid width in bytes. */
  public static final int LENGTH = 32;

  private TxId(byte[] hash32) {
    super(hash32, LENGTH, "TxId");
  }

  /**
   * The canonical construction: {@code txid = Blake2b-256(txBodyCbor)}.
   *
   * @param txBodyCbor the transaction-body CBOR bytes (hashed as-is)
   */
  public static TxId ofBody(byte[] txBodyCbor) {
    Objects.requireNonNull(txBodyCbor, "txBodyCbor must not be null");
    return new TxId(Blake2b.hash256(txBodyCbor));
  }

  /**
   * Wrap an already-known 32-byte txid (e.g. one read off the wire as a transaction input's id).
   * Validates the length; does not (cannot) re-derive it from a body.
   */
  public static TxId ofHash(byte[] hash32) {
    return new TxId(hash32);
  }

  /** Wrap a 64-char hex txid. */
  public static TxId fromHex(String hex) {
    return new TxId(HexFormat.of().parseHex(hex));
  }

  /**
   * The D2/D3 <b>verified bit</b>: {@code true} iff {@code claimedId} is genuinely the txid of
   * {@code txBodyCbor} — i.e. {@code Blake2b-256(txBodyCbor) == claimedId}. A trusted-serving path
   * stores this bit (capture-all forensics still retains a mismatching body, but never serves it as
   * the canonical body for its key). Returns {@code false} for a null or wrong-length claim rather
   * than throwing.
   *
   * @param txBodyCbor the transaction-body CBOR bytes
   * @param claimedId the id the body was stored under
   */
  public static boolean bodyMatches(byte[] txBodyCbor, byte[] claimedId) {
    Objects.requireNonNull(txBodyCbor, "txBodyCbor must not be null");
    return Arrays.equals(Blake2b.hash256(txBodyCbor), claimedId);
  }
}
