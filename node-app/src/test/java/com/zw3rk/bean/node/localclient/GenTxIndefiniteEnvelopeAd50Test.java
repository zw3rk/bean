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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.network.protocols.era.Era;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** AD50: an indefinite-length GenTx envelope is refused as malformed, not read as a bare tx. */
final class GenTxIndefiniteEnvelopeAd50Test {

  private static final byte[] TX4 = {
    (byte) 0x84, (byte) 0xa0, (byte) 0xa0, (byte) 0xf5, (byte) 0xf6
  };

  @AfterEach
  void restore() {
  }

  /** {@code 9f 07 <tx> ff}: an indefinite-length "[7, tx]" envelope. */
  private static byte[] indefinite(int era, byte[] tx) {
    byte[] out = new byte[tx.length + 3 + 0];
    out[0] = (byte) 0x9f;
    out[1] = (byte) era;
    System.arraycopy(tx, 0, out, 2, tx.length);
    out[out.length - 1] = (byte) 0xff;
    return out;
  }

  /** (-) and regression AD50: the indefinite envelope is rejected on both entry points. */
  @Test
  void ad50IndefiniteEnvelopeIsRejected() {
    byte[] env = indefinite(7, TX4);
    assertThrows(CborException.class, () -> GenTx.decodeSubmitted(env));
    assertThrows(CborException.class, () -> GenTx.extractStandaloneTx(env));
    // Since 12.0.0 (#6822) there is no flagless mode: the rejection above already runs in the
    // released process, Dijkstra envelope included.
    assertThrows(CborException.class, () -> GenTx.decodeSubmitted(indefinite(7, TX4)));
  }

  /** (+) a definite 2-element Conway envelope and a bare tx still decode as before. */
  @Test
  void ad50DefiniteEnvelopeAndBareTxStillDecode() {
    byte[] env = new byte[TX4.length + 2];
    env[0] = (byte) 0x82;
    env[1] = 6;
    System.arraycopy(TX4, 0, env, 2, TX4.length);
    assertEquals(6, GenTx.decodeSubmitted(env).arm());
    assertEquals(-1, GenTx.decodeSubmitted(TX4).arm());
  }
}
