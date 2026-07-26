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
package kr.co.bitgongjakso.cut04;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.commons.json.BoundedJson;
import com.zw3rk.bean.commons.json.BoundedJson.BoundedJsonException;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmission;
import com.zw3rk.bean.network.protocols.n2c.StakingLsqQueries;
import com.zw3rk.bean.observability.tip.TipEventV1;
import org.junit.jupiter.api.Test;

final class BitgongjaksoConsumerTest {

  @Test
  void bitgongjaksoOwnedCommonsSourceIsInTheCleanClosure() {
    assertEquals(
        "bitgongjakso",
        ((java.util.Map<?, ?>) BoundedJson.parse("{\"owner\":\"bitgongjakso\"}")).get("owner"));
    assertThrows(BoundedJsonException.class, () -> BoundedJson.parse("{\"owner\":1,\"owner\":2}"));
  }

  @Test
  void publishedLocalTxSubmissionApiEncodesDone() {
    assertArrayEquals(new byte[] {(byte) 0x81, 0x03}, LocalTxSubmission.done());
  }

  @Test
  void publishedStakingQueryApiEncodesThePinnedStakePoolsShape() {
    assertArrayEquals(
        new byte[] {(byte) 0x82, 0, (byte) 0x82, 0, (byte) 0x82, 6, (byte) 0x81, 0x10},
        StakingLsqQueries.getStakePools(6));
  }

  @Test
  void publishedVersionedTipEventSeamIsUsable() {
    byte[] hash = {1, 2, 3};
    TipEventV1 event = new TipEventV1(101L, 7L, hash, 1_700_000_000_000L);
    hash[0] = 9;

    assertEquals("cardano-bean.tip-event.v1", TipEventV1.SCHEMA);
    assertEquals(101L, event.slot());
    assertEquals(7L, event.blockNo());
    assertArrayEquals(new byte[] {1, 2, 3}, event.hash());
  }
}
