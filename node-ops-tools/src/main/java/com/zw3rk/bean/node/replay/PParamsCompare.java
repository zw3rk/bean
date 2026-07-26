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

import com.zw3rk.bean.ledger.conway.PParamsScalars;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The oracle-compare core of the from-genesis recurring-RATIFY certification (#47): decode the
 * gov-relevant scalar protocol parameters ({@link PParamsScalars}) against a stock {@code
 * cardano-node}'s {@code query protocol-parameters} JSON. A clean diff at a boundary that enacted a
 * real change is the evidence the flip needs. Positional CBOR decoding belongs to the published
 * ledger boundary; this operator utility owns only the JSON/oracle comparison.
 */
public final class PParamsCompare {

  private PParamsCompare() {}

  /**
   * Diff bean's decoded fields against the oracle's {@code query protocol-parameters} JSON (parsed
   * to a {@code Map<String,Object>}). Returns one human-readable line per mismatch; an empty list
   * means every compared field matches.
   */
  public static List<String> diff(PParamsScalars bean, Map<String, Object> oracleJson) {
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
