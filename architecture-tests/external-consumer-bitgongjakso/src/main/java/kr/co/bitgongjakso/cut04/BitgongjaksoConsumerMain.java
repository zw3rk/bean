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
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmission;
import com.zw3rk.bean.node.NetworkTarget;

/** Minimal wallet/relay/control-plane-shaped consumer of the provisional zw3rk artifact family. */
public final class BitgongjaksoConsumerMain {

  private BitgongjaksoConsumerMain() {}

  public static void main(String[] args) {
    byte[] done = LocalTxSubmission.done();
    NetworkTarget target = NetworkTarget.fromSpec("127.0.0.1:3001:42");
    if (!"[3]".equals(CborDiagnostic.toDiagnostic(done))
        || target.magic() != 42L
        || !target.slotLength().equals(java.time.Duration.ofSeconds(1))) {
      throw new IllegalStateException("published wallet/relay protocol closure disagrees");
    }
    System.out.println("BITGONGJAKSO_CONSUMER_OK");
  }
}
