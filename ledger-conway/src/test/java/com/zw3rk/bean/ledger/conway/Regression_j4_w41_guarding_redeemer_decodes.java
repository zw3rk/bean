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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * J4 (Plutus V4 step L5): a Dijkstra witness set of rc-2026w41 with a guarding redeemer (tag 6)
 * decodes, the redeemer typed as {@link WitnessSet.Redeemer.Tag#GUARD}, instead of failing with
 * "unknown redeemer tag 6" and leaving the transaction undecodable.
 *
 * <p><b>The rule.</b> The Dijkstra purpose decoder reads tag 6 as {@code DijkstraGuarding}:
 * cardano-ledger {@code 505fa722} {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/
 * Scripts.hs:173-182} ({@code 6 -> DijkstraGuarding <$> decCBOR}); the pin {@code a8202cd7f3}
 * {@code :169-178} and the relays' {@code cardano-ledger-conway-1.22.1.0} {@code :150-159} read it
 * the same way. Conway's decoder knows tags 0 to 5 only ({@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/Scripts.hs:292-300} at the pin). By the owner's ruling
 * of 2026-10-14 bean types it from {@link LeiosPrototype#W41} only (no W36 transaction can carry a
 * valid guarding redeemer: {@code eraMaxLanguage = PlutusV3} at {@code d93c6546}, and PlutusV1-V3
 * refuse a script-hash guard), so every earlier generation, and every Conway protocol version,
 * still refuses it.
 */
final class Regression_j4_w41_guarding_redeemer_decodes {

  private static final byte[] DATA = {0x18, 0x2a}; // I 42

  /** {@code {5: {[tag, index]: [I 42, [mem, steps]]}}}. */
  private static byte[] witnessSet(int tag, int index) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(5).writeMapHeader(1);
    w.writeArrayHeader(2).writeUInt(tag).writeUInt(index);
    w.writeArrayHeader(2).writeEncoded(DATA).writeArrayHeader(2).writeUInt(700).writeUInt(9000);
    return w.toByteArray();
  }

  /** (−) Under W41 at protocol version 12, redeemer tag 6 is a guarding redeemer. */
  @Test
  void w41AtProtocolVersion12DecodesTagSixAsAGuardingRedeemer() {
    WitnessSet decoded = ConwayTx.decodeWitnessSet(witnessSet(6, 1), 12, LeiosPrototype.W42);
    assertEquals(1, decoded.redeemers().size());
    WitnessSet.Redeemer redeemer = decoded.redeemers().getFirst();
    assertEquals(WitnessSet.Redeemer.Tag.GUARD, redeemer.tag());
    assertEquals(6, redeemer.tag().ordinal(), "the tag's ordinal is its wire value");
    assertEquals(1, redeemer.index());
    assertArrayEquals(DATA, redeemer.redeemerCbor());
    assertEquals(700, redeemer.exUnitsMem());
    assertEquals(9000, redeemer.exUnitsSteps());
  }

  /** (+) Every earlier generation at 12, and W41 at a Conway protocol version, refuse tag 6. */
  @Test
  void everyEarlierGenerationAndEveryConwayVersionStillRefusesTagSix() {
    for (LeiosPrototype generation : LeiosPrototype.values()) {
      for (int pv = 9; pv <= 12; pv++) {
        if (generation.atLeast(LeiosPrototype.W42) && pv >= 12) {
          continue;
        }
        int at = pv;
        IllegalStateException refused =
            assertThrows(
                IllegalStateException.class,
                () -> ConwayTx.decodeWitnessSet(witnessSet(6, 1), at, generation),
                generation + " at PV " + pv);
        assertTrue(refused.getMessage().contains("unknown redeemer tag 6"), refused.getMessage());
      }
    }
    assertThrows(IllegalStateException.class, () -> ConwayTx.decodeWitnessSet(witnessSet(6, 1)));
    assertThrows(
        IllegalStateException.class, () -> ConwayTx.decodeWitnessSet(witnessSet(6, 1), 12));
  }

  /** (+) Tag 7 is refused under W41 too: the Dijkstra purposes end at 6. */
  @Test
  void w41StillRefusesTagSeven() {
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeWitnessSet(witnessSet(7, 0), 12, LeiosPrototype.W42));
  }

  /** (+) Tags 0 to 5 decode to the same redeemer under every generation and decoder overload. */
  @Test
  void tagsZeroToFiveDecodeTheSameUnderEveryGeneration() {
    for (int tag = 0; tag <= 5; tag++) {
      WitnessSet.Redeemer conway =
          ConwayTx.decodeWitnessSet(witnessSet(tag, 3), 12).redeemers().getFirst();
      assertEquals(WitnessSet.Redeemer.Tag.values()[tag], conway.tag());
      for (LeiosPrototype generation : LeiosPrototype.values()) {
        WitnessSet.Redeemer typed =
            ConwayTx.decodeWitnessSet(witnessSet(tag, 3), 12, generation).redeemers().getFirst();
        assertEquals(conway.tag(), typed.tag(), generation + " tag " + tag);
        assertEquals(3, typed.index());
        assertArrayEquals(conway.redeemerCbor(), typed.redeemerCbor());
      }
    }
  }

  /**
   * (+) A guarding redeemer that reaches the Conway phase-2 path finds no script: a Conway {@link
   * Transaction} carries no guards, so the redeemer fails closed. Dijkstra phase 2 ({@code
   * DijkstraPhase2}) is the path that resolves it.
   */
  @Test
  void theConwayPhase2PathResolvesNoGuardingScript() {
    WitnessSet.PlutusScript script =
        new WitnessSet.PlutusScript(
            WitnessSet.PlutusScript.Language.V3, new byte[] {0x43, 0x01, 0x01, 0x00});
    WitnessSet.Redeemer guard =
        new WitnessSet.Redeemer(WitnessSet.Redeemer.Tag.GUARD, 0, null, DATA, 1000, 1000);
    WitnessSet ws =
        new WitnessSet(
            List.of(), List.of(), List.of(), List.of(), List.of(script), List.of(), List.of(guard));
    Transaction tx =
        new Transaction(
            new byte[32],
            List.of(),
            List.of(),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
            new MultiAsset(Map.<AssetId, BigInteger>of()),
            List.of(),
            0,
            -1,
            List.of(),
            List.of());
    Phase2Validator.Result result = Phase2Validator.evaluateScripts(tx, ws, null, Map.of());
    assertFalse(result.valid());
    assertTrue(
        result.errors().getFirst().contains("no Plutus script found for redeemer 0 (tag=GUARD)"),
        result.errors().toString());
  }
}
