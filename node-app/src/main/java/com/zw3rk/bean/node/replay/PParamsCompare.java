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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The oracle-compare core of the from-genesis recurring-RATIFY certification (#47): decode the
 * gov-relevant scalar protocol parameters out of bean's candidate pparams CBOR (the Conway
 * positional array {@code GenesisStakingReplayMain} logs) and diff them against a stock {@code
 * cardano-node}'s {@code query protocol-parameters} JSON. A clean diff at a boundary that enacted a
 * real change is the evidence the flip needs.
 *
 * <p>Index → {@code cardano-cli} key (the 18 scalars + the protocol version), the same set the
 * Preview soak compared by hand:
 *
 * <pre>
 *   0 txFeePerByte   1 txFeeFixed    2 maxBlockBodySize  3 maxTxSize     4 maxBlockHeaderSize
 *   5 stakeAddressDeposit            6 stakePoolDeposit  12 protocolVersion[major,minor]
 *   13 minPoolCost   19 maxValueSize 20 collateralPercentage             21 maxCollateralInputs
 *   24 committeeMinSize              25 committeeMaxTermLength            26 govActionLifetime
 *   27 govActionDeposit              28 dRepDeposit      29 dRepActivity
 * </pre>
 *
 * Non-scalar indices (prices, cost models, rationals) are skipped — they are not part of the gov
 * thresholds the RATIFY soak certifies.
 */
public final class PParamsCompare {

  /** The decoded gov-relevant scalars + the protocol version of one pparams set. */
  public record Fields(Map<String, Long> scalars, long protocolMajor, long protocolMinor) {
    public Fields {
      scalars = Map.copyOf(scalars);
    }
  }

  private PParamsCompare() {}

  /** The positional index of each scalar gov parameter in the Conway pparams array → its CLI key. */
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

  private static final int PROTOCOL_VERSION_INDEX = 12;

  /** Decode the gov-relevant scalars + protocol version from a Conway pparams positional array. */
  public static Fields decode(byte[] pparamsCbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(pparamsCbor));
    long n = r.readArrayHeader();
    Map<String, Long> scalars = new LinkedHashMap<>();
    long major = -1;
    long minor = -1;
    for (int i = 0; i < n; i++) {
      String key = SCALAR_KEYS.get(i);
      if (key != null) {
        scalars.put(key, r.readUInt());
      } else if (i == PROTOCOL_VERSION_INDEX) {
        r.readArrayHeader(); // [major, minor]
        major = r.readUInt();
        minor = r.readUInt();
      } else {
        r.skipValue();
      }
    }
    return new Fields(scalars, major, minor);
  }

  /**
   * Diff bean's decoded fields against the oracle's {@code query protocol-parameters} JSON (parsed
   * to a {@code Map<String,Object>}). Returns one human-readable line per mismatch; an empty list
   * means every compared field matches.
   */
  public static List<String> diff(Fields bean, Map<String, Object> oracleJson) {
    List<String> mismatches = new ArrayList<>();
    for (Map.Entry<String, Long> e : bean.scalars().entrySet()) {
      Object oracle = oracleJson.get(e.getKey());
      if (!(oracle instanceof Number num) || num.longValue() != e.getValue()) {
        mismatches.add(e.getKey() + ": bean=" + e.getValue() + " oracle=" + oracle);
      }
    }
    if (oracleJson.get("protocolVersion") instanceof Map<?, ?> pv) {
      long om = pv.get("major") instanceof Number m ? m.longValue() : -1;
      long on = pv.get("minor") instanceof Number mn ? mn.longValue() : -1;
      if (om != bean.protocolMajor() || on != bean.protocolMinor()) {
        mismatches.add(
            "protocolVersion: bean="
                + bean.protocolMajor()
                + "."
                + bean.protocolMinor()
                + " oracle="
                + om
                + "."
                + on);
      }
    }
    return mismatches;
  }
}
