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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * X61 follow-up, the Dijkstra arm: a PlutusV1 or V2 script of a rc-2026w41 transaction that carries
 * both a Conway-only field (a treasury donation) and a Dijkstra-only one (a direct deposit) is
 * refused for the Conway field, context error 16 around {@code TreasuryDonationFieldNotSupported}
 * (Conway 14), not for the Dijkstra one ({@code DirectDepositsNotSupported}, 20). The verdict is
 * the same either way (a collect failure); only the error reported changes.
 *
 * <p><b>The rule.</b> The Dijkstra V1 and V2 {@code toPlutusTxInfo} call {@code
 * Conway.guardConwayFeaturesForPlutusV1V2} first and {@code guardDijkstraFeaturesForPlutusV1toV3}
 * second (cardano-ledger pin {@code a8202cd7f3} {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:328-329, :394-395}; {@code 505fa722}
 * {@code :341-342, :400-401}). {@code cardano-ledger-conway-1.22.1.0} calls the Conway guard alone
 * ({@code Dijkstra/TxInfo.hs:250, :308}), so it reports the Conway field too. The V3 context has no
 * Conway guard: it reports the Dijkstra field.
 */
final class Regression_x61_w41_v1v2_conway_guard_reports_first {

  /** Never run: the collection fails before any script is decoded. */
  private static final byte[] SCRIPT = HexFormat.of().parseHex("450101002499");

  private static final byte[] TXID = filled(32, 0xa7);
  private static final byte[] KEY = filled(28, 0x17);
  private static final byte[] DEPOSIT_KEY = filled(28, 0x18);
  private static final SlotTime SLOTS = SlotTime.of(1_782_864_000_000L, 0);

  /** (−) PlutusV1 and V2: the Conway donation is reported, as context error 16. */
  @Test
  void aLegacyScriptReportsTheConwayFieldFirst() {
    for (WitnessSet.PlutusScript.Language language :
        List.of(WitnessSet.PlutusScript.Language.V1, WitnessSet.PlutusScript.Language.V2)) {
      DijkstraPhase2.CollectError error = refused(language, true, true);
      assertEquals(DijkstraPhase2.CollectFailure.BAD_TRANSLATION, error.failure(), language + "");
      assertEquals(OptionalInt.of(16), error.contextErrorTag(), language + ": " + error);
      assertTrue(
          error.detail().startsWith("TreasuryDonationFieldNotSupported"), language + ": " + error);
    }
  }

  /** (+) Without the donation the direct deposit is reported, context error 20, as before. */
  @Test
  void withoutTheConwayFieldTheDijkstraOneIsReported() {
    DijkstraPhase2.CollectError error = refused(WitnessSet.PlutusScript.Language.V2, false, true);
    assertEquals(OptionalInt.of(20), error.contextErrorTag(), error.toString());
    assertEquals("DirectDepositsNotSupported", error.detail());
  }

  /** (+) PlutusV3 has no Conway guard: it reports the direct deposit, as before. */
  @Test
  void plutusV3ReportsTheDijkstraField() {
    DijkstraPhase2.CollectError error = refused(WitnessSet.PlutusScript.Language.V3, true, true);
    assertEquals(OptionalInt.of(20), error.contextErrorTag(), error.toString());
  }

  /** (+) PlutusV2 with the donation alone: context error 16, as before. */
  @Test
  void theDonationAloneIsContextError16() {
    DijkstraPhase2.CollectError error = refused(WitnessSet.PlutusScript.Language.V2, true, false);
    assertEquals(OptionalInt.of(16), error.contextErrorTag(), error.toString());
  }

  // ---- fixtures -------------------------------------------------------------------------------

