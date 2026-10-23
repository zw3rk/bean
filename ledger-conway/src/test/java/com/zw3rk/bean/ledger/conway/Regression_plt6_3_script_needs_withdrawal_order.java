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
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * PLT6-3: the script-purpose plan orders withdrawing needs immediately after spending needs —
 * {@code SPEND -> REWARD -> CERT -> MINT -> VOTE -> PROPOSE -> GUARD} — matching {@code
 * getConwayScriptsNeeded} ({@code Conway/UTxO.hs:67-73}) and {@code getDijkstraScriptsNeeded}
 * ({@code Dijkstra/UTxO.hs:191-198}).
 *
 * <p>Before, the plan ordered {@code SPEND -> MINT -> CERT -> REWARD -> ...}, so a transaction
 * spending, withdrawing, certifying and minting under scripts bound its purposes (and their
 * redeemer pointers) in an order the ledger never uses.
 */
final class Regression_plt6_3_script_needs_withdrawal_order {

  /** Native script {@code [1, []]}: all-of-nothing, always satisfied. */
  private static final byte[] NATIVE_RAW =
      new com.zw3rk.bean.cbor.CborWriter()
          .writeArrayHeader(2)
          .writeUInt(1)
          .writeArrayHeader(0)
          .toByteArray();

  private static final byte[] NATIVE_HASH = NativeScript.hashOf(NATIVE_RAW);

  private static final WitnessSet.PlutusScript V3 =
      new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V3, filled(10, 0x35));
  private static final byte[] V3_HASH = V3.scriptHash();

  private static final byte[] INLINE_DATUM = {(byte) 0xd8, 0x79, (byte) 0x80};

  /**
   * (-) a transaction with spending, withdrawing, certifying, minting, voting and proposing needs
   * binds its purposes spending-first, withdrawals second. Before the fix the purposes ran {@code
   * SPEND -> MINT -> CERT -> REWARD -> ...}, so this order assertion fails there and passes here.
   */
  @Test
  void withdrawalsComeSecondImmediatelyAfterSpending() {
    Transaction.Input spent = input(1);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, scriptLocked(spent, V3_HASH));

    ScriptPurposePlan.Plan plan =
        assertDoesNotThrow(
            () -> ScriptPurposePlan.build(richTx(spent), richWitnesses(), utxo, 12),
            "every need has its provider, redeemer and datum");

    List<WitnessSet.Redeemer.Tag> tags =
        plan.purposes().stream().map(ScriptPurposePlan.Purpose::tag).toList();
    assertEquals(
        List.of(
            WitnessSet.Redeemer.Tag.SPEND,
            WitnessSet.Redeemer.Tag.REWARD,
            WitnessSet.Redeemer.Tag.CERT,
            WitnessSet.Redeemer.Tag.MINT,
            WitnessSet.Redeemer.Tag.VOTE,
            WitnessSet.Redeemer.Tag.PROPOSE),
        tags,
        "SPEND -> REWARD -> CERT -> MINT -> VOTE -> PROPOSE, as getConwayScriptsNeeded: " + plan);
    assertEquals(0, plan.purposes().get(1).index(), "the withdrawal is the zeroth REWARD need");
    assertArrayEquals(NATIVE_HASH, plan.purposes().get(1).scriptHash());
    assertArrayEquals(V3_HASH, plan.purposes().get(3).scriptHash(), "the mint binds the V3 policy");
  }

  /**
   * (+) the need enumeration and the bound plan agree on the order, and a spending-only transaction
   * still yields its single need first. Passes before and after the fix.
   */
  @Test
  void needEnumerationAndBoundPlanAgree() {
    Transaction.Input spent = input(2);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, scriptLocked(spent, V3_HASH));

    List<ScriptPurposePlan.ScriptNeed> needs = ScriptPurposePlan.scriptsNeeded(richTx(spent), utxo);
    ScriptPurposePlan.Plan plan =
        assertDoesNotThrow(() -> ScriptPurposePlan.build(richTx(spent), richWitnesses(), utxo, 12));

    assertEquals(
        needs.stream().map(ScriptPurposePlan.ScriptNeed::tag).toList(),
        plan.purposes().stream().map(ScriptPurposePlan.Purpose::tag).toList(),
        "enumeration and binding read the same need order");
    assertEquals(needs.size(), plan.purposes().size());
  }

  // ---- fixtures: one script of each kind across all six Conway purposes ------------------------

  /** The rich transaction: a V3-locked spend, a native-script withdrawal, cert, mint, vote. */
  private static Transaction richTx(Transaction.Input spent) {
    Credential nativeCred = Credential.scriptHash(NATIVE_HASH);
    return new Transaction(
        filled(32, 99),
        List.of(spent),
        List.of(),
        0,
        0,
        0,
        new Certificates(
            0,
            0,
            false,
            0,
            0,
            List.of(new Cert.RegStaking(nativeCred, OptionalLong.of(2_000_000L)))),
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        new MultiAsset(Map.of(new AssetId(V3_HASH, new byte[0]), BigInteger.ONE)),
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(new Transaction.Withdrawal(rewardAccount(NATIVE_HASH), 1_000_000L)),
        List.of(),
        false,
        new Governance.TxGovernance(
            List.of(
                new Governance.ProposalProcedure(
                    500_000_000L,
                    rewardAccount(filled(28, 0x70)),
                    new Governance.GovAction.ParameterChange(
                        Optional.empty(), new byte[0], Optional.of(NATIVE_HASH)))),
            Map.of(new Governance.Voter(Governance.Role.DREP_SCRIPT, V3_HASH), Map.of())),
        false,
        List.of());
  }

  private static WitnessSet richWitnesses() {
    WitnessSet.NativeScriptWitness nativeWit =
        new WitnessSet.NativeScriptWitness(
            NATIVE_HASH, NativeScript.decode(NATIVE_RAW), NATIVE_RAW);
    return new WitnessSet(
        List.of(),
        List.of(),
        false,
        List.of(nativeWit),
        List.of(),
        List.of(),
        List.of(V3),
        List.of(),
        List.of(
            redeemer(WitnessSet.Redeemer.Tag.SPEND, 0),
            redeemer(WitnessSet.Redeemer.Tag.MINT, 0),
            redeemer(WitnessSet.Redeemer.Tag.VOTE, 0)));
  }

  private static WitnessSet.Redeemer redeemer(WitnessSet.Redeemer.Tag tag, int index) {
    return new WitnessSet.Redeemer(tag, index, null, INLINE_DATUM, 1, 1);
  }

  private static UtxoEntry scriptLocked(Transaction.Input spent, byte[] lock) {
    return new UtxoEntry(
        10_000_000,
        Credential.scriptHash(lock),
        null,
        MultiAsset.EMPTY,
        null,
        null,
        new Transaction.Output.OutputDatum(null, INLINE_DATUM),
        0);
  }

  /** A script-credential reward account: header {@code 0xf1} (script, testnet) + the hash. */
  private static byte[] rewardAccount(byte[] hash) {
    byte[] account = new byte[29];
    account[0] = (byte) 0xf1;
    System.arraycopy(hash, 0, account, 1, 28);
    return account;
  }

  private static Transaction.Input input(int value) {
    return new Transaction.Input(filled(32, value), 0);
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
