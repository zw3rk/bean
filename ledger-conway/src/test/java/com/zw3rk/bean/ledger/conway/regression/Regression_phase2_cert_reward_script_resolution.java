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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Regression: the live Preprod monitor reported "no Plutus script found for redeemer N" on real txs.
 * {@code Phase2Validator.findScript} resolved SPEND (by spent-output credential) and MINT (by policy
 * id) via {@code resolveByHash} (witness OR reference scripts), but CERT/REWARD/VOTE/PROPOSE only
 * resolved when there was exactly ONE witness script — so a reward/cert validator supplied as a
 * reference script, or alongside another script, was never found.
 *
 * <p>Fix: resolve CERT and REWARD by their script credential's hash (the reward-account credential /
 * the cert's credential), the same {@code resolveByHash} path as SPEND/MINT. These tests put the
 * real validator among a second (decoy) witness script so the old single-witness fallback fails.
 */
final class Regression_phase2_cert_reward_script_resolution {

  /**
   * A trivial V3 validator {@code (lam ctx [(lam k (con unit ())) (con integer k)])} — ignores its
   * context and succeeds: it ends in unit, as a V3 script must (X54); {@code k} only gives each
   * script its own hash.
   */
  private static WitnessSet.PlutusScript v3Script(int k) {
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

  private static byte[] rewardAccount(int header, byte[] hash28) {
    byte[] a = new byte[29];
    a[0] = (byte) header;
    System.arraycopy(hash28, 0, a, 1, 28);
    return a;
  }

  private static WitnessSet witnessWith(
      WitnessSet.PlutusScript validator,
      WitnessSet.PlutusScript decoy,
      WitnessSet.Redeemer.Tag tag) {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(validator, decoy), // two scripts → single-witness fallback cannot disambiguate
        List.of(),
        List.of(new WitnessSet.Redeemer(tag, 0, null, new byte[] {0x00}, 100_000_000, 100_000_000)));
  }

  private static boolean noScriptFound(Phase2Validator.Result r) {
    return r.errors().stream().anyMatch(e -> e.contains("no Plutus script found"));
  }

  @Test
  void resolvesRewardScriptByItsCredentialAmongMultipleScripts() {
    WitnessSet.PlutusScript validator = v3Script(0);
    WitnessSet.PlutusScript decoy = v3Script(1);
    // A withdrawal from a STAKE-SCRIPT reward account whose hash is the validator's.
    byte[] account = rewardAccount(0xF0, validator.scriptHash());
    Transaction tx =
        new Transaction(
            new byte[32],
            List.of(),
            List.of(),
            0,
            222, // total withdrawals
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
            MultiAsset.EMPTY,
            List.of(),
            0,
            -1,
            List.of(),
            List.of(new Transaction.Withdrawal(account, 222)));

    Phase2Validator.Result r =
        Phase2Validator.evaluateScripts(
            tx, witnessWith(validator, decoy, WitnessSet.Redeemer.Tag.REWARD), null, Map.of());

    assertFalse(noScriptFound(r), "the REWARD validator must resolve by its reward-account credential");
    assertTrue(r.valid(), "the resolved trivial validator succeeds");
  }

  @Test
  void resolvesCertScriptByItsCredentialAmongMultipleScripts() {
    WitnessSet.PlutusScript validator = v3Script(0);
    WitnessSet.PlutusScript decoy = v3Script(1);
    // A stake-deregistration cert controlled by a SCRIPT credential = the validator's hash.
    Credential scriptStake = new Credential(true, validator.scriptHash());
    Certificates certs =
        new Certificates(
            0, 0, false, 0, 0, List.of(new Cert.UnRegStaking(scriptStake, OptionalLong.empty())));
    Transaction tx =
        new Transaction(
            new byte[32],
            List.of(),
            List.of(),
            0,
            0,
            0,
            certs,
            Transaction.Collateral.NONE,
            List.of(),
            new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
            MultiAsset.EMPTY,
            List.of(),
            0,
            -1,
            List.of(),
            List.of());

    Phase2Validator.Result r =
        Phase2Validator.evaluateScripts(
            tx, witnessWith(validator, decoy, WitnessSet.Redeemer.Tag.CERT), null, Map.of());

    assertFalse(noScriptFound(r), "the CERT validator must resolve by the cert's script credential");
    assertTrue(r.valid(), "the resolved trivial validator succeeds");
  }

  @Test
  void resolvesVoteScriptByVoterCredentialAmongMultipleScripts() {
    WitnessSet.PlutusScript validator = v3Script(0);
    WitnessSet.PlutusScript decoy = v3Script(1);
    // A DRep-SCRIPT voter whose credential is the validator's hash.
    Governance.Voter voter =
        new Governance.Voter(Governance.Role.DREP_SCRIPT, validator.scriptHash());
    Governance.TxGovernance gov =
        new Governance.TxGovernance(
            List.of(),
            Map.of(
                voter,
                Map.of(new Governance.GovActionId(new byte[32], 0), Governance.Vote.YES)));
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
            MultiAsset.EMPTY,
            List.of(),
            0,
            -1,
            List.of(),
            List.of(),
            List.of(),
            true,
            gov);

    Phase2Validator.Result r =
        Phase2Validator.evaluateScripts(
            tx, witnessWith(validator, decoy, WitnessSet.Redeemer.Tag.VOTE), null, Map.of());

    assertFalse(noScriptFound(r), "the VOTE validator must resolve by the voter's script credential");
    assertTrue(r.valid(), "the resolved trivial validator succeeds");
  }
}
