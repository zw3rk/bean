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
import java.util.Arrays;

/**
 * A single Leios committee <b>vote</b> (CIP-0164): a committee member's BLS signature endorsing an
 * Endorser Block. A vote carries the announcing RB's {@code slot_no}, the {@code
 * endorser_block_hash} it endorses, the member's {@code voter_id} (its index in the epoch's
 * Fait-Accompli committee), and the BLS {@code vote_signature}.
 *
 * <p>The signature is over {@link #signingMessage(long, byte[])} — {@code slot_no ‖ eb_hash} —
 * which binds the vote to the exact ledger state the EB extends, so it cannot be replayed against a
 * different state. See {@code lode/research/leios/cip-0164.md} §5.
 *
 * <p><b>PIN-AT-BUILD (pre-freeze).</b> The CDDL of a vote, the {@code voter_id} width, and the
 * exact signing-message byte layout are not frozen. This codec/preimage is bean's working
 * convention (8-byte big-endian slot ‖ 32-byte hash, mirroring the Praos VRF slot encoding)
 * exercised by round-trip tests only; re-pin against CIP-0164 Appendix B + {@code
 * crypto-benchmarks.rs} at the freeze, with positive/negative golden vectors.
 */
public record LeiosVote(long slotNo, byte[] ebHash, int voterId, byte[] signature) {

  public LeiosVote {
    ebHash = ebHash.clone();
    signature = signature.clone();
    if (slotNo < 0) {
      throw new IllegalArgumentException("slot must be non-negative: " + slotNo);
    }
    if (voterId < 0) {
      throw new IllegalArgumentException("voter_id must be non-negative: " + voterId);
    }
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] ebHash() {
    return ebHash;
  }

  /** WARNING: returns the internal array by reference; do not mutate. */
  @Override
  public byte[] signature() {
    return signature;
  }

  /**
   * The message a vote signs: {@code slot_no} as an 8-byte big-endian integer, concatenated with
   * the raw {@code endorser_block_hash} bytes. Mirrors the Praos VRF input's {@code word64BE(slot)}
   * convention (see {@code lode/research/crypto/}). PIN-AT-BUILD.
   */
  public static byte[] signingMessage(long slotNo, byte[] ebHash) {
    byte[] msg = new byte[8 + ebHash.length];
    for (int i = 0; i < 8; i++) {
      msg[i] = (byte) (slotNo >>> (56 - 8 * i));
    }
    System.arraycopy(ebHash, 0, msg, 8, ebHash.length);
    return msg;
  }

  /** This vote's signing message (the bytes its {@link #signature()} must verify against). */
  public byte[] signingMessage() {
    return signingMessage(slotNo, ebHash);
  }

  /** Encode as a CBOR array {@code [slot_no, eb_hash, voter_id, vote_signature]}. */
  public byte[] encode() {
    CborWriter w = new CborWriter();
    encode(w);
    return w.toByteArray();
  }

  /** Encode into an open writer (so votes can be embedded in a message batch). */
  public void encode(CborWriter w) {
    w.writeArrayHeader(4);
    w.writeUInt(slotNo);
    w.writeBytes(ebHash);
    w.writeUInt(voterId);
    w.writeBytes(signature);
  }

  /** Decode from the CBOR array form. */
  public static LeiosVote decode(byte[] bytes) {
    return decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  /** Decode from an open reader (so votes can be read out of a batch). */
  public static LeiosVote decode(CborReader r) {
    long n = r.readArrayHeader();
    if (n != 4) {
      throw new com.zw3rk.bean.cbor.CborException(
          "expected a 4-element Leios vote array but found " + n);
    }
    long slot = r.readUInt();
    byte[] ebHash = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    long voterId = r.readUInt();
    byte[] sig = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    return new LeiosVote(slot, ebHash, Math.toIntExact(voterId), sig);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof LeiosVote v
        && v.slotNo == slotNo
        && v.voterId == voterId
        && Arrays.equals(v.ebHash, ebHash)
        && Arrays.equals(v.signature, signature);
  }

  @Override
  public int hashCode() {
    int h = Long.hashCode(slotNo);
    h = 31 * h + voterId;
    h = 31 * h + Arrays.hashCode(ebHash);
    return 31 * h + Arrays.hashCode(signature);
  }
}
