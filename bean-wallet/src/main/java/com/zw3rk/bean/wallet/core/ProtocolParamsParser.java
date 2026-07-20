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
package com.zw3rk.bean.wallet.core;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;

/**
 * Parses a {@code GetCurrentPParams} LocalStateQuery result into {@link ProtocolParams}.
 *
 * <p>The envelope is {@code [result]} where {@code result} is the deployed-Conway 31-field
 * <b>positional</b> {@code PParams} array (same shape {@code UtxoParser} unwraps for UTxO queries,
 * and the array {@code ConwayDefaults#pparams()} / {@code PParamsSerializer} on the node side
 * produce): field 0 is {@code minFeeA} (a.k.a. {@code txFeePerByte}), field 1 {@code minFeeB}
 * ({@code txFeeFixed}) — both bare uints. Every other field is skipped; this parser only needs what
 * {@link TransactionBuilder#build} consumes.
 */
public final class ProtocolParamsParser {

  private ProtocolParamsParser() {}

  public static ProtocolParams parse(byte[] result) {
    CborReader r = new CborReader(MemorySegment.ofArray(result));
    r.readArrayHeader(); // QueryIfCurrent envelope [result]
    long n = r.readArrayHeader(); // positional PParams array
    if (n < 2) {
      throw new IllegalStateException(
          "malformed protocol-parameters response: expected >= 2 fields (minFeeA, minFeeB), got "
              + n);
    }
    long minFeeA = r.readUInt();
    long minFeeB = r.readUInt();
    for (long i = 2; i < n; i++) {
      r.skipValue();
    }
    return new ProtocolParams(minFeeA, minFeeB);
  }
}
