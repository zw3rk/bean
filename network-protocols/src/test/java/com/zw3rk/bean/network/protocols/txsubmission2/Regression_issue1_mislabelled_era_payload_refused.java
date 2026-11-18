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
package com.zw3rk.bean.network.protocols.txsubmission2;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.testkit.HistoricalEraFixtures;
import com.zw3rk.bean.testkit.MislabelledEraTxs;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * issue#1 review N4: a historical arm's payload must be a transaction of THAT era, as upstream's
 * source-era decoder requires before {@code matchTx} ever runs. A Conway transaction relabelled
 * with an older arm — Conway certificates, map-form outputs or redeemers, a multi-asset value, a
 * tag-258 set, Alonzo auxiliary data or a timelock script under an arm whose decoder has none of
 * them — is refused at the codec (Q2: the responder ends, as upstream's {@code DecoderFailure} ends
 * the connection). The same bytes under the Conway arm decode.
 */
final class Regression_issue1_mislabelled_era_payload_refused {

  private static TxSubmission2Message decode(byte[] bytes) {
    return TxSubmission2.decode(new CborReader(MemorySegment.ofArray(bytes)));
  }

  /** {@code [3, [[arm, #6.24(tx)]]]}. */
  private static byte[] replyTxs(int arm, byte[] tx) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(3)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(arm)
        .writeCborInCbor(tx)
        .toByteArray();
  }

  @Test
  @DisplayName(
      "(-) each mislabelled Conway tx is refused under its older arm, decodes under Conway")
  void mislabelledPayloadsAreRefused() {
    for (MislabelledEraTxs.Case c : MislabelledEraTxs.all()) {
      assertThrows(
          RuntimeException.class,
          () -> decode(replyTxs(c.era(), c.tx())),
          c.label() + ": " + c.why());
      assertDoesNotThrow(() -> decode(replyTxs(6, c.tx())), c.label() + " under the Conway arm");
    }
  }

  @Test
  @DisplayName("(+) every real historical tx still decodes under its own arm")
  void realHistoricalTxsStillDecode() {
    for (HistoricalEraFixtures.ChainTx t : HistoricalEraFixtures.chainTxs()) {
      if (t.era() >= 1 && t.era() <= 5) {
        assertDoesNotThrow(() -> decode(replyTxs(t.era(), t.tx())), t.label());
      }
    }
  }
}
