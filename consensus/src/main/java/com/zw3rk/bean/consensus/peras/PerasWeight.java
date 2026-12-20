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

/**
 * The weight a Peras certificate assigns to a boosted block: upstream {@code PerasWeight} newtype
 * over {@code Word64} ({@code Peras/Params.hs}), encoded as a bare unsigned 64-bit CBOR integer.
 * The stored long is the raw unsigned word; ordering uses {@link Long#compareUnsigned}. Addition
 * wraps modulo 2<sup>64</sup>, matching upstream's {@code Sum Word64} monoid.
 *
 * @param value the raw unsigned 64-bit weight
 */
public record PerasWeight(long value) implements Comparable<PerasWeight> {

  public static final PerasWeight ZERO = new PerasWeight(0);

  /** {@code this + other} (wrapping, upstream {@code Sum Word64} semantics). */
  public PerasWeight plus(PerasWeight other) {
    return new PerasWeight(value + other.value);
  }

  @Override
  public int compareTo(PerasWeight other) {
    return Long.compareUnsigned(value, other.value);
  }

  public CborWriter writeTo(CborWriter w) {
    return w.writeUInt(value);
  }

  public static PerasWeight readFrom(CborReader r) {
    return new PerasWeight(r.readUInt());
  }

  public byte[] encode() {
    return writeTo(new CborWriter(16)).toByteArray();
  }

  public static PerasWeight decode(byte[] encoded) {
    CborReader r = PerasCbor.reader(encoded);
    PerasWeight weight = readFrom(r);
    PerasCbor.requireExhausted(r, "PerasWeight");
    return weight;
  }
}
