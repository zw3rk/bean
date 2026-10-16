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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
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
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.node.BlockValidator;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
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
 * Z-W36GUARD — under {@link LeiosPrototype#W36}, a single-level transaction whose witness set
 * carries a guarding redeemer ({@code redeemer_tag = 6}) is kept as raw parts by the Conway decoder
 * ({@code !bt.decoded()}), claimed by the UTxO and σ folds ({@code W36.claimsRawParts == true}),
 * and deferred by phase-1 validation ({@code W36.judgesRawParts == false}).
 *
 * <p>{@link BlockValidator} and {@link com.zw3rk.bean.node.BlockHierarchyJudge} must still
 * fold its body into the block's sequential UTxO overlay, reward-account overlay, certificate/gov
 * state, and phase-2 working UTxO view so that later transactions in the same block (or leg) do not
 * suffer cascading false divergences.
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

  private static final long FOUR_ADA = 4_000_000L;
  private static final long TWO_ADA = 2_000_000L;
  private static final long ONE_ADA = 1_000_000L;
  private static final long OUT = 1_800_000L;
  private static final long FEE = 200_000L;
  private static final long MEM = 14_000_000L;
  private static final long STEPS = 10_000_000_000L;

  private static final TxLevelProjection W36 = DijkstraTxLevels.of(LeiosPrototype.W36);

  @BeforeEach
  void armW36() {
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W36);
    TxLevelProjection.arm(W36);
  }

  @AfterEach
  void restore() {
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
  }

  @Test
  void w36SingleLevelGuardedTxIsFoldedIntoSubsequentBlockValidationAndPhase2() {
    byte[] body1 = guardedRegisteringBody();
    byte[] wit1 = guardingWitness(body1);
    assertTrue(W36.claimsRawParts(body1, wit1), "W36 fold claims the single-level guarded tx");
    assertFalse(W36.judgesRawParts(body1, wit1), "W36 phase-1 does not judge the untyped guard");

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
  }

  @Test
  void w36ChainInvalidSingleLevelGuardedTxFoldsCollateralAndCollateralReturn() {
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
    long[] v3 =
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    Map<Integer, long[]> models = new HashMap<>();
    models.put(CostModels.PLUTUS_V3, v3);
    // keyDeposit is ONE_ADA (1_000_000), while tx1 registers KEY_CRED with TWO_ADA (2_000_000).
    // tx2 unregisters KEY_CRED claiming a TWO_ADA refund, which only passes if certState folded
    // tx1's certificate.
    return new ProtocolParams(
        0,
        0,
        ONE_ADA,
        0,
        16_384,
        0,
        Ratio.ZERO,
        150,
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
    fields.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address(), OUT)));
    fields.put(2, new CborWriter().writeUInt(FEE).toByteArray());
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
    fields.put(16, DijkstraSubTxWire.txOut(scriptAddress(V3_SUCCEEDS.scriptHash()), OUT));
    fields.put(17, new CborWriter().writeUInt(FEE).toByteArray());
    fields.put(18, DijkstraSubTxWire.inputSet(REF_WELLFORMED, 0));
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
    Map<Integer, byte[]> fields = new TreeMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(txId, index));
    fields.put(
        1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address(), OUT + TWO_ADA - FEE)));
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
            .writeUInt(TWO_ADA)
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
    return ConwayBlockBody.decodeNonSegregated(bytes, 12, W36);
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
    return view;
  }
}
