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
package com.zw3rk.bean.network.protocols.leios;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxPartGrammar;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * #6365 (cardano-node 11.3.0, generation {@code W51A}): upstream's {@code DijkstraEbReferencesRaw}
 * decoder refuses more than {@code maxBound :: Word16} references ({@code guardMaxTxsPerBlock}).
 * Bean's EB decoder takes the same bound — with upstream's message — when the cap is armed (the
 * generation arms it through {@link TxPartGrammar#useWord16TxCap(boolean)}, since this module sits
 * below the generation enum), ahead of its own stricter decoded-resource ceiling ({@code
 * MAX_TXS_PER_EB}, which still refuses counts below the Word16 bound on resource grounds). With the
 * cap disarmed (every generation below W51A) only the resource ceiling speaks.
 */
final class EndorserBlockWord16CapTest {

  @AfterEach
  void reset() {
    TxPartGrammar.useWord16TxCap(false);
  }

  /** A map header declaring {@code n} references and nothing else — the cap fires on the count. */
  private static byte[] referencesHeader(int n) {
    return new CborWriter().writeMapHeader(n).toByteArray();
  }

  /** (−) Cap armed (W51A): 65536 references are refused with upstream's Word16 message. */
  @Test
  void armedCapRejects65536ReferencesWithTheWord16Message() {
    TxPartGrammar.useWord16TxCap(true);
    CborException refused =
        assertThrows(
            CborException.class,
            () -> EndorserBlock.decode(referencesHeader(TxPartGrammar.MAX_TXS_PER_BLOCK + 1)));
    assertTrue(
        refused.getMessage().contains("Number of transactions 65536 exceeded 65535"),
        refused.getMessage());
  }

  /** (−) Cap disarmed (below W51A): the Word16 message never speaks; the resource ceiling does. */
  @Test
  void disarmedCapRefusesAsAResourceLimitOnly() {
    TxPartGrammar.useWord16TxCap(false);
    CborException refused =
        assertThrows(
            CborException.class,
            () -> EndorserBlock.decode(referencesHeader(TxPartGrammar.MAX_TXS_PER_BLOCK + 1)));
    assertTrue(
        refused.getMessage().contains("EB transaction reference limit exceeded"),
        refused.getMessage());
  }
}
