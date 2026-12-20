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
package com.zw3rk.bean.consensus.peras;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.Objects;
import java.util.Optional;

/**
 * The block a Peras vote or certificate boosts: upstream {@code PerasBoostedBlock} ({@code
 * Peras/Types.hs}), a newtype over {@code WithOrigin Bytes32RealPoint}. Its CBOR form is the
 * upstream {@code encodeWithOrigin} (i.e. {@code encodeMaybe}): CBOR {@code null} for {@code
 * Origin} (the genesis point), otherwise the point as its own item — {@code [slotNo, hash32]} ({@code
 * Bytes32RealPoint}, {@code Block/RealPoint.hs}: a 2-element array whose hash is enforced to be
 * exactly 32 bytes on decode).
 *
 * @param point the boosted block's point, or empty for {@code Origin}
 */
public record PerasBoostedBlock(Optional<Point> point) {

  /** A non-genesis point: an absolute slot and a 32-byte header hash. */
  public record Point(long slot, byte[] hash) {

    public Point {
      hash = PerasCbor.requireFixedBytes(hash, PerasCbor.HASH_LEN, "boosted block hash");
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Point that && slot == that.slot && Arrays.equals(hash, that.hash);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(slot) + Arrays.hashCode(hash);
    }
  }

  public PerasBoostedBlock {
    Objects.requireNonNull(point, "point");
  }

  /** The {@code Origin} (genesis) boosted block. */
  public static PerasBoostedBlock origin() {
    return new PerasBoostedBlock(Optional.empty());
  }

  /** A boosted block at {@code (slot, hash32)}. */
  public static PerasBoostedBlock ofPoint(long slot, byte[] hash) {
    return new PerasBoostedBlock(Optional.of(new Point(slot, hash)));
  }

  public boolean isOrigin() {
    return point.isEmpty();
  }

  public CborWriter writeTo(CborWriter w) {
    if (point.isEmpty()) {
      return w.writeNull(); // encodeWithOrigin Origin = encodeMaybe Nothing = null
    }
    Point p = point.get();
    w.writeArrayHeader(2);
    w.writeUInt(p.slot());
    w.writeBytes(p.hash());
    return w;
  }

  public static PerasBoostedBlock readFrom(CborReader r) {
    if (r.peekHeadByte() == 0xF6) {
      r.readNull(); // decodeWithOrigin: null = Origin
      return origin();
    }
    PerasCbor.requireArray(r, 2, "PerasBoostedBlock point");
    long slot = r.readUInt();
    byte[] hash = PerasCbor.readFixedBytes(r, PerasCbor.HASH_LEN, "PerasBoostedBlock hash");
    return ofPoint(slot, hash);
  }

  public byte[] encode() {
    return writeTo(new CborWriter(48)).toByteArray();
  }

  public static PerasBoostedBlock decode(byte[] encoded) {
    CborReader r = PerasCbor.reader(encoded);
    PerasBoostedBlock block = readFrom(r);
    PerasCbor.requireExhausted(r, "PerasBoostedBlock");
    return block;
  }
}
