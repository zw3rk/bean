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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.math.BigInteger;
import java.util.Objects;

/**
 * A HardFork era-summary {@code Bound}: the boundary at which an era starts (or ends). Verified
 * against ouroboros-consensus {@code Ouroboros.Consensus.HardFork.History.Summary} ({@code Bound},
 * serialisation instance): the CBOR form is the array {@code [boundTime, boundSlot, boundEpoch,
 * boundNextPerasRound]}. Legacy snapshots carry only the first three elements; upstream defaults
 * {@code boundNextPerasRound} to {@code PerasRoundNo 0} for that arity-3 form (Peras rounds only
 * increase in eras that support Peras, so until Peras first enables the value is {@code 0}). Any
 * other arity is refused loudly rather than guessed at.
 *
 * <p>{@code boundTime} is upstream {@code RelativeTime}: a {@code Pico} (Fixed E12) value encoded
 * as a CBOR {@code Integer} in <b>picoseconds</b> ({@code Cardano.Binary} {@code ToCBOR Pico} via
 * {@code encodeInteger}). {@code 2^64-1} ps is only ~213.5 days, so every real long-running chain
 * (Mainnet/Preprod/Preview) encodes {@code boundTime} as a CBOR Tag-2 bignum; it is therefore a
 * {@link BigInteger} here, decoded with the Tag-2/3-capable {@link CborReader#readInteger()}
 * and encoded with {@code writeInteger}. The remaining fields are unsigned 64-bit words stored as
 * raw {@code long}s (values &ge; 2<sup>63</sup> appear negative); compare with {@link
 * Long#compareUnsigned} where ordering matters.
 *
 * @param boundTime the boundary's {@code RelativeTime} in picoseconds since the era's start
 * @param boundSlot the boundary's absolute slot
 * @param boundEpoch the boundary's epoch number
 * @param boundNextPerasRound the first Peras round of the era this bound opens (0 in legacy arity-3
 *     snapshots and in every era before Peras is enabled)
 */
public record HardForkBound(
    BigInteger boundTime, long boundSlot, long boundEpoch, long boundNextPerasRound) {

  /** Compatibility constructor taking a small {@code boundTime} as a (signed) long. */
  public HardForkBound(long boundTime, long boundSlot, long boundEpoch, long boundNextPerasRound) {
    this(BigInteger.valueOf(boundTime), boundSlot, boundEpoch, boundNextPerasRound);
  }

  public HardForkBound {
    Objects.requireNonNull(boundTime, "boundTime");
  }

  /** The bound at {@code (0, 0, 0)} — upstream's {@code initBound}. */
  public static final HardForkBound INIT = new HardForkBound(BigInteger.ZERO, 0, 0, 0);

  /** Decode one {@code Bound} item: arity 3 (legacy, round defaults to 0) or arity 4. */
  public static HardForkBound readBound(CborReader r) {
    long arity = r.readArrayHeader();
    if (arity != 3 && arity != 4) {
      throw new CborException(
          "HardFork Bound: expected array of length 3 or 4, got "
              + (arity < 0 ? "an indefinite-length array" : arity));
    }
    BigInteger boundTime = r.readInteger();
    long boundSlot = r.readUInt();
    long boundEpoch = r.readUInt();
    long boundNextPerasRound = arity == 4 ? r.readUInt() : 0L;
    return new HardForkBound(boundTime, boundSlot, boundEpoch, boundNextPerasRound);
  }

  /** Encode this bound in the current (arity-4) upstream form. */
  public CborWriter writeTo(CborWriter w) {
    w.writeArrayHeader(4);
    w.writeInteger(boundTime);
    w.writeUInt(boundSlot);
    w.writeUInt(boundEpoch);
    w.writeUInt(boundNextPerasRound);
    return w;
  }

  /** This bound's canonical arity-4 CBOR encoding. */
  public byte[] encode() {
    return writeTo(new CborWriter(32)).toByteArray();
  }
}
