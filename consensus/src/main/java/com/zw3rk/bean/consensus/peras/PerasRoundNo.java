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
 * A Peras round number: upstream {@code PerasRoundNo} newtype over {@code Word64}
 * ({@code Peras/Types.hs}), encoded as a bare unsigned 64-bit CBOR integer. The stored long is the
 * raw unsigned word — values &ge; 2<sup>63</sup> appear negative; ordering uses {@link
 * Long#compareUnsigned}.
 *
 * @param value the raw unsigned 64-bit round number
 */
public record PerasRoundNo(long value) implements Comparable<PerasRoundNo> {

  public static final PerasRoundNo ZERO = new PerasRoundNo(0);

  /** The round number as an unsigned decimal string. */
  public String unsignedValue() {
    return Long.toUnsignedString(value);
  }

  @Override
  public int compareTo(PerasRoundNo other) {
    return Long.compareUnsigned(value, other.value);
  }

  public CborWriter writeTo(CborWriter w) {
    return w.writeUInt(value);
  }

  public static PerasRoundNo readFrom(CborReader r) {
    return new PerasRoundNo(r.readUInt());
  }

  public byte[] encode() {
    return writeTo(new CborWriter(16)).toByteArray();
  }

  public static PerasRoundNo decode(byte[] encoded) {
    CborReader r = PerasCbor.reader(encoded);
    PerasRoundNo round = readFrom(r);
    PerasCbor.requireExhausted(r, "PerasRoundNo");
    return round;
  }
}
