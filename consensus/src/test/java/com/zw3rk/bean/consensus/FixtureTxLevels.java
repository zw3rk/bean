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
package com.zw3rk.bean.consensus;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * A {@link TxLevelProjection} built from declared fixtures, for the {@code consensus} fold tests.
 *
 * <p><b>Why consensus cannot use the real one.</b> {@code DijkstraTxLevels} lives in {@code
 * ledger-dijkstra}, and {@code consensus} is the same ADR-0009 layer — it may not name that module
 * in production, and deliberately does not name it in test either, because the whole point of the
 * seam is that the era-agnostic fold never learns about a specific era. What consensus owns is
 * "given levels, fold them right"; the Dijkstra projection's own correctness (order, the per-level
 * id, fee-bearing, the withdrawal refusal) is pinned in {@code ledger-dijkstra} by {@code
 * TxLevelProjectionSeamTest}, and the two are pinned together end to end in {@code node-app}'s
 * {@code UtxoProjectionLedgerDifferentialTest}, the one module that depends on both.
 *
 * <p><b>Not a re-implementation of the Dijkstra rule.</b> It does not parse key 23 at all: the test
 * hands it the levels it built, and it only mechanically supplies the two things a projection must
 * — each level's id, which is {@link Blake2b#hash256} of that level's <em>own</em> bytes, and the
 * fee-bearing flag, which is the parent's alone. A level's {@link Transaction} is decoded from a
 * Conway-shaped twin (the parent's body minus key 23, which the strict Conway decoder can read) and
 * then re-stamped with the real id — exactly what {@code DijkstraLedgerValidator.withGuards} does
 * for the real projection.
 */
public final class FixtureTxLevels implements TxLevelProjection {

  /**
   * One declared hierarchy.
   *
   * @param parentBody the real parent body, carrying {@code sub_transactions} (key 23)
   * @param parentConwayTwin the same body with key 23 removed, so {@code ConwayTx} can decode it
   * @param subBodies the sub-transaction bodies, in fold (wire) order
   */
  public record Hierarchy(byte[] parentBody, byte[] parentConwayTwin, List<byte[]> subBodies) {}

  private final Map<String, Hierarchy> byParentBody = new LinkedHashMap<>();

  public FixtureTxLevels(Hierarchy... hierarchies) {
    for (Hierarchy h : hierarchies) {
      byParentBody.put(HexFormat.of().formatHex(h.parentBody()), h);
    }
  }

  @Override
  public boolean isHierarchy(byte[] rawBody) {
    return byParentBody.containsKey(HexFormat.of().formatHex(rawBody));
  }

  @Override
  public List<TxLevel> levelsOf(byte[] rawBody) {
    Hierarchy h = byParentBody.get(HexFormat.of().formatHex(rawBody));
    if (h == null) {
      return TxLevelProjection.CONWAY.levelsOf(rawBody);
    }
    List<TxLevel> levels = new ArrayList<>(h.subBodies().size() + 1);
    for (byte[] sub : h.subBodies()) {
      levels.add(level(sub, sub, false)); // a sub body is already Conway-shaped
    }
    levels.add(level(h.parentBody(), h.parentConwayTwin(), true));
    return List.copyOf(levels);
  }

  /**
   * The era judge of this fixture: a declared hierarchy is a transaction its era reads, so the
   * block that carries it stands; any other body the Conway decoder refused stays refused.
   */
  @Override
  public void requireEraDecodes(
      byte[] rawBody, byte[] rawWitnessSet, RuntimeException conwayRefusal) {
    if (!isHierarchy(rawBody)) {
      throw conwayRefusal;
    }
  }

  @Override
  public String toString() {
    return "FixtureTxLevels" + byParentBody.keySet();
  }

  /** A level whose id hashes {@code rawBody} but whose fields come from {@code decodable}. */
  private static TxLevel level(byte[] rawBody, byte[] decodable, boolean feeBearing) {
    byte[] txId = Blake2b.hash256(rawBody);
    // A sub level is held to Dijkstra's SSubTx required-field list, which has no fee key, exactly
    // as the real projection decodes it (SubTransaction -> DijkstraTx.decodeBody(raw, true)).
    Transaction conway =
        ConwayTx.decodeBody(
            decodable,
            false,
            feeBearing ? ConwayTx.BodyLevel.TOP_LEVEL : ConwayTx.BodyLevel.SUB_TRANSACTION);
    return new TxLevel(
        txId, rawBody, withId(conway, txId), ConwayTx.rawOutputs(rawBody), feeBearing);
  }

  /** Rebuild {@code tx} with {@code txId} — the canonical 19-arg copy, nothing else changed. */
  private static Transaction withId(Transaction tx, byte[] txId) {
    return new Transaction(
        txId,
        tx.inputs(),
        tx.outputs(),
        tx.fee(),
        tx.withdrawals(),
        tx.donation(),
        tx.certificates(),
        tx.collateral(),
        tx.requiredSigners(),
        tx.validityInterval(),
        tx.mint(),
        tx.referenceInputs(),
        tx.networkId(),
        tx.currentTreasuryValue(),
        tx.requiredKeyWitnesses(),
        tx.withdrawalEntries(),
        tx.requiredScriptWitnesses(),
        tx.hasGovernanceActions(),
        tx.governance());
  }
}
