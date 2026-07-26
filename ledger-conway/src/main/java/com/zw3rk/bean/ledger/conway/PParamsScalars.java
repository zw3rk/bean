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
import java.lang.foreign.MemorySegment;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The immutable scalar projection of Conway's positional protocol-parameters CBOR.
 *
 * <p>Non-scalar positions are deliberately skipped. This published ledger DTO lets diagnostics
 * compare the consensus-relevant scalar values without owning a second positional decoder.
 */
public record PParamsScalars(Map<String, Long> scalars, long protocolMajor, long protocolMinor) {

  private static final int PROTOCOL_VERSION_INDEX = 12;

  /** Positional scalar index to the corresponding {@code cardano-cli} JSON key. */
  private static final Map<Integer, String> SCALAR_KEYS =
      Map.ofEntries(
          Map.entry(0, "txFeePerByte"),
          Map.entry(1, "txFeeFixed"),
          Map.entry(2, "maxBlockBodySize"),
          Map.entry(3, "maxTxSize"),
          Map.entry(4, "maxBlockHeaderSize"),
          Map.entry(5, "stakeAddressDeposit"),
          Map.entry(6, "stakePoolDeposit"),
          Map.entry(13, "minPoolCost"),
          Map.entry(19, "maxValueSize"),
          Map.entry(20, "collateralPercentage"),
          Map.entry(21, "maxCollateralInputs"),
          Map.entry(24, "committeeMinSize"),
          Map.entry(25, "committeeMaxTermLength"),
          Map.entry(26, "govActionLifetime"),
          Map.entry(27, "govActionDeposit"),
          Map.entry(28, "dRepDeposit"),
          Map.entry(29, "dRepActivity"));

  public PParamsScalars {
    scalars = Map.copyOf(scalars);
  }

  /**
   * Decode the 17 scalar fields and protocol version from a Conway positional pparams array.
   *
   * <p>Unknown and known non-scalar positions are skipped by the core CBOR reader. Malformed or
   * truncated input fails with that reader's normal exception; this ledger boundary does not
   * convert corrupt bytes into a partial result.
   */
  public static PParamsScalars decode(byte[] pparamsCbor) {
    CborReader reader = new CborReader(MemorySegment.ofArray(pparamsCbor));
    long fieldCount = reader.readArrayHeader();
    if (fieldCount < 30) {
      throw new CborException("expected at least 30 Conway pparams fields, got " + fieldCount);
    }
    Map<String, Long> scalars = new LinkedHashMap<>();
    long major = -1;
    long minor = -1;
    for (int index = 0; index < fieldCount; index++) {
      String key = SCALAR_KEYS.get(index);
      if (key != null) {
        scalars.put(key, reader.readUInt());
      } else if (index == PROTOCOL_VERSION_INDEX) {
        long protocolVersionArity = reader.readArrayHeader();
        if (protocolVersionArity != 2) {
          throw new CborException(
              "expected protocol-version array of length 2, got " + protocolVersionArity);
        }
        major = reader.readUInt();
        minor = reader.readUInt();
      } else {
        reader.skipValue();
      }
    }
    return new PParamsScalars(scalars, major, minor);
  }
}
