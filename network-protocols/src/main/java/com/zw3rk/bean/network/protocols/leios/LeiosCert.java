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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/**
 * The testnet respin (prototype-2026w27) on-chain Leios certificate — the REAL cert that replaced
 * the pre-respin {@code trustNoVerify} placeholder, pinned to {@code dijkstra.cddl:897-904} and
 * {@code cardano-base}'s {@code Cardano.Crypto.Leios} ({@code LeiosCert}/{@code BitField}):
 *
 * <pre>
 *   leios_certificate = [ signers              : bytes    ; bitfield
 *                       , aggregated_signature : bytes .size 48 ]
 * </pre>
 *
 * <p><b>signers bitfield.</b> Exactly {@code ⌈committeeSize/8⌉} bytes, MSB-first: voter {@code i} ↔
 * bit {@code 7-(i mod 8)} of byte {@code i div 8}. Any other length is a {@code MalformedSigners}
 * reject on verification ({@link #bitfieldSizedFor}); set bits at padding positions (≥
 * committeeSize inside the last byte) name no voter and are ignored on read (the upstream {@code
 * bitFieldMembers} filter).
 *
 * <p><b>aggregated_signature.</b> The plain G1 point-sum of the signers' 48-byte vote signatures
 * (all over the same 34-byte {@code 0x58 0x20 ‖ announcing_rb_hash} preimage); verification
 * aggregates the set-bit voters' G2 keys and runs one pairing, plus the τ=3/4 weight check — see
 * {@code consensus/leios} {@code LeiosVoteTally}. This record is the pure wire codec.
 *
 * <p>Embedded as RB body element 3 ({@code leios_certificate/ nil}) by a certifying block. See
 * {@code lode/research/leios/respin-wire-2026-07.md} §"Certificate".
 */
public record LeiosCert(byte[] signers, byte[] aggregatedSignature) {

  /** The aggregate signature is a compressed G1 point — exactly 48 bytes. */
  public static final int SIGNATURE_SIZE = 48;

  /**
   * The on-chain cap on the signers bitfield ({@code dijkstra.cddl:937, maxLeiosCertSignersBytes =
   * 8192}).
   */
  public static final int MAX_SIGNERS_BYTES = 8192;

  public LeiosCert {
    if (signers.length == 0) {
      throw new IllegalArgumentException("signers bitfield must not be empty");
    }
    if (signers.length > MAX_SIGNERS_BYTES) {
      throw new IllegalArgumentException(
          "LeiosCert.signers length must be <= "
              + MAX_SIGNERS_BYTES
              + " bytes, got "
              + signers.length);
    }
    if (aggregatedSignature.length != SIGNATURE_SIZE) {
      throw new IllegalArgumentException(
          "aggregated_signature must be "
              + SIGNATURE_SIZE
              + " bytes, got "
              + aggregatedSignature.length);
    }
    signers = signers.clone();
    aggregatedSignature = aggregatedSignature.clone();
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] signers() {
    return signers;
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] aggregatedSignature() {
    return aggregatedSignature;
  }

  /** The canonical bitfield byte length for a committee of {@code committeeSize} seats. */
  public static int bitfieldLength(int committeeSize) {
    return (committeeSize + 7) / 8;
  }

  /**
   * Build the MSB-first signers bitfield for {@code committeeSize} seats: voter {@code i} sets bit
   * {@code 7-(i mod 8)} of byte {@code i div 8}. Every id must lie in {@code [0, committeeSize)}.
   */
  public static byte[] bitfield(int committeeSize, Collection<Integer> voterIds) {
    byte[] bits = new byte[bitfieldLength(committeeSize)];
    for (int id : voterIds) {
      if (id < 0 || id >= committeeSize) {
        throw new IllegalArgumentException(
            "voter id " + id + " out of committee range [0," + committeeSize + ")");
      }
      bits[id >>> 3] |= (byte) (1 << (7 - (id & 7)));
    }
    return bits;
  }

  /**
   * The set-bit voter ids, ascending, filtered to {@code < committeeSize} (padding bits inside the
   * last byte name no voter — the upstream {@code bitFieldMembers} filter). Callers verifying an
   * untrusted cert must first check {@link #bitfieldSizedFor}.
   */
  public List<Integer> voterIds(int committeeSize) {
    List<Integer> ids = new ArrayList<>();
    for (int byteIx = 0; byteIx < signers.length; byteIx++) {
      for (int bitIx = 0; bitIx < 8; bitIx++) {
        int globalIx = byteIx * 8 + bitIx;
        if (globalIx < committeeSize && (signers[byteIx] & (1 << (7 - bitIx))) != 0) {
          ids.add(globalIx);
        }
      }
    }
    return ids;
  }

  /**
   * Whether the signers bitfield is exactly the canonical {@code ⌈committeeSize/8⌉} bytes — any
   * other length is the upstream {@code MalformedSigners} reject.
   */
  public boolean bitfieldSizedFor(int committeeSize) {
    return signers.length == bitfieldLength(committeeSize);
  }

  /** Encode as the CDDL 2-element array. */
  public byte[] encode() {
    CborWriter w = new CborWriter();
    encode(w);
    return w.toByteArray();
  }

  /** Encode into an open writer (so the cert can be embedded in an RB body). */
  public void encode(CborWriter w) {
    w.writeArrayHeader(2).writeBytes(signers).writeBytes(aggregatedSignature);
  }

  /** Decode from the CDDL 2-element array form. */
  public static LeiosCert decode(byte[] bytes) {
    return decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  /** Decode from an open reader (so the cert can be parsed out of an RB body). */
  public static LeiosCert decode(CborReader r) {
    long n = r.readArrayHeader();
    if (n != 2 && n != -1) {
      throw new CborException("leios_certificate must have 2 elements, found " + n);
    }
    byte[] signers = CborSegments.bytes(r.readByteString());
    byte[] aggregate = CborSegments.bytes(r.readByteString());
    if (n == -1 && !r.tryReadBreak()) {
      throw new CborException("leios_certificate expected 2-element array, missing break");
    }
    try {
      return new LeiosCert(signers, aggregate);
    } catch (IllegalArgumentException bad) {
      throw new CborException(bad.getMessage(), bad);
    }
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof LeiosCert c
        && Arrays.equals(c.signers, signers)
        && Arrays.equals(c.aggregatedSignature, aggregatedSignature);
  }

  @Override
  public int hashCode() {
    return 31 * Arrays.hashCode(signers) + Arrays.hashCode(aggregatedSignature);
  }
}
