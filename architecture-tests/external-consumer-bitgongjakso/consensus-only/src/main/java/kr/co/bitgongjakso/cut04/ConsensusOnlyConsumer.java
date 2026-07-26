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

import com.zw3rk.bean.consensus.LeadershipScheduleProbe.Request;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;

/**
 * Compile-only proof that the published consensus artifact carries the ledger types exposed by its
 * public signatures through {@code apiElements}.
 *
 * <p>This subproject declares {@code consensus} but deliberately does not declare {@code
 * ledger-conway}.
 */
public final class ConsensusOnlyConsumer {

  private ConsensusOnlyConsumer() {}

  public static Request request(
      byte[] epochNonce, byte[] vrfSecretKey, Ratio sigma, Ratio activeSlotCoefficient) {
    return new Request(0, 0, epochNonce, vrfSecretKey, sigma, activeSlotCoefficient);
  }

  public static PraosNonces checkpointNonces(PraosNonceCheckpoint checkpoint) {
    return checkpoint.nonces();
  }
}
