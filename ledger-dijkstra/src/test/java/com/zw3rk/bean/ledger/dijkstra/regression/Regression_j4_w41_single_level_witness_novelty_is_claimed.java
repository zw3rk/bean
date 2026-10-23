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

import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.guards;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.parentBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.scriptCredential;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subBody;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.subTransactions;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.transaction;
import static com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.witnessSet;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.ledger.dijkstra.regression.HierarchyWire.Field;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * J4, the single-level shape, at the seam: under rc-2026w41 the Dijkstra level projection claims a
 * raw-parts transaction without {@code sub_transactions} whose only Dijkstra novelty is in its
 * witness set (a guarding redeemer, or Plutus V4 witness scripts in key 8), and projects it to one
 * level, so the folds and the block-path judge apply it as any other transaction. From W36 a
 * guarding redeemer is claimed the same way, so an adopted Conway body is folded instead of
 * quarantining σ; Plutus V4 key 8 stays W41. Before W36 a Conway-shaped body is claimed only when
 * it is a hierarchy. A body that itself carries a
 * Dijkstra-only key (23 to 27) is claimed by {@code foldsAsLevels} in every generation, hierarchy
 * or not.
 *
 * <p><b>The rule.</b> BBODY runs LEDGERS over every transaction (cardano-ledger pin {@code
 * a8202cd7f3} {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/Bbody.hs:358-366}; {@code
 * cardano-ledger-conway-1.22.1.0} {@code :342-345}), whose UTXO spends the inputs and creates the
 * outputs ({@code Dijkstra/Rules/Utxo.hs:456-457}; relays {@code :284-285}). The guarding redeemer
 * ({@code Dijkstra/Scripts.hs:177}, relays {@code :158}) and key 8 ({@code 505fa722} {@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:664}) need PlutusV4, which runs from
 * rc-2026w41 only ({@code 505fa722} {@code Dijkstra/Scripts.hs:485}; {@code PlutusV3} at the pin
 * {@code :469} and at the relays {@code :367}).
 */
final class Regression_j4_w41_single_level_witness_novelty_is_claimed {

