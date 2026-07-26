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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.PParamsScalars;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The oracle-compare core (#47): decode bean's pparams array by index + diff vs the oracle JSON. */
final class PParamsCompareTest {

  @Test
  void decodesScalarsAndProtocolVersionByIndex() {
    // A 31-field Conway pparams array: every field's value = its index (for easy assertions), with
    // idx 12 = protocolVersion [11, 0]. Non-scalar indices are skipped by the decoder.
    CborWriter w = new CborWriter().writeArrayHeader(31);
    for (int i = 0; i < 31; i++) {
      if (i == 12) {
        w.writeArrayHeader(2).writeUInt(11).writeUInt(0);
      } else {
        w.writeUInt(i);
      }
    }

    PParamsScalars f = PParamsScalars.decode(w.toByteArray());

    assertEquals(17, f.scalars().size(), "the 17 scalar gov params (protocol version is separate)");
    assertEquals(0L, f.scalars().get("txFeePerByte"), "idx 0");
    assertEquals(6L, f.scalars().get("stakePoolDeposit"), "idx 6");
    assertEquals(13L, f.scalars().get("minPoolCost"), "idx 13");
    assertEquals(27L, f.scalars().get("govActionDeposit"), "idx 27");
    assertEquals(29L, f.scalars().get("dRepActivity"), "idx 29");
    assertEquals(11L, f.protocolMajor());
    assertEquals(0L, f.protocolMinor());
  }

  @Test
  void diffEmptyWhenEveryFieldMatches() {
    PParamsScalars bean =
        new PParamsScalars(Map.of("txFeePerByte", 44L, "govActionDeposit", 1_000_000_000L), 11, 0);
    Map<String, Object> oracle =
        Map.of(
            "txFeePerByte", 44L,
            "govActionDeposit", 1_000_000_000L,
            "protocolVersion", Map.of("major", 11L, "minor", 0L));
    assertTrue(PParamsCompare.diff(bean, oracle).isEmpty(), "all compared fields match → clean");
  }

  @Test
  void diffReportsScalarAndProtocolVersionMismatches() {
    PParamsScalars bean = new PParamsScalars(Map.of("govActionDeposit", 1_000_000_000L), 11, 0);
    // Oracle differs on the scalar AND the protocol version.
    Map<String, Object> oracle =
        Map.of(
            "govActionDeposit",
            100_000_000_000L,
            "protocolVersion",
            Map.of("major", 10L, "minor", 0L));

    var mismatches = PParamsCompare.diff(bean, oracle);

    assertEquals(2, mismatches.size());
    assertTrue(mismatches.stream().anyMatch(m -> m.contains("govActionDeposit")));
    assertTrue(mismatches.stream().anyMatch(m -> m.contains("protocolVersion")));
  }
}
