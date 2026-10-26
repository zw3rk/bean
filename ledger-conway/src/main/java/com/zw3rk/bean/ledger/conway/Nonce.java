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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.crypto.Blake2b;
import java.util.Arrays;
import java.util.HexFormat;

/**
 * A Praos randomness nonce: either a 32-byte value or the {@link #NEUTRAL} identity. Drives VRF
 * leader election (the epoch nonce seeds {@code mkInputVRF}) and evolves block-by-block. Verified
 * against cardano-ledger {@code Cardano.Ledger.BaseTypes} and ouroboros-consensus {@code
 * Ouroboros.Consensus.Protocol.Praos}; see lode/research/crypto/.
 *
 * <ul>
 *   <li><b>combine</b> ({@code ⭒}): {@code Nonce(a) ⭒ Nonce(b) = Nonce(Blake2b-256(a ‖ b))};
 *       NEUTRAL is the two-sided identity.
 *   <li><b>fromVrfOutput</b>: a block's contribution is {@code Nonce(Blake2b-256(Blake2b-256("N" ‖
 *       vrfOutput)))} — a <em>double</em> hash over the 64-byte VRF output (range-extension, then
 *       nonce).
 *   <li><b>CBOR</b>: {@code [0]} = NEUTRAL, {@code [1, bstr32]} = a value (cardano-ledger {@code
 *       BaseTypes.hs} {@code ToCBOR Nonce}: listLen 1 + 0 / listLen 2 + 1 + bstr).
 * </ul>
 */
public record Nonce(byte[] value) {
  /** Defensive copy: the caller's array is not shared. */
  public Nonce {
    value = value.clone();
  }

  /**
   * The neutral nonce (empty value): the identity of {@link #combine}.
   *
   * <p>Immutable; the empty array is shared and must never be mutated.
   */
  public static final Nonce NEUTRAL = new Nonce(new byte[0]);

  private static final byte NONCE_PREFIX = 0x4E; // 'N'

  @Override
  public byte[] value() {
    return value.clone();
  }

  public boolean isNeutral() {
    return value.length == 0;
  }

  /** {@code this ⭒ other}: {@code Blake2b-256(this ‖ other)}, with NEUTRAL as identity. */
  public Nonce combine(Nonce other) {
    if (isNeutral()) {
      return other;
    }
    if (other.isNeutral()) {
      return this;
    }
    byte[] concat = new byte[value.length + other.value.length];
    System.arraycopy(value, 0, concat, 0, value.length);
    System.arraycopy(other.value, 0, concat, value.length, other.value.length);
    return new Nonce(Blake2b.hash256(concat));
  }

  /**
   * A <em>Praos</em> (Babbage+) block's nonce contribution from its single VRF output: {@code
   * Blake2b-256(Blake2b-256("N" ‖ output))} — a double hash (range-extension, then nonce), per
   * ouroboros-consensus {@code vrfNonceValue}/{@code hashVRF SVRFNonce}.
   */
  public static Nonce fromVrfOutput(byte[] vrfOutput) {
    byte[] prefixed = new byte[1 + vrfOutput.length];
    prefixed[0] = NONCE_PREFIX;
    System.arraycopy(vrfOutput, 0, prefixed, 1, vrfOutput.length);
    return new Nonce(Blake2b.hash256(Blake2b.hash256(prefixed)));
  }

  /**
   * A <em>TPraos</em> (Shelley→Alonzo) block's nonce contribution from its dedicated <b>nonce</b>
   * VRF output: {@code Blake2b-256(output)} — a single hash, per cardano-ledger {@code
   * mkNonceFromOutputVRF}. TPraos carries a separate nonce VRF (Praos collapsed it into one VRF
   * with the {@code "N"}-domain double hash above), so the contribution is the plain hash of that
   * output.
   */
  public static Nonce fromTPraosNonceVrf(byte[] nonceVrfOutput) {
    return new Nonce(Blake2b.hash256(nonceVrfOutput));
  }

  /** Decode a {@code Nonce} from its CBOR ({@code [0]} neutral / {@code [1, bstr32]} a value). */
  public static Nonce decode(CborReader r) {
    long arity = r.readArrayHeader();
    boolean indefinite = arity < 0;
    if (!indefinite && arity != 1 && arity != 2) {
      throw new IllegalArgumentException("expected array of length 1 or 2 for Nonce, got " + arity);
    }
    long tag = r.readUInt();
    if (tag == 0) {
      if (!indefinite && arity != 1) {
        throw new IllegalArgumentException(
            "expected array of length 1 for neutral Nonce, got " + arity);
      }
      if (indefinite && !r.tryReadBreak()) {
        throw new IllegalArgumentException("expected break after neutral Nonce tag");
      }
      return NEUTRAL;
    }
    if (tag == 1) {
      if (!indefinite && arity != 2) {
        throw new IllegalArgumentException(
            "expected array of length 2 for value Nonce, got " + arity);
      }
      byte[] hash = CborSegments.bytes(r.readByteString());
      if (hash.length != 32) {
        throw new IllegalArgumentException("expected 32-byte Nonce hash, got " + hash.length);
      }
      if (indefinite && !r.tryReadBreak()) {
        throw new IllegalArgumentException("expected break after value Nonce hash");
      }
      return new Nonce(hash);
    }
    throw new IllegalArgumentException("unknown Nonce constructor tag: " + tag);
  }

  @Override
  public boolean equals(Object o) {
    return o instanceof Nonce n && Arrays.equals(n.value, value);
  }

  @Override
  public int hashCode() {
    return Arrays.hashCode(value);
  }

  @Override
  public String toString() {
    return isNeutral() ? "neutral" : HexFormat.of().formatHex(value);
  }
}
