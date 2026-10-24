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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * LED40-1 (node-app): the snapshot-served Dijkstra reference-script fee tiers reach the fee rule
 * the forge and relay paths judge by. A fee that clears the Conway-constant minimum is too small
 * under governed tiers (stride 12_800, multiplier 2) and is rejected with {@code FeeTooSmall},
 * while the tier-correct fee is accepted.
 */
final class Regression_led40_1_governed_ref_script_fee {

  private static final long REF_SIZE = 25_600L;
  private static final long CONWAY_MIN = 25_600L * 15L; // 384_000
  private static final long GOVERNED_MIN = 192_000L + 384_000L; // 576_000

  private static Map<Transaction.Input, UtxoEntry> utxo(Transaction.Input input, long coin) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, new UtxoEntry(coin, null, MultiAsset.EMPTY, (int) REF_SIZE));
    return utxo;
  }

  private static Transaction tx(byte[] txId, Transaction.Input input, long fee) {
    byte[] addr = new byte[29];
    Arrays.fill(addr, (byte) 0x60);
    return new Transaction(
        txId,
        List.of(input),
        List.of(new Transaction.Output(addr, Transaction.Value.ada(2_000_000L - fee))),
        fee);
  }

  private static ProtocolParams params(boolean governed) {
    ProtocolParams pp = new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.of(15, 1));
    return governed ? pp.withRefScriptCosts(12_800L, Ratio.of(2, 1)) : pp;
  }

  @Test
  void constantClearingFeeIsTooSmallUnderGovernedTiers() {
    byte[] txId = new byte[32];
    Arrays.fill(txId, (byte) 0x40);
    Transaction.Input input = new Transaction.Input(txId, 0);
    Transaction t = tx(txId, input, CONWAY_MIN);

    assertDoesNotThrow(
        () ->
            new LedgerValidator(utxo(input, 2_000_000L), params(false), 0)
                .requireFeeAndSize(t, 100));

    ValidationException rejected =
        assertThrows(
            ValidationException.class,
            () ->
                new LedgerValidator(utxo(input, 2_000_000L), params(true), 0)
                    .requireFeeAndSize(t, 100));
    assertTrue(
        rejected.getMessage().contains("below min-fee"),
        "the rejection names the failure, was: " + rejected.getMessage());
  }

  @Test
  void tierCorrectFeePassesUnderGovernedTiers() {
    byte[] txId = new byte[32];
    Arrays.fill(txId, (byte) 0x41);
    Transaction.Input input = new Transaction.Input(txId, 0);
    Transaction t = tx(txId, input, GOVERNED_MIN);
    assertDoesNotThrow(
        () ->
            new LedgerValidator(utxo(input, 2_000_000L), params(true), 0)
                .requireFeeAndSize(t, 100));
  }
}
