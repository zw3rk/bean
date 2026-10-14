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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Regression: when a transaction minted under MORE THAN ONE Plutus policy, {@code
 * Phase2Validator.findScript}'s MINT branch ignored {@code redeemer.index()} — it looped over the
 * mint's policy ids and returned the FIRST one whose script resolved. So every mint redeemer ran
 * the same (first-resolving) script. A multi-policy mint then ran one policy's script against a
 * different policy's redeemer/scriptInfo, failing with a spurious type error (e.g. {@code unBData
 * got Constr}) even though the chain accepted the tx (isValid=True).
 *
 * <p>This was the root cause of the residual live-Preprod "V3 MINT unBData got Constr" phase-2
 * divergences (proven offline against cardano-ledger's own translation + evaluator: the real
 * policy-A script SUCCEEDS on bean's policy-A ScriptContext; bean had been running policy-B's
 * script). See lode/research/plutus/phase2-live-differential.md.
 *
 * <p>Fix: index the sorted distinct mint policy ids exactly as the scriptInfo/purpose is built,
 * reusing {@code ScriptContextBuilder.mintPolicy(redeemer, tx)}.
 *
 * <p>Test shape: mint under two policies whose validators differ — one always succeeds, one always
 * fails. Correct index-based pairing fails EXACTLY the redeemer of the failing policy (cardinality
 * 1). The old first-resolving bug runs the same script for both redeemers (cardinality 0 or 2).
 */
final class Regression_phase2_multi_mint_script_pairing {

  /**
   * A trivial V3 validator {@code (lam ctx [(lam k (con unit ())) (con integer k)])} — ignores its
   * context and succeeds: it ends in unit, as a V3 script must (X54); {@code k} only gives each
   * script its own hash.
   */
  private static WitnessSet.PlutusScript v3Pass(int k) {
    UplcAst.Program p =
        new UplcAst.Program(
            new UplcAst.Version(1, 1, 0),
            new UplcAst.Term.Lambda(
                UplcAst.Name.deBruijn(0),
                new UplcAst.Term.Apply(
                    new UplcAst.Term.Lambda(
                        UplcAst.Name.deBruijn(0),
                        new UplcAst.Term.Constant(new UplcAst.Const.UnitValue())),
                    new UplcAst.Term.Constant(
                        new UplcAst.Const.IntegerValue(BigInteger.valueOf(k))))));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3,
        new CborWriter().writeBytes(UplcFlatEncoder.encode(p)).toByteArray());
  }

  /** A V3 validator {@code (lam ctx error)} — ignores its context and always fails. */
  private static WitnessSet.PlutusScript v3Fail() {
    UplcAst.Program p =
        new UplcAst.Program(
            new UplcAst.Version(1, 1, 0),
            new UplcAst.Term.Lambda(UplcAst.Name.deBruijn(0), new UplcAst.Term.Error()));
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3,
        new CborWriter().writeBytes(UplcFlatEncoder.encode(p)).toByteArray());
  }

  private static WitnessSet.Redeemer mint(int index) {
    return new WitnessSet.Redeemer(
        WitnessSet.Redeemer.Tag.MINT, index, null, new byte[] {0x00}, 100_000_000, 100_000_000);
  }

  @Test
  void eachMintRedeemerRunsItsOwnPolicyScript() {
    WitnessSet.PlutusScript pass = v3Pass(0);
    WitnessSet.PlutusScript fail = v3Fail();
    byte[] name = new byte[] {(byte) 't'};

    // Mint one asset under each policy (insertion order pass-then-fail; the bug's "first-resolving"
    // pick would be `pass` for both redeemers regardless).
    Map<AssetId, BigInteger> q = new LinkedHashMap<>();
    q.put(new AssetId(pass.scriptHash(), name), BigInteger.ONE);
    q.put(new AssetId(fail.scriptHash(), name), BigInteger.ONE);
    MultiAsset mintBundle = new MultiAsset(q);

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
            mintBundle,
            List.of(),
            0,
            -1,
            List.of(),
            List.of());

    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(pass, fail),
            List.of(),
            List.of(mint(0), mint(1)));

    Phase2Validator.Result r = Phase2Validator.evaluateScripts(tx, ws, null, Map.of());

    assertFalse(
        r.errors().stream().anyMatch(e -> e.contains("no Plutus script found")),
        "both mint validators must resolve by policy id");

    // The mint redeemer index points into the sorted distinct policy ids; the failing redeemer is
    // the one whose policy is the failing script's hash.
    int failIndex = Arrays.compareUnsigned(fail.scriptHash(), pass.scriptHash()) < 0 ? 0 : 1;

    assertEquals(
        1,
        r.failedRedeemers().cardinality(),
        "exactly one mint redeemer (the failing policy's) must fail — the bug ran one script for"
            + " both");
    assertTrue(
        r.failedRedeemers().get(failIndex),
        "the failing policy's redeemer (sorted index "
            + failIndex
            + ") must be the one that fails");
    assertFalse(
        r.failedRedeemers().get(1 - failIndex), "the succeeding policy's redeemer must pass");
  }
}