  private static DijkstraPhase2.CollectError refused(
      WitnessSet.PlutusScript.Language language, boolean donation, boolean directDeposit) {
    WitnessSet.PlutusScript script = new WitnessSet.PlutusScript(language, SCRIPT);
    Map<Integer, byte[]> body = new TreeMap<>();
    body.put(
        0,
        encoded(
            w ->
                w.writeTag(258)
                    .writeArrayHeader(1)
                    .writeArrayHeader(2)
                    .writeBytes(TXID)
                    .writeUInt(0)));
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(KEY, 0, address, 1, 28);
    body.put(
        1,
        encoded(
            w ->
                w.writeArrayHeader(1)
                    .writeMapHeader(2)
                    .writeUInt(0)
                    .writeBytes(address)
                    .writeUInt(1)
                    .writeUInt(1_000_000)));
    body.put(2, encoded(w -> w.writeUInt(200_000)));
    body.put(
        9,
        encoded(
            w ->
                w.writeMapHeader(1)
                    .writeBytes(script.scriptHash())
                    .writeMapHeader(1)
                    .writeBytes(new byte[] {'t'})
                    .writeUInt(1)));
    if (donation) {
      body.put(22, encoded(w -> w.writeUInt(1_000)));
    }
    if (directDeposit) {
      byte[] account = new byte[29];
      account[0] = (byte) 0xe0;
      System.arraycopy(DEPOSIT_KEY, 0, account, 1, 28);
      body.put(25, encoded(w -> w.writeMapHeader(1).writeBytes(account).writeUInt(6)));
    }
    int scriptKey =
        switch (language) {
          case V1 -> 3;
          case V2 -> 6;
          case V3 -> 7;
          default -> throw new IllegalArgumentException(language.toString());
        };
    Map<Integer, byte[]> witnesses = new TreeMap<>();
    witnesses.put(
        5,
        encoded(
            w ->
                w.writeMapHeader(1)
                    .writeArrayHeader(2)
                    .writeUInt(1)
                    .writeUInt(0)
                    .writeArrayHeader(2)
                    .writeUInt(0)
                    .writeArrayHeader(2)
                    .writeUInt(1_000)
                    .writeUInt(1_000_000)));
    witnesses.put(
        scriptKey, encoded(w -> w.writeTag(258).writeArrayHeader(1).writeBytes(script.cbor())));
    byte[] tx =
        encoded(
            w ->
                w.writeArrayHeader(3)
                    .writeEncoded(map(body))
                    .writeEncoded(map(witnesses))
                    .writeNull());
    DijkstraPhase2.Result result =
        DijkstraPhase2.evaluate(
            DijkstraTx.decodeTransaction(tx, LeiosPrototype.W42), utxo(), pparams(), SLOTS, 12);
    assertFalse(result.collected(), result.toString());
    assertEquals(1, result.collectErrors().size(), result.toString());
    return result.collectErrors().getFirst();
  }

  /** A cost model for each legacy language, so the collection reaches the context. */
  private static ProtocolParams pparams() {
    Map<Integer, long[]> models = new HashMap<>();
    models.put(CostModels.PLUTUS_V1, new long[166]);
    models.put(CostModels.PLUTUS_V2, new long[175]);
    models.put(CostModels.PLUTUS_V3, new long[251]);
    return new ProtocolParams(
        0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, new CostModels(models));
  }

  private static Map<Transaction.Input, UtxoEntry> utxo() {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(TXID, 0),
        new UtxoEntry(5_000_000, Credential.keyHash(KEY), MultiAsset.EMPTY));
    return utxo;
  }

  private static byte[] map(Map<Integer, byte[]> fields) {
    CborWriter w = new CborWriter().writeMapHeader(fields.size());
    for (Map.Entry<Integer, byte[]> e : fields.entrySet()) {
      w.writeUInt(e.getKey()).writeEncoded(e.getValue());
    }
    return w.toByteArray();
  }

  private static byte[] encoded(java.util.function.Consumer<CborWriter> write) {
    CborWriter w = new CborWriter();
    write.accept(w);
    return w.toByteArray();
  }

  private static byte[] filled(int n, int v) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) v);
    return a;
  }
}
