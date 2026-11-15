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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression: the live Preprod monitor (darwin-1, 2026-06-14) flagged phase-2-failed transactions as
 * phase-1-invalid with "collateral input is not ada-only" — bean rejected multi-asset collateral
 * inputs the network accepted. bean applied the <em>Alonzo</em> rule (each collateral input must be
 * ada-only), but Babbage (CIP-40) relaxed this: collateral inputs may carry multi-assets as long as
 * the <em>collateral balance</em> is ada-only.
 *
 * <p>Upstream {@code Babbage.Rules.Utxo.validateCollateralContainsNonADA}:
 *
 * <pre>{@code
 * totalCollateralBalance = collateralBalance <-> (collateralReturn ^. valueTxOutL)   -- inputs - return
 * allNonAdaIsConsumedByReturn = Val.isAdaOnly totalCollateralBalance                  -- CollateralContainsNonADA
 * }</pre>
 *
 * The ada-only check is on the <b>balance</b> (Σ collateral inputs − collateral return), never on
 * individual inputs or on the return output. A multi-asset collateral input whose assets are returned
 * by the collateral return is valid.
 */
final class Regression_babbage_collateral_balance_ada_only {

  private static final byte[] SEED = filled(32, 0x42);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static WitnessSet witnessFor(byte[] txId) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    return new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))));
  }

  /** A phase-2-failed tx whose collateral inputs carry assets, all returned by the collateral return. */
  @Test
  void acceptsMultiassetCollateralWhenTheReturnTakesTheAssets() {
    Transaction.Input collateralIn = new Transaction.Input(filled(32, 0x02), 0);
    byte[] txId = Blake2b.hash256(new byte[] {9});
    AssetId assetA = new AssetId(filled(28, 0xAB), filled(4, 0xCD));

    // collateral input = 5 ADA + 10×assetA
    Map<AssetId, BigInteger> inAssets = new HashMap<>();
    inAssets.put(assetA, BigInteger.valueOf(10));
    UtxoEntry collateralEntry = new UtxoEntry(5_000_000L, null, new MultiAsset(inAssets));

    // collateral return = 3 ADA + 10×assetA  → the assets are fully returned
    Map<AssetId, BigInteger> retAssets = new HashMap<>();
    retAssets.put(assetA, BigInteger.valueOf(10));
    Transaction.Output colReturn =
        new Transaction.Output(
            com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), new Transaction.Value(3_000_000, new MultiAsset(retAssets)));

    // Σ collateral 5_000_000 == return 3_000_000 + total 2_000_000; balance multi-asset = {} (ada-only).
    Transaction.Collateral collateral =
        new Transaction.Collateral(List.of(collateralIn), colReturn, 2_000_000);
    // AR4-03: a real regular input (bad-inputs/empty-input are unconditional upstream).
    Transaction.Input regular = new Transaction.Input(filled(32, 0x01), 0);
    Transaction tx =
        new Transaction(txId, List.of(regular), List.of(), 0, 0, 0, Certificates.NONE, collateral);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), witnessFor(txId), filled(10, 0), null, false);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(regular, UtxoEntry.ofCoin(2_000_000));
    utxo.put(collateralIn, collateralEntry);
    assertDoesNotThrow(
        () -> new LedgerValidator(utxo).applyBlockTransaction(blockTx),
        "multi-asset collateral whose assets are fully returned has an ada-only balance (Babbage+)");
  }

  /** Same multi-asset collateral, but an ada-only return — the assets are NOT returned, so the balance is not ada-only. */
  @Test
  void rejectsCollateralWhoseBalanceStillHoldsMultiasset() {
    Transaction.Input collateralIn = new Transaction.Input(filled(32, 0x02), 0);
    byte[] txId = Blake2b.hash256(new byte[] {9});
    AssetId assetA = new AssetId(filled(28, 0xAB), filled(4, 0xCD));

    Map<AssetId, BigInteger> inAssets = new HashMap<>();
    inAssets.put(assetA, BigInteger.valueOf(10));
    UtxoEntry collateralEntry = new UtxoEntry(5_000_000L, null, new MultiAsset(inAssets));

    // ada-only return: the coin balances (5M == 3M + 2M) but assetA is left in the balance.
    Transaction.Output adaOnlyReturn =
        new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(3_000_000));
    Transaction.Collateral collateral =
        new Transaction.Collateral(List.of(collateralIn), adaOnlyReturn, 2_000_000);
    Transaction tx =
        new Transaction(txId, List.of(), List.of(), 0, 0, 0, Certificates.NONE, collateral);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), witnessFor(txId), filled(10, 0), null, false);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(collateralIn, collateralEntry);
    assertThrows(
        ValidationException.class,
        () -> new LedgerValidator(utxo).applyBlockTransaction(blockTx),
        "collateral balance still holds a multi-asset → CollateralContainsNonADA");
  }
}
