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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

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

  private static final long WORD32_MAX = 0xFFFF_FFFFL;
  private static final long WORD16_MAX = 0xFFFFL;

  /**
   * CN106: positional index to the widest value its ledger type holds. The reference decodes these
   * parameters with {@code decodeWord32}/{@code decodeWord16} ({@code Decoder.hs:1664-1672}), which
   * fail on a larger value. Indexes absent here are {@code Word64}/{@code Coin} (the signed-range
   * check applies).
   */
  private static final Map<Integer, Long> SCALAR_MAX =
      Map.ofEntries(
          Map.entry(2, WORD32_MAX), // maxBlockBodySize
          Map.entry(3, WORD32_MAX), // maxTxSize
          Map.entry(4, WORD16_MAX), // maxBlockHeaderSize
          Map.entry(19, WORD32_MAX), // maxValueSize
          Map.entry(20, WORD16_MAX), // collateralPercentage
          Map.entry(21, WORD16_MAX), // maxCollateralInputs
          Map.entry(24, WORD16_MAX), // committeeMinSize
          Map.entry(25, WORD32_MAX), // committeeMaxTermLength (EpochInterval)
          Map.entry(26, WORD32_MAX), // govActionLifetime (EpochInterval)
          Map.entry(29, WORD32_MAX)); // dRepActivity (EpochInterval)

  private static final Set<String> REQUIRED_SCALAR_KEYS = Set.copyOf(SCALAR_KEYS.values());

  public PParamsScalars {
    Objects.requireNonNull(scalars, "scalars");
    for (Map.Entry<String, Long> entry : scalars.entrySet()) {
      String key = Objects.requireNonNull(entry.getKey(), "scalar key");
      Long value = Objects.requireNonNull(entry.getValue(), "scalar " + key);
      if (value < 0) {
        throw new IllegalArgumentException("scalar " + key + " must be nonnegative: " + value);
      }
    }
    if (!scalars.keySet().equals(REQUIRED_SCALAR_KEYS)) {
      throw new IllegalArgumentException(
          "scalar keys must be exactly " + REQUIRED_SCALAR_KEYS + ", got " + scalars.keySet());
    }
    if (protocolMajor < 0 || protocolMinor < 0) {
      throw new IllegalArgumentException(
          "protocol version must be nonnegative: " + protocolMajor + "." + protocolMinor);
    }
    scalars = Collections.unmodifiableMap(new LinkedHashMap<>(scalars));
  }

  /**
   * Decode the 17 scalar fields and protocol version from a Conway positional pparams array.
   *
   * <p>Unknown and known non-scalar positions are skipped by the core CBOR reader. Malformed or
   * truncated input fails with that reader's normal exception; this ledger boundary does not
   * convert corrupt bytes into a partial result.
   */
  public static PParamsScalars decode(byte[] pparamsCbor) {
    Objects.requireNonNull(pparamsCbor, "pparamsCbor");
    CborReader reader = new CborReader(MemorySegment.ofArray(pparamsCbor));
    long fieldCount = reader.readArrayHeader();
    if (fieldCount < 30) {
      throw new CborException("expected at least 30 Conway pparams fields, got " + fieldCount);
    }
    if (fieldCount > Integer.MAX_VALUE) {
      throw new CborException("Conway pparams field count is too large: " + fieldCount);
    }
    Map<String, Long> scalars = new LinkedHashMap<>();
    long major = -1;
    long minor = -1;
    for (int index = 0; index < fieldCount; index++) {
      String key = SCALAR_KEYS.get(index);
      if (key != null) {
        long value = readLongUInt(reader, "scalar " + key);
        Long max = SCALAR_MAX.get(index);
        if (max != null && value > max) {
          throw new CborException("scalar " + key + " exceeds its type's range: " + value);
        }
        scalars.put(key, value);
      } else if (index == PROTOCOL_VERSION_INDEX) {
        long protocolVersionArity = reader.readArrayHeader();
        if (protocolVersionArity != 2) {
          throw new CborException(
              "expected protocol-version array of length 2, got " + protocolVersionArity);
        }
        major = readLongUInt(reader, "protocol major");
        minor = readLongUInt(reader, "protocol minor");
      } else {
        reader.skipValue();
      }
    }
    if (reader.hasRemaining()) {
      throw new CborException("trailing bytes after Conway pparams");
    }
    return new PParamsScalars(scalars, major, minor);
  }

  private static long readLongUInt(CborReader reader, String field) {
    long value = reader.readUInt();
    if (value < 0) {
      throw new CborException(field + " exceeds the signed 64-bit range");
    }
    return value;
  }
}
