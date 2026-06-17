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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

/**
 * A Leios <b>certificate</b> (CIP-0164): the compact proof that an Endorser Block reached quorum.
 * It is a <b>bitfield</b> naming which epoch-committee members signed ({@code ⌈N/8⌉} bytes for
 * committee size {@code N}) plus a single <b>aggregated BLS signature</b> over their votes. A later
 * RB embeds this certificate (setting its {@code certified_eb} bit) to anchor the EB's
 * transactions.
 *
 * <p>Verification (done in {@code consensus/leios}) needs the committee + stake distribution: the
 * aggregate signature must verify against the aggregate public key of the named signers over the
 * bound message; every named index must be a committee member; and the signers' cumulative stake
 * must meet the quorum threshold {@code τ}. See {@code lode/research/leios/cip-0164.md} §5.
 *
 * <p><b>Bitfield convention (PIN-AT-BUILD):</b> committee member {@code i} → bit {@code i % 8} of
 * byte {@code i / 8} (LSB-first within each byte). The CIP's exact bitfield ordering + certificate
 * CDDL are not frozen; this is bean's working convention exercised by round-trip tests only —
 * re-pin (and align with the aggregate-public-key assembly order) against upstream at the freeze.
 */
public record LeiosCertificate(byte[] signerBitfield, byte[] aggregateSignature) {

  public LeiosCertificate {
    signerBitfield = signerBitfield.clone();
    aggregateSignature = aggregateSignature.clone();
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] signerBitfield() {
    return signerBitfield;
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] aggregateSignature() {
    return aggregateSignature;
  }

  /** Whether committee member {@code index} is recorded as a signer. */
  public boolean hasSigner(int index) {
    int byteIdx = index >>> 3;
    if (index < 0 || byteIdx >= signerBitfield.length) {
      return false;
    }
    return ((signerBitfield[byteIdx] >> (index & 7)) & 1) != 0;
  }

  /** The committee indices that signed, ascending. */
  public List<Integer> signerIndices() {
    List<Integer> out = new ArrayList<>();
    for (int b = 0; b < signerBitfield.length; b++) {
      int bits = signerBitfield[b] & 0xFF;
      for (int k = 0; k < 8; k++) {
        if ((bits & (1 << k)) != 0) {
          out.add((b << 3) + k);
        }
      }
    }
    return out;
  }

  /** Number of signers recorded in the bitfield. */
  public int signerCount() {
    int n = 0;
    for (byte b : signerBitfield) {
      n += Integer.bitCount(b & 0xFF);
    }
    return n;
  }

  /**
   * Build a certificate from the set of signer indices and the aggregate signature, sizing the
   * bitfield for a committee of {@code committeeSize} members.
   */
  public static LeiosCertificate fromSigners(
      Collection<Integer> signerIndices, int committeeSize, byte[] aggregateSignature) {
    if (committeeSize < 0) {
      throw new IllegalArgumentException("committee size must be non-negative: " + committeeSize);
    }
    byte[] bitfield = new byte[(committeeSize + 7) >>> 3];
    for (int i : signerIndices) {
      if (i < 0 || i >= committeeSize) {
        throw new IllegalArgumentException(
            "signer index " + i + " out of committee range [0," + committeeSize + ")");
      }
      bitfield[i >>> 3] |= (byte) (1 << (i & 7));
    }
    return new LeiosCertificate(bitfield, aggregateSignature);
  }

  /** Encode as a CBOR array {@code [signer_bitfield, aggregate_signature]}. */
  public byte[] encode() {
    CborWriter w = new CborWriter();
    encode(w);
    return w.toByteArray();
  }

  /** Encode into an open writer (so the cert can be embedded in an RB body). */
  public void encode(CborWriter w) {
    w.writeArrayHeader(2);
    w.writeBytes(signerBitfield);
    w.writeBytes(aggregateSignature);
  }

  /** Decode from the CBOR array form. */
  public static LeiosCertificate decode(byte[] bytes) {
    return decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  /** Decode from an open reader (so the cert can be parsed out of an RB body). */
  public static LeiosCertificate decode(CborReader r) {
    long n = r.readArrayHeader();
    if (n != 2) {
      throw new com.zw3rk.bean.cbor.CborException(
          "expected a 2-element Leios certificate array but found " + n);
    }
    byte[] bitfield = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    byte[] aggSig = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    return new LeiosCertificate(bitfield, aggSig);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof LeiosCertificate c
        && Arrays.equals(c.signerBitfield, signerBitfield)
        && Arrays.equals(c.aggregateSignature, aggregateSignature);
  }

  @Override
  public int hashCode() {
    return 31 * Arrays.hashCode(signerBitfield) + Arrays.hashCode(aggregateSignature);
  }
}
