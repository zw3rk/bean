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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.diagnostics.phase2.AuthoritativeCostModels;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.CertStateSource;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.node.BlockValidator;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Z-W36GUARD — under {@link LeiosPrototype#W42}, a single-level transaction whose witness set
 * carries a guarding redeemer ({@code redeemer_tag = 6}) is kept as raw parts by the Conway decoder
 * ({@code !bt.decoded()}), claimed and judged by the folds ({@code W42.claimsRawParts == true} and
 * {@code W42.judgesRawParts == true}), and applied like any other Dijkstra transaction: its body is
 * folded into the block's sequential UTxO overlay, reward-account overlay, certificate/gov state,
 * and phase-2 working UTxO view so that later transactions in the same block (or leg) do not suffer
 * cascading false divergences. A phase-1 refusal of it is a divergence like any other
 * (W4-C303-9/10): the retired W36 count-only arm is gone, and a projection that claims such a
 * transaction without judging it ({@link #claimedButNotJudged}) still has it judged.
 */
final class Regression_z_w36guard_folded_in_block_validator {

  /** {@code purposeIsWellformedNoDatum SPlutusV4}. */
  private static final WitnessSet.PlutusScript WELLFORMED =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4,
          HexFormat.of()
              .parseHex(
                  "5902700102009800aba3aba0aba1ab9cabd8488888c8a64dd6000c8a4006452003229375800d229001914800c8"
                      + "a4cc03d2004001914800c8a40064526602a9003000c8a4cc05d2006001911919499b8748002400a44004991949"
                      + "9b874800a401244004c99b874801a401244004c99b8748022401244004c99b874802a401244004c99b87480124"
                      + "01244004c99b8748032401244004994800c004d9900491000a4465266ebccdd2a4004660466ea4dd7181100c25"
                      + "eb824cdc4000a40013301f001375801732633021490103505436004994a132993300575a02d24a34a0c800d28d"
                      + "282002933004200130220029250a510dd6801198009000cc07e4012440029bab00a400ca51660024003301f900"
                      + "491000a6eac01900333200922001488c08e600240032001919baf30220020019bac00e40106640124400291499"
                      + "80190009810800c9284c08e600240032001919baf00393758003220024dd600920080452003280098019810800"
                      + "a50021111911801000991800800914800c88ca4c0180066600a00a005323302730080020013300500500218038"
                      + "0152f5c0cc005d4cdd7180ec80148800532980091bab00191ba600191949811000e002002c009300175b237500"
                      + "0329337109000000e00580080090014009375601a8008888c8c0040048a4006526008600d200322001488cc098"
                      + "cdd84801c88008600e0046600a00a00323300400400152f5bded8c040042232230020013230010012290019499"
                      + "baf3005004900191001246600800800324a2a501baa01200132633004491035054350049a930c8c004004888e4"
                      + "006445266e1d2000005994c00401e003003401c66e040152002801a464c6600c92010350543700498931"));

  /** {@code (lam x (con unit ()))} PlutusV3: succeeds whatever it is applied to. */
  private static final WitnessSet.PlutusScript V3_SUCCEEDS =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V3, HexFormat.of().parseHex("450101002499"));

  /** {@code alwaysFailsNoDatum SPlutusV4}. */
  private static final WitnessSet.PlutusScript FAILS =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4,
          HexFormat.of()
              .parseHex(
                  "584c0102009800aba1ab9cabd84888a64cc00920043758003223293370e90014800c880094a19900191000a45"
                      + "32601200328009805000a50024928d280375400499319801a49035054350049a931"));

  private static final byte[] SEED = DijkstraSubTxWire.filled(32, 0x5C);
  private static final byte[] KEY_HASH = Blake2b.hash224(Ed25519.derivePublicKey(SEED));
  private static final Credential KEY_CRED = Credential.keyHash(KEY_HASH);
  private static final long SLOT = 4_244L;

  private static final byte[] INPUT_B = DijkstraSubTxWire.filled(32, 0xBA);
  private static final byte[] INPUT_C = DijkstraSubTxWire.filled(32, 0xCA);
  private static final byte[] INPUT_D = DijkstraSubTxWire.filled(32, 0xDA);
  private static final byte[] REF_WELLFORMED = DijkstraSubTxWire.filled(32, 0xE4);
  private static final byte[] V3_SCRIPT_DATA_HASH =
      HexFormat.of().parseHex("b494624c84c3057325d6bc5627601c82be9b2ed92ce0db2ae62a94fecaa38c45");

  /**
   * The {@code script_data_hash} a guarded single-level body must declare now that the Dijkstra
   * hierarchy judge enforces L-SDH like the ordinary block path (Audit Wave A2/D3): the Blake2b-256
   * of the {@code redeemer(6, 0)} the guarding witness carries and the language views of the
   * frozen deployed models ({@link AuthoritativeCostModels#VAN_ROSSEM_V3}), for a guard that needs
   * no Plutus language ({@link #WELLFORMED}, {@link #FAILS}).
   */
  private static final byte[] GUARD_SCRIPT_DATA_HASH =
      HexFormat.of().parseHex("0b5c521fa93632b61add308c40783ab3fae0458b5887dd09847c667b8078b11f");

  /** As {@link #GUARD_SCRIPT_DATA_HASH}, for a guard that is the PlutusV3 {@link #V3_SUCCEEDS}. */
  private static final byte[] V3_GUARD_SCRIPT_DATA_HASH =
      HexFormat.of().parseHex("f379e23f4257dc6eb64f92be8a63daf83667411c041e16f1468eb627088c08b2");

  private static final long FOUR_ADA = 4_000_000L;
  private static final long TWO_ADA = 2_000_000L;
  private static final long ONE_ADA = 1_000_000L;
  private static final long OUT = 1_800_000L;
  private static final long FEE = 200_000L;
  private static final long MEM = 14_000_000L;
  private static final long STEPS = 10_000_000_000L;

  private static final TxLevelProjection W42 = DijkstraTxLevels.of(LeiosPrototype.W42);

  @BeforeEach
  void armW42() {
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W42);
    TxLevelProjection.arm(W42);
  }

  @AfterEach
  void restore() {
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
  }

  @Test
  void w42SingleLevelGuardedTxIsJudgedAndFoldedIntoSubsequentBlockValidationAndPhase2() {
    byte[] body1 = guardedRegisteringBody();
    byte[] wit1 = guardingWitness(body1);
    assertTrue(W42.claimsRawParts(body1, wit1), "W42 fold claims the single-level guarded tx");
    assertTrue(
        W42.judgesRawParts(body1, wit1),
        "W42 judges the single-level tag-6 guard instead of leaving it to a folded-only branch");

    byte[] tx1 = DijkstraSubTxWire.tx3(body1, wit1);
    byte[] tx1Id = Blake2b.hash256(body1);
    byte[] tx2 = spendWithdrawAndUnregister(tx1Id, 0);

    ConwayBlockBody block = block(List.of(tx1, tx2), List.of());
    assertFalse(block.transactions().get(0).decoded(), "tx1 is raw parts in ConwayBlockBody");
    assertTrue(block.transactions().get(1).decoded(), "tx2 is Conway-decoded");

    BlockValidator validator = validator();
    assertEquals(
        List.of(),
        validator.divergences(SLOT, block),
        "tx1 must fold UTxO, reward accounts, and certState for tx2");
    assertEquals(
        List.of(),
        validator.phase2Divergences(block),
        "tx1 must fold its output into the phase-2 working view for tx2");

    BlockValidator enforcing = validator();
    enforcing.setPhase2Enforce(true);
    assertDoesNotThrow(() -> enforcing.check(SLOT, block));

    // W4-C303-12: verify certState folded tx1's 2 ADA registration without pre-seeding KEY_CRED.
    // When CertState has no recorded deposit, an under-parameter refund (ONE_ADA <= keyDeposit)
    // is permitted by the one-sided fallback bound; because tx1 folded KEY_CRED -> TWO_ADA into
    // certState, claiming ONE_ADA on tx2 is rejected with RefundIncorrectDELEG.
    byte[] tx2UnderRefund = spendWithdrawAndUnregister(tx1Id, 0, ONE_ADA);
    ConwayBlockBody underRefundBlock = block(List.of(tx1, tx2UnderRefund), List.of());
    List<String> underRefundDiv = validator().divergences(SLOT, underRefundBlock);
    assertEquals(1, underRefundDiv.size(), "Under-refund on tx2 must diverge via recorded deposit");
    assertTrue(
        underRefundDiv
            .get(0)
            .contains("this credential's registration recorded (RefundIncorrectDELEG)"),
        "Expected recorded-deposit RefundIncorrectDELEG, got: " + underRefundDiv.get(0));
  }

  /**
   * W4-C303-11: under W42, a single-level guarded transaction referencing a PlutusV3 guard script
   * passes Phase-1 witness presence and folds its UTxO/account/certState effects for subsequent
   * transactions, and Phase-2 evaluates it (the W36 phase-2 gap is closed: upstream refuses V1-V3
   * script-hash guards in CollectErrors, which bean evaluates from W41 on).
   */
  @Test
  void w42SingleLevelPlutusV3GuardedTxIsJudgedAndFoldsItsEffects() {
    byte[] body1 = guardedRegisteringBody(V3_SUCCEEDS.scriptHash(), REF_V3_GUARD, INPUT_B, OUT);
    byte[] wit1 = guardingWitness(body1);
    byte[] tx1 = DijkstraSubTxWire.tx3(body1, wit1);
    byte[] tx1Id = Blake2b.hash256(body1);
    byte[] tx2 = spendWithdrawAndUnregister(tx1Id, 0);

    ConwayBlockBody block = block(List.of(tx1, tx2), List.of());

    BlockValidator validator = validatorWithConservedSetup();
    assertEquals(
        List.of(),
        validator.divergences(SLOT, block),
        "PlutusV3 guarded tx1 under W42 folds UTxO, reward accounts, and certState for tx2");
    // OWNER 2026-11-14 "assert upstream": a PlutusV1-V3 script context is refused when the
    // transaction's guards hold a script hash (cardano-ledger 9df9f98c
    // eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxInfo.hs:486-519,
    // guardDijkstraFeaturesForPlutusV1toV3: GuardScriptHashesNotSupported, context error 22), so
    // tx1 (marked is_valid) fails phase 2 and nothing else does. Before the fixture had a real
    // block budget this read "phase-2 clean", vacuously: a zero budget skipped evaluation.
    List<String> phase2 = validator.phase2Divergences(block);
    assertEquals(1, phase2.size(), "only tx1 diverges in phase 2: " + phase2);
    assertTrue(
        phase2.get(0).startsWith(HexFormat.of().formatHex(tx1Id))
            && phase2.get(0).contains("GuardScriptHashesNotSupported"),
        "tx1 is refused in phase 2 with GuardScriptHashesNotSupported: " + phase2);
  }

  @Test
  void w42ChainInvalidSingleLevelGuardedTxFoldsCollateralAndCollateralReturn() {
    byte[] body1 = guardedWithCollateralReturnBody();
    byte[] wit1 = guardingWitness(body1);
    byte[] tx1 = DijkstraSubTxWire.tx3(body1, wit1);
    byte[] tx1Id = Blake2b.hash256(body1);
    // tx1 has 1 regular output, so its collateral return is at index 1
    byte[] tx2 = spendOnly(tx1Id, 1);

    ConwayBlockBody block = block(List.of(tx1, tx2), List.of(0));

    BlockValidator validator = validator();
    assertEquals(
        List.of(),
        validator.divergences(SLOT, block),
        "chain-invalid tx1 must fold its collateral return into UTxO for tx2");
    assertEquals(
        List.of(),
        validator.phase2Divergences(block),
        "chain-invalid tx1 must fold its collateral return into phase-2 working view for tx2");
  }

  @Test
  void w42SingleLevelGuardedTxEnforcesPhase1Rules() {
    byte[] missingInputBody =
        guardedRegisteringBody(V3_SUCCEEDS.scriptHash(), REF_V3_GUARD, MISSING_INPUT, OUT);
    ConwayBlockBody missingInputBlock =
        block(
            List.of(DijkstraSubTxWire.tx3(missingInputBody, guardingWitness(missingInputBody))),
            List.of());

    // Default mode: the guard is judged, not merely folded, so the missing input diverges.
    List<String> countedDiv = validatorWithConservedSetup().divergences(SLOT, missingInputBlock);
    assertEquals(1, countedDiv.size(), "Missing input in judged tx must diverge");
    assertTrue(
        countedDiv.get(0).contains("input not found in UTxO"),
        "Expected BadInputsUTxO divergence, got: " + countedDiv.get(0));

    // The rules below bind by default (W4-C303-9/10: there is no opt-in switch any more).
    {
      // 0. Valid W42 guarded tx passes Phase-1 against CertState.EMPTY (including when
      //    cardano.bean.script-plan.enforce=true, W4-C303-14).
      byte[] validBody =
          guardedRegisteringBody(V3_SUCCEEDS.scriptHash(), REF_V3_GUARD, INPUT_B, OUT);
      ConwayBlockBody validBlock =
          block(List.of(DijkstraSubTxWire.tx3(validBody, guardingWitness(validBody))), List.of());
      assertEquals(
          List.of(),
          validatorWithConservedSetup().divergences(SLOT, validBlock),
          "Valid W42 guarded tx must pass Phase-1 under enforce mode");
      String prevPlan = System.getProperty("cardano.bean.script-plan.enforce");
      try {
        System.setProperty("cardano.bean.script-plan.enforce", "true");
        assertEquals(
            List.of(),
            validatorWithConservedSetup().divergences(SLOT, validBlock),
            "Tag-6 redeemer must not be rejected as extraneous when script-plan.enforce=true");
      } finally {
        if (prevPlan == null) {
          System.clearProperty("cardano.bean.script-plan.enforce");
        } else {
          System.setProperty("cardano.bean.script-plan.enforce", prevPlan);
        }
      }

      // 1. Missing spending input -> BadInputsUTxO
      List<String> missingInputDiv =
          validatorWithConservedSetup().divergences(SLOT, missingInputBlock);
      assertEquals(1, missingInputDiv.size(), "Missing input in W42 guarded tx must diverge");
      assertTrue(
          missingInputDiv.get(0).contains("input not found in UTxO"),
          "Expected BadInputsUTxO divergence, got: " + missingInputDiv.get(0));
      BlockValidator enforcing1 = validatorWithConservedSetup();
      ValidationException ex1 =
          assertThrows(ValidationException.class, () -> enforcing1.check(SLOT, missingInputBlock));
      assertTrue(ex1.getMessage().contains("input not found in UTxO"), ex1.getMessage());

      // 2. Missing VKey witness -> MissingVKeyWitnessesUTXOW
      byte[] noVkeyWit =
          new CborWriter()
              .writeMapHeader(1)
              .writeUInt(5)
              .writeEncoded(redeemer(6, 0))
              .toByteArray();
      ConwayBlockBody missingWitBlock =
          block(List.of(DijkstraSubTxWire.tx3(validBody, noVkeyWit)), List.of());
      List<String> missingWitDiv = validatorWithConservedSetup().divergences(SLOT, missingWitBlock);
      assertEquals(1, missingWitDiv.size(), "Missing VKey witness in W42 guarded tx must diverge");
      assertTrue(
          missingWitDiv.get(0).contains("missing required vkey witness"),
          "Expected missing vkey witness divergence, got: " + missingWitDiv.get(0));

      // 3. Value not conserved -> ValueNotConservedUTxO
      byte[] unconservedBody =
          guardedRegisteringBody(V3_SUCCEEDS.scriptHash(), REF_V3_GUARD, INPUT_B, OUT + ONE_ADA);
      ConwayBlockBody unconservedBlock =
          block(
              List.of(DijkstraSubTxWire.tx3(unconservedBody, guardingWitness(unconservedBody))),
              List.of());
      List<String> unconservedDiv =
          validatorWithConservedSetup().divergences(SLOT, unconservedBlock);
      assertEquals(1, unconservedDiv.size(), "Unconserved value in W42 guarded tx must diverge");
      assertTrue(
          unconservedDiv.get(0).contains("value not conserved"),
          "Expected ValueNotConservedUTxO divergence, got: " + unconservedDiv.get(0));

      // 4. Fee does not cover guard redeemer's ExUnits under non-zero execution-unit prices ->
      // FeeTooSmallUTxO
      List<String> feeDiv = validatorWithConservedSetup(Ratio.ONE).divergences(SLOT, validBlock);
      assertEquals(
          1,
          feeDiv.size(),
          "Fee below minFee including guard ExUnits in W42 guarded tx must diverge");
      assertTrue(
          feeDiv.get(0).contains("below min-fee"),
          "Expected FeeTooSmallUTxO divergence from guard ExUnits, got: " + feeDiv.get(0));
    }
  }

  // ---- W4-C303-9/10: claimed by the folds, so judged -------------------------------------------

  /**
   * (−) W4-C303-9/10: a projection that claims the guarded transaction for the folds but does not
   * judge it (the retired W36 split) used to send it through a count-only phase 1 — the refusal was
   * logged and counted, the block never refused, the transaction applied. Upstream BBODY runs
   * LEDGERS over every transaction it applies (cardano-ledger {@code 9df9f98c} {@code
   * Dijkstra/Rules/Bbody.hs:382-389}), so the refusal now diverges and an enforcing validator
   * refuses the block.
   */
  @Test
  void aTransactionTheFoldsClaimButTheProjectionDoesNotJudgeIsStillJudged() {
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(claimedButNotJudged());
    byte[] body =
        guardedRegisteringBody(V3_SUCCEEDS.scriptHash(), REF_V3_GUARD, MISSING_INPUT, OUT);
    ConwayBlockBody missingInput =
        block(List.of(DijkstraSubTxWire.tx3(body, guardingWitness(body))), List.of());
    assertFalse(missingInput.transactions().get(0).decoded(), "kept as raw parts");

    List<String> div = validatorWithConservedSetup().divergences(SLOT, missingInput);
    assertEquals(1, div.size(), "the claimed transaction's phase-1 refusal diverges: " + div);
    assertTrue(div.get(0).contains("input not found in UTxO"), div.get(0));
    BlockValidator enforcing = validatorWithConservedSetup();
    ValidationException refused =
        assertThrows(ValidationException.class, () -> enforcing.check(SLOT, missingInput));
    assertTrue(refused.getMessage().contains("input not found in UTxO"), refused.getMessage());
  }

  /**
   * (+) The same split projection: a valid claimed transaction is judged, accepted and applied, so
   * the next transaction of the block spends its output and unregisters the credential it
   * registered.
   */
  @Test
  void aValidTransactionTheFoldsClaimIsJudgedAndAppliedForTheNextTransaction() {
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(claimedButNotJudged());
    byte[] body1 = guardedRegisteringBody();
    byte[] tx1 = DijkstraSubTxWire.tx3(body1, guardingWitness(body1));
    byte[] tx2 = spendWithdrawAndUnregister(Blake2b.hash256(body1), 0);
    ConwayBlockBody block = block(List.of(tx1, tx2), List.of());

    assertEquals(List.of(), validator().divergences(SLOT, block));
    assertDoesNotThrow(() -> validator().check(SLOT, block));
  }

  /**
   * The retired W36 split: exactly {@link #W42} except that phase 1 judges only what folds as
   * levels, so the single-level guarded transaction is claimed by the folds and not judged.
   */
  private static TxLevelProjection claimedButNotJudged() {
    return new TxLevelProjection() {
      @Override
      public boolean isHierarchy(byte[] rawBody) {
        return W42.isHierarchy(rawBody);
      }

      @Override
      public List<TxLevelProjection.TxLevel> levelsOf(byte[] rawBody) {
        return W42.levelsOf(rawBody);
      }

      @Override
      public boolean foldsAsLevels(byte[] rawBody) {
        return W42.foldsAsLevels(rawBody);
      }

      @Override
      public boolean judgesRawParts(byte[] rawBody, byte[] rawWitnessSet) {
        return W42.foldsAsLevels(rawBody);
      }

      @Override
      public boolean claimsRawParts(byte[] rawBody, byte[] rawWitnessSet) {
        return W42.claimsRawParts(rawBody, rawWitnessSet);
      }

      @Override
      public List<WitnessSet.Redeemer> subTransactionRedeemers(byte[] rawBody) {
        return W42.subTransactionRedeemers(rawBody);
      }

      @Override
      public void requireEraDecodes(
          byte[] rawBody, byte[] rawWitnessSet, RuntimeException conwayRefusal) {
        W42.requireEraDecodes(rawBody, rawWitnessSet, conwayRefusal);
      }

      @Override
      public com.zw3rk.bean.ledger.conway.TxAdmissionSeam admissionSeam() {
        return W42.admissionSeam();
      }
    };
  }

  // ---- fixtures -------------------------------------------------------------------------------

  private static BlockValidator validator() {
    BlockValidator validator = new BlockValidator(seededView(), pparams(), -1, true);
    validator.setEnactedProtocolMajor(() -> 12);
    validator.setSlotTime(SlotTime.of(1_782_864_000_000L, 0));
    validator.setRewardAccounts(
        new RewardAccountView() {
          @Override
          public Accounts lookup(java.util.Collection<Credential> credentials) {
            return new Accounts(new LinkedHashSet<>(credentials), Map.of(), 1L);
          }

          @Override
          public long accountsVersion() {
            return 1L;
          }
        });
    validator.setValidationCertStateSource(CertStateSource.fixed(CertState.EMPTY));
    validator.requireValidationCertState();
    return validator;
  }

  private static ProtocolParams pparams() {
    // The fixtures declare script-data hashes computed under the deployed W42 (plutus 1.71)
    // models: use the frozen deployed vectors, not a live-template flatten (whose 1.73 values and
    // batch-7 leaves do not match the declared hashes).
    long[] v3 = AuthoritativeCostModels.VAN_ROSSEM_V3.clone();
    Map<Integer, long[]> models = new HashMap<>();
    models.put(CostModels.PLUTUS_V3, v3);
    // No V4 param-order resource exists: V4 shares the variant-E V3 vector (j4 pattern).
    models.put(CostModels.PLUTUS_V4, v3.clone());
    return new ProtocolParams(
        0,
        0,
        TWO_ADA,
        0,
        16_384,
        0,
        Ratio.ZERO,
        100,
        5_000,
        3,
        MEM,
        STEPS,
        0,
        new CostModels(models));
  }

  /**
   * Single-level guarded body: spends {@code INPUT_B} (4 ADA), creates output 0 (1.8 ADA locked by
   * {@link #V3_SUCCEEDS}), pays 0.2 ADA fee, registers {@link #KEY_CRED} with a 2 ADA deposit
   * (Conway {@code reg_cert} tag 7), and names {@link #WELLFORMED} in {@code guards} (key 14).
   */
  private static byte[] guardedRegisteringBody() {
    Map<Integer, byte[]> fields = new TreeMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(INPUT_B, 0));
    fields.put(
        1,
        DijkstraSubTxWire.outputs(
            DijkstraSubTxWire.txOut(scriptAddress(V3_SUCCEEDS.scriptHash()), OUT)));
    fields.put(2, new CborWriter().writeUInt(FEE).toByteArray());
    fields.put(
        4,
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(3)
            .writeUInt(7)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(KEY_HASH)
            .writeUInt(TWO_ADA)
            .toByteArray());
    fields.put(11, new CborWriter().writeBytes(GUARD_SCRIPT_DATA_HASH).toByteArray());
    fields.put(13, DijkstraSubTxWire.inputSet(INPUT_C, 0));
    fields.put(
        14,
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeBytes(WELLFORMED.scriptHash())
            .toByteArray());
    fields.put(18, DijkstraSubTxWire.inputSet(REF_WELLFORMED, 0));
    return DijkstraSubTxWire.body(fields);
  }

  /**
   * Single-level guarded body with collateral return at output index 1 (locked by {@link
   * #V3_SUCCEEDS}).
   */
  private static byte[] guardedWithCollateralReturnBody() {
    Map<Integer, byte[]> fields = new TreeMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(INPUT_B, 0));
    fields.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address(), FOUR_ADA - FEE)));
    fields.put(2, new CborWriter().writeUInt(FEE).toByteArray());
    fields.put(11, new CborWriter().writeBytes(GUARD_SCRIPT_DATA_HASH).toByteArray());
    fields.put(13, DijkstraSubTxWire.inputSet(INPUT_C, 0));
    fields.put(
        14,
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeBytes(FAILS.scriptHash())
            .toByteArray());
    fields.put(16, DijkstraSubTxWire.txOut(scriptAddress(V3_SUCCEEDS.scriptHash()), OUT));
    fields.put(17, new CborWriter().writeUInt(FEE).toByteArray());
    fields.put(18, DijkstraSubTxWire.inputSet(REF_FAILS, 0));
    return DijkstraSubTxWire.body(fields);
  }

  private static byte[] guardingWitness(byte[] body) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeEncoded(vkeyWitnesses(Blake2b.hash256(body)))
        .writeUInt(5)
        .writeEncoded(redeemer(6, 0))
        .toByteArray();
  }

  /**
   * Conway-decodable transaction spending {@code txId#index} (1.8 ADA locked by {@link
   * #V3_SUCCEEDS}), withdrawing 0 lovelace from {@link #KEY_CRED}, and unregistering {@link
   * #KEY_CRED} with a 2 ADA refund (Conway {@code unreg_cert} tag 8).
   */
  private static byte[] spendWithdrawAndUnregister(byte[] txId, int index) {
    return spendWithdrawAndUnregister(txId, index, TWO_ADA);
  }

  private static byte[] spendWithdrawAndUnregister(byte[] txId, int index, long refundCoin) {
    Map<Integer, byte[]> fields = new TreeMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(txId, index));
    fields.put(
        1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address(), OUT + refundCoin - FEE)));
    fields.put(2, new CborWriter().writeUInt(FEE).toByteArray());
    fields.put(
        4,
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(3)
            .writeUInt(8)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(KEY_HASH)
            .writeUInt(refundCoin)
            .toByteArray());
    fields.put(
        5,
        new CborWriter().writeMapHeader(1).writeBytes(rewardAddress()).writeUInt(0).toByteArray());
    fields.put(11, new CborWriter().writeBytes(V3_SCRIPT_DATA_HASH).toByteArray());
    fields.put(13, DijkstraSubTxWire.inputSet(INPUT_D, 0));
    byte[] body = DijkstraSubTxWire.body(fields);
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeEncoded(vkeyWitnesses(Blake2b.hash256(body)))
            .writeUInt(5)
            .writeEncoded(redeemer(0, 0))
            .writeUInt(7)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeBytes(V3_SUCCEEDS.cbor())
            .toByteArray();
    return DijkstraSubTxWire.tx3(body, witnesses);
  }

  private static byte[] spendOnly(byte[] txId, int index) {
    Map<Integer, byte[]> fields = new TreeMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(txId, index));
    fields.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address(), OUT - FEE)));
    fields.put(2, new CborWriter().writeUInt(FEE).toByteArray());
    fields.put(11, new CborWriter().writeBytes(V3_SCRIPT_DATA_HASH).toByteArray());
    fields.put(13, DijkstraSubTxWire.inputSet(INPUT_D, 0));
    byte[] body = DijkstraSubTxWire.body(fields);
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeEncoded(vkeyWitnesses(Blake2b.hash256(body)))
            .writeUInt(5)
            .writeEncoded(redeemer(0, 0))
            .writeUInt(7)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeBytes(V3_SUCCEEDS.cbor())
            .toByteArray();
    return DijkstraSubTxWire.tx3(body, witnesses);
  }

  private static byte[] vkeyWitnesses(byte[] bodyId) {
    return new CborWriter()
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(Ed25519.derivePublicKey(SEED))
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  private static byte[] redeemer(int tag, int index) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeArrayHeader(2)
        .writeUInt(tag)
        .writeUInt(index)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(MEM)
        .writeUInt(STEPS)
        .toByteArray();
  }

  private static ConwayBlockBody block(List<byte[]> transactions, List<Integer> invalid) {
    CborWriter txs = new CborWriter().writeArrayHeader(transactions.size());
    for (byte[] tx : transactions) {
      txs.writeEncoded(tx);
    }
    CborWriter w = new CborWriter().writeArrayHeader(4);
    if (invalid.isEmpty()) {
      w.writeNull();
    } else {
      w.writeArrayHeader(invalid.size());
      for (int index : invalid) {
        w.writeUInt(index);
      }
    }
    byte[] bytes = w.writeEncoded(txs.toByteArray()).writeNull().writeNull().toByteArray();
    return ConwayBlockBody.decodeNonSegregated(bytes, 12, W42);
  }

  private static byte[] address() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(KEY_HASH, 0, addr, 1, 28);
    return addr;
  }

  private static byte[] scriptAddress(byte[] scriptHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x70;
    System.arraycopy(scriptHash, 0, addr, 1, 28);
    return addr;
  }

  private static byte[] rewardAddress() {
    byte[] addr = new byte[29];
    addr[0] = (byte) 0xE0;
    System.arraycopy(KEY_HASH, 0, addr, 1, 28);
    return addr;
  }

  private static Map<Transaction.Input, UtxoEntry> seededView() {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    view.put(
        new Transaction.Input(INPUT_B, 0),
        ConwayTx.decodeTxOutEntry(DijkstraSubTxWire.txOut(address(), FOUR_ADA)));
    view.put(
        new Transaction.Input(INPUT_C, 0),
        ConwayTx.decodeTxOutEntry(DijkstraSubTxWire.txOut(address(), TWO_ADA)));
    view.put(
        new Transaction.Input(INPUT_D, 0),
        ConwayTx.decodeTxOutEntry(DijkstraSubTxWire.txOut(address(), TWO_ADA)));
    view.put(
        new Transaction.Input(REF_WELLFORMED, 0),
        new UtxoEntry(TWO_ADA, KEY_CRED, MultiAsset.EMPTY, WELLFORMED));
    view.put(
        new Transaction.Input(REF_FAILS, 0),
        new UtxoEntry(TWO_ADA, KEY_CRED, MultiAsset.EMPTY, FAILS));
    return view;
  }

  private static final byte[] REF_FAILS = DijkstraSubTxWire.filled(32, 0xE6);

  private static final byte[] REF_V3_GUARD = DijkstraSubTxWire.filled(32, 0xE5);
  private static final byte[] MISSING_INPUT = DijkstraSubTxWire.filled(32, 0xFA);

  private static BlockValidator validatorWithConservedSetup() {
    return validatorWithConservedSetup(Ratio.ZERO);
  }

  private static BlockValidator validatorWithConservedSetup(Ratio exUnitPrice) {
    BlockValidator validator =
        new BlockValidator(seededViewWithV3Guard(), conservedParams(exUnitPrice), -1, true);
    validator.setEnactedProtocolMajor(() -> 12);
    validator.setSlotTime(SlotTime.of(1_782_864_000_000L, 0));
    validator.setRewardAccounts(
        new RewardAccountView() {
          @Override
          public Accounts lookup(java.util.Collection<Credential> credentials) {
            return new Accounts(new LinkedHashSet<>(credentials), Map.of(), 1L);
          }

          @Override
          public long accountsVersion() {
            return 1L;
          }
        });
    validator.setValidationCertStateSource(CertStateSource.fixed(CertState.EMPTY));
    validator.requireValidationCertState();
    return validator;
  }

  private static ProtocolParams conservedParams(Ratio exUnitPrice) {
    // Frozen deployed models, as in pparams() above: the conserved-fee fixtures predate 1.73.
    long[] v3 = AuthoritativeCostModels.VAN_ROSSEM_V3.clone();
    Map<Integer, long[]> models = new HashMap<>();
    models.put(CostModels.PLUTUS_V3, v3);
    return new ProtocolParams(
        0,
        0,
        TWO_ADA,
        0,
        16_384,
        0,
        Ratio.ZERO,
        100,
        5_000,
        3,
        MEM,
        STEPS,
        0,
        new CostModels(models),
        exUnitPrice,
        exUnitPrice,
        0,
        // OWNER 2026-11-14 ("assert upstream"): a real block budget (preview's Alonzo-era 50M mem /
        // 40G steps). The zeros were an unset value, a zero budget (PLT-1) that made phase 2 skip
        // evaluation, so this class's V3-guard "phase-2 clean" assertion passed vacuously.
        50_000_000L,
        40_000_000_000L);
  }

  private static Map<Transaction.Input, UtxoEntry> seededViewWithV3Guard() {
    Map<Transaction.Input, UtxoEntry> view = seededView();
    view.put(
        new Transaction.Input(REF_V3_GUARD, 0),
        new UtxoEntry(TWO_ADA, KEY_CRED, MultiAsset.EMPTY, V3_SUCCEEDS));
    return view;
  }

  private static byte[] guardedRegisteringBody(
      byte[] guardScriptHash, byte[] refInputTxId, byte[] spendInputTxId, long outputCoin) {
    Map<Integer, byte[]> fields = new TreeMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(spendInputTxId, 0));
    fields.put(
        1,
        DijkstraSubTxWire.outputs(
            DijkstraSubTxWire.txOut(scriptAddress(V3_SUCCEEDS.scriptHash()), outputCoin)));
    fields.put(2, new CborWriter().writeUInt(FEE).toByteArray());
    fields.put(
        4,
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(3)
            .writeUInt(7)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(KEY_HASH)
            .writeUInt(TWO_ADA)
            .toByteArray());
    fields.put(
        11,
        new CborWriter()
            .writeBytes(
                java.util.Arrays.equals(guardScriptHash, V3_SUCCEEDS.scriptHash())
                    ? V3_GUARD_SCRIPT_DATA_HASH
                    : GUARD_SCRIPT_DATA_HASH)
            .toByteArray());
    fields.put(13, DijkstraSubTxWire.inputSet(INPUT_C, 0));
    fields.put(
        14,
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeBytes(guardScriptHash)
            .toByteArray());
    fields.put(18, DijkstraSubTxWire.inputSet(refInputTxId, 0));
    return DijkstraSubTxWire.body(fields);
  }
}
