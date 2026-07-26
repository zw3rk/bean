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

import com.zw3rk.bean.cbor.CborDiagnostic;
import com.zw3rk.bean.commons.json.BoundedJson;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmission;
import com.zw3rk.bean.network.protocols.n2c.StakingLsqQueries;
import com.zw3rk.bean.node.NetworkTarget;
import com.zw3rk.bean.observability.tip.TipEventV1;

/** Minimal wallet/relay/control-plane-shaped consumer of the provisional zw3rk artifact family. */
public final class BitgongjaksoConsumerMain {

  private BitgongjaksoConsumerMain() {}

  public static void main(String[] args) {
    byte[] done = LocalTxSubmission.done();
    byte[] stakingQuery = StakingLsqQueries.getStakePools(6);
    Object bounded = BoundedJson.parse("{\"owner\":\"bitgongjakso\"}");
    NetworkTarget target = NetworkTarget.fromSpec("127.0.0.1:3001:42");
    TipEventV1 tip = new TipEventV1(101L, 7L, new byte[] {1, 2, 3}, 1_700_000_000_000L);
    if (!"[3]".equals(CborDiagnostic.toDiagnostic(done))
        || stakingQuery.length == 0
        || !(bounded instanceof java.util.Map<?, ?> owner)
        || !owner.get("owner").equals("bitgongjakso")
        || target.magic() != 42L
        || !target.slotLength().equals(java.time.Duration.ofSeconds(1))
        || !TipEventV1.SCHEMA.equals("cardano-bean.tip-event.v1")
        || tip.slot() != 101L
        || tip.blockNo() != 7L
        || tip.hash().length != 3) {
      throw new IllegalStateException("published wallet/relay protocol closure disagrees");
    }
    System.out.println("BITGONGJAKSO_CONSUMER_OK");
  }
}
