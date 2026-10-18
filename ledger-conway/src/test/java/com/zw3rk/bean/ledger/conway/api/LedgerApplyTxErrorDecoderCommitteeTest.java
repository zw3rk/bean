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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 (committee): the API-neutral projection of {@code UnelectedCommitteeVoters} (GOV Sum 18).
 */
final class LedgerApplyTxErrorDecoderCommitteeTest {

  @Test
  void unelectedCommitteeVotersProjectCopiedCredentialsInWireOrder() {
    byte[] script = filled(28, 0x33);
    byte[] key = filled(28, 0x11);
    ConwayApplyTxErr failure =
        new ConwayApplyTxErr.UnelectedCommitteeVoters(
            List.of(new ConwayApplyTxErr.Cred(0, key), new ConwayApplyTxErr.Cred(1, script)));
    for (byte[] wire :
        List.of(
            HardForkApplyTxErrCodec.encode(failure),
            HardForkApplyTxErrCodec.encodeDijkstra(failure))) {
      LedgerApplyTxErrorDecoder.UnelectedCommitteeVoters projected =
          assertInstanceOf(
              LedgerApplyTxErrorDecoder.UnelectedCommitteeVoters.class,
              LedgerApplyTxErrorDecoder.decodeFirst(wire).orElseThrow());
      assertEquals(2, projected.hotCredentials().size());
      assertEquals(1, projected.hotCredentials().get(0).kind(), "script sorts first");
      assertArrayEquals(script, projected.hotCredentials().get(0).hash());
      assertEquals(0, projected.hotCredentials().get(1).kind());
      assertArrayEquals(key, projected.hotCredentials().get(1).hash());
      projected.hotCredentials().get(0).hash()[0] ^= 0x7f; // the accessor copies
      assertArrayEquals(script, projected.hotCredentials().get(0).hash());
    }
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
