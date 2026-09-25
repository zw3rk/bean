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
package com.zw3rk.bean.consensus.utxo;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression (review finding <b>D-ENV</b>), the third copy of the envelope arithmetic: {@code
 * UtxoBlockDiff.openEnvelope} read {@code is_valid} as {@code n < 4 || readBool()}, so an
 * indefinite EB closure entry {@code 9F body wits F4 aux FF} carrying a {@code sub_transactions}
 * hierarchy was folded as valid instead of being refused (no Dijkstra rule admits {@code is_valid =
 * false}: {@code decodeDijkstraTopTx} fails "Value `false` not allowed", cardano-ledger {@code
 * a8202cd7f3} {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:144-161}). The flag is
 * now found by the next token, as upstream's {@code peekTokenType} does.
 */
final class Regression_d_env_eb_hierarchy_envelope_is_valid {

  private static final String BODY = "a10080"; // opaque: the projection below owns the body

  /** Every body is a hierarchy with no levels: isolates the envelope's is_valid decision. */
  private static final TxLevelProjection HIERARCHY =
      new TxLevelProjection() {
        @Override
        public boolean isHierarchy(byte[] rawBody) {
          return true;
        }

        @Override
        public List<TxLevel> levelsOf(byte[] rawBody) {
          return List.of();
        }
      };

  private static void apply(String hex) {
    UtxoBlockDiff.applyEndorserTx(HexFormat.of().parseHex(hex), new HashMap<>(), HIERARCHY);
  }

  @Test
  void anIndefiniteHierarchyEntryCarryingFalseIsRefused() {
    assertThrows(IllegalStateException.class, () -> apply("9f" + BODY + "a0" + "f4" + "f6" + "ff"));
  }

  @Test
  void theAdmissibleFormsStillFold() {
    assertDoesNotThrow(() -> apply("9f" + BODY + "a0" + "f5" + "f6" + "ff"));
    assertDoesNotThrow(() -> apply("9f" + BODY + "a0" + "f6" + "ff"));
    assertDoesNotThrow(() -> apply("83" + BODY + "a0" + "f6"));
    assertDoesNotThrow(() -> apply("84" + BODY + "a0" + "f5" + "f6"));
    assertThrows(IllegalStateException.class, () -> apply("84" + BODY + "a0" + "f4" + "f6"));
  }
}