  private static final WitnessSet.PlutusScript GUARD_SCRIPT =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4, HexFormat.of().parseHex("4701000022220011"));

  private static final TxLevelProjection W41 = DijkstraTxLevels.of(LeiosPrototype.W42);

  private static Field guardingRedeemer() {
    return new Field(
        5,
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(6)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(1_000)
            .writeUInt(1_000_000)
            .toByteArray());
  }

  private static Field plutusV4Witness() {
    return new Field(
        8,
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeBytes(GUARD_SCRIPT.cbor())
            .toByteArray());
  }

  private static byte[] guardedBody(Field... extra) {
    Field[] fields = new Field[extra.length + 1];
    fields[0] = guards(scriptCredential(GUARD_SCRIPT.scriptHash()));
    System.arraycopy(extra, 0, fields, 1, extra.length);
    return parentBody(fields);
  }

  /** (−) W41: a guarding redeemer, or key 8, beside a Conway-shaped body is claimed. */
  @Test
  void w41ClaimsASingleLevelWitnessNovelty() {
    byte[] body = guardedBody();
    assertTrue(W41.claimsRawParts(body, witnessSet(body, guardingRedeemer())), "tag 6");
    assertTrue(W41.claimsRawParts(body, witnessSet(body, plutusV4Witness())), "key 8");
    assertTrue(
        W41.claimsRawParts(body, witnessSet(body, guardingRedeemer(), plutusV4Witness())), "both");
    assertFalse(W41.isHierarchy(body), "it is no hierarchy");
  }

  /** (−) The claimed transaction projects to one level: the body itself, under its own id. */
  @Test
  void itProjectsToOneLevel() {
    byte[] body = guardedBody();
    List<TxLevelProjection.TxLevel> levels = W41.levelsOf(body);
    assertEquals(1, levels.size());
    assertArrayEquals(Blake2b.hash256(body), levels.get(0).txId());
    assertTrue(levels.get(0).feeBearing());
    assertEquals(1, levels.get(0).rawOutputs().size());
  }

  /**
   * (+) W35, and an unarmed projection, still claim only a hierarchy. W36 claims the guarding
   * redeemer so the body folds.
   */
  @Test
  void beforeW36OnlyAHierarchyIsClaimedAndW36ClaimsAGuardingRedeemer() {
    byte[] body = guardedBody();
    byte[] wits = witnessSet(body, guardingRedeemer());
    assertFalse(
        DijkstraTxLevels.of(LeiosPrototype.NONE).claimsRawParts(body, wits), "W35");
    assertTrue(
        DijkstraTxLevels.of(LeiosPrototype.W36).claimsRawParts(body, wits),
        "W36 folds a tag-6 body");
    assertFalse(DijkstraTxLevels.INSTANCE.claimsRawParts(body, wits), "the armed one (unarmed)");
    assertFalse(
        DijkstraTxLevels.of(LeiosPrototype.W36).judgesRawParts(body, wits),
        "W36 folds the guard and does not judge it");
    assertTrue(
        DijkstraTxLevels.of(LeiosPrototype.W42).judgesRawParts(body, wits), "W41 judges tag 6");
    byte[] sub = subBody();
    byte[] hierarchy = parentBody(subTransactions(transaction(sub, witnessSet(sub), null)));
    assertTrue(DijkstraTxLevels.of(LeiosPrototype.W36).claimsRawParts(hierarchy, null));
  }

  /**
   * (+) Tag 6 does not hide a witness key this generation does not read. Key 8 before W41, and any
   * key past 8, stay unclaimed, so the σ census still counts them.
   */
  @Test
  void aGuardingRedeemerDoesNotHideAnUnreadWitnessKey() {
    byte[] body = guardedBody();
    byte[] key8 = witnessSet(body, guardingRedeemer(), plutusV4Witness());
    byte[] unknown =
        witnessSet(
            body,
            guardingRedeemer(),
            new Field(99, new CborWriter().writeUInt(0).toByteArray()));
    TxLevelProjection w36 = DijkstraTxLevels.of(LeiosPrototype.W36);
    assertFalse(w36.claimsRawParts(body, key8), "W36 key 8");
    assertFalse(w36.claimsRawParts(body, unknown), "W36 key 99");
    assertFalse(W41.claimsRawParts(body, unknown), "W41 key 99");
    assertTrue(W41.claimsRawParts(body, key8), "W41 reads key 8");
  }

  /** (+) W41 with no witness novelty is not claimed. A Dijkstra-only body key is, and is one level. */
  @Test
  void w41DoesNotClaimAConwayBodyWithoutNovelty() {
    byte[] body = guardedBody();
    assertFalse(W41.claimsRawParts(body, witnessSet(body)), "no novelty");
    assertFalse(W41.claimsRawParts(body, null), "a bare body");
    byte[] directDeposit =
        guardedBody(new Field(25, new CborWriter().writeMapHeader(0).toByteArray()));
    assertFalse(W41.isHierarchy(directDeposit), "key 25 alone is not a hierarchy");
    assertTrue(W41.foldsAsLevels(directDeposit), "key 25 is folded through levelsOf");
    assertTrue(
        W41.claimsRawParts(directDeposit, witnessSet(directDeposit, guardingRedeemer())),
        "a Dijkstra-only body key is claimed by the level fold, not by the witness rule");
  }

  /** (+) One instance per generation, so arming it twice is idempotent. */
  @Test
  void oneInstancePerGeneration() {
    assertSame(W41, DijkstraTxLevels.of(LeiosPrototype.W42));
    assertEquals(LeiosPrototype.W42, DijkstraTxLevels.of(LeiosPrototype.W42).generation());
  }
}
