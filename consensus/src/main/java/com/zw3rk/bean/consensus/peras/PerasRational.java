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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.math.BigInteger;
import java.util.Objects;

/**
 * An exact rational in lowest terms with a positive denominator — the consensus-layer {@code
 * Rational} of the quorum thresholds. Its consensus CBOR form (cborg/{@code Cardano.Binary}
 * {@code ToCBOR Rational}) is the bare 2-element array {@code [numerator, denominator]} of {@code
 * Integer}s: <b>not</b> the ledger's tag-30 {@code BoundedRatio}/{@code unit_interval} form. The
 * pair is stored reduced ({@code 2/100} is {@code 1/50}), as every Haskell {@code Ratio} is.
 *
 * @param numerator the reduced numerator (carries the sign)
 * @param denominator the reduced denominator (always &gt; 0)
 */
public record PerasRational(BigInteger numerator, BigInteger denominator) {

  public static final PerasRational ZERO = new PerasRational(BigInteger.ZERO, BigInteger.ONE);

  public PerasRational {
    Objects.requireNonNull(numerator, "numerator");
    Objects.requireNonNull(denominator, "denominator");
    // Upstream FromCBOR Rational rejects d <= 0 on decode; the canonical constructor rejects
    // too — signs are never flipped to rescue a negative denominator.
    if (denominator.signum() <= 0) {
      throw new IllegalArgumentException("rational denominator must be positive");
    }
    BigInteger gcd = numerator.gcd(denominator);
    if (!gcd.equals(BigInteger.ONE)) {
      numerator = numerator.divide(gcd);
      denominator = denominator.divide(gcd);
    }
  }

  public static PerasRational of(long numerator, long denominator) {
    return new PerasRational(BigInteger.valueOf(numerator), BigInteger.valueOf(denominator));
  }

  public CborWriter writeTo(CborWriter w) {
    w.writeArrayHeader(2);
    w.writeInteger(numerator);
    w.writeInteger(denominator);
    return w;
  }

  public static PerasRational readFrom(CborReader r) {
    PerasCbor.requireArray(r, 2, "PerasRational");
    // readInteger supports CBOR Tag 2/3 bignums, so large Integer rationals round-trip.
    BigInteger numerator = r.readInteger();
    BigInteger denominator = r.readInteger();
    if (denominator.signum() <= 0) {
      throw new CborException("PerasRational: denominator must be positive (upstream rejects d <= 0)");
    }
    try {
      return new PerasRational(numerator, denominator);
    } catch (IllegalArgumentException invalid) {
      throw new CborException("PerasRational: " + invalid.getMessage(), invalid);
    }
  }

  public byte[] encode() {
    return writeTo(new CborWriter(16)).toByteArray();
  }

  public static PerasRational decode(byte[] encoded) {
    CborReader r = PerasCbor.reader(encoded);
    PerasRational rational = readFrom(r);
    PerasCbor.requireExhausted(r, "PerasRational");
    return rational;
  }
}
