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
package com.zw3rk.bean.index.http;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.node.TxSubmitter;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * The Ogmios conformance gate (lode/plan/ogmios-conformance.md): bean's JSON-RPC responses are
 * validated against the vendored ogmios.dev v7.0 schema via {@link OgmiosSchema}. The methods that
 * are already conformant validate GREEN here; the known-broken ones live (red) in {@code
 * OgmiosConformanceRedTest} until their remediation task lands, then move here.
 */
final class OgmiosConformanceTest {

  private static final HexFormat HEX = HexFormat.of();
  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);

  /** An index holding one block (slot 100) with a single 1 ADA output to {@code addrA}. */
  private InMemoryIndex indexWithBlock() {
    InMemoryIndex index = new InMemoryIndex();
    index.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(0x10, List.of(), List.of(Fixtures.adaOut(addrA, 1_000_000L)))))));
    return index;
  }

  /** A minimal structurally-valid Conway tx `[{}, {}, true, null]`. */
  private static byte[] minimalTx() {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(new byte[] {(byte) 0xA0})
        .writeEncoded(new byte[] {(byte) 0xA0})
        .writeEncoded(new byte[] {(byte) 0xF5})
        .writeEncoded(new byte[] {(byte) 0xF6})
        .toByteArray();
  }

  @Test
  void queryNetworkTip_conformsToSchema() {
    OgmiosRpc rpc = new OgmiosRpc(indexWithBlock(), null, null);
    String r = rpc.handleRequest("{\"jsonrpc\":\"2.0\",\"method\":\"queryNetwork/tip\",\"id\":1}");
    OgmiosSchema.assertConforms("QueryNetworkTipResponse", r);
  }

  @Test
  void submitTransactionSuccess_conformsToSchema() {
    TxSubmitter accept = genTx -> Optional.empty();
    OgmiosRpc rpc = new OgmiosRpc(new InMemoryIndex(), null, accept);
    String body =
        "{\"jsonrpc\":\"2.0\",\"method\":\"submitTransaction\",\"params\":{\"transaction\":{\"cbor\":\""
            + HEX.formatHex(minimalTx())
            + "\"}},\"id\":7}";
    String r = rpc.handleRequest(body);
    OgmiosSchema.assertConforms("SubmitTransactionResponse", r);
  }

  @Test
  void queryLedgerStateUtxoByAddress_conformsToSchema() {
    OgmiosRpc rpc = new OgmiosRpc(indexWithBlock(), null, null);
    String body =
        "{\"jsonrpc\":\"2.0\",\"method\":\"queryLedgerState/utxo\",\"params\":{\"addresses\":[\""
            + CardanoAddress.toBech32(addrA)
            + "\"]},\"id\":2}";
    OgmiosSchema.assertConforms("QueryLedgerStateUtxoResponse", rpc.handleRequest(body));
  }

  // ── RED acceptance tests (lode/plan/ogmios-conformance.md) — each remediation task removes the
  // @Disabled, watches it go red, lands the fix, and leaves it green. ──────────────────────────

  @Test
  void governanceProposals_conformsToSchema() {
    OgmiosRpc rpc = new OgmiosRpc(new InMemoryIndex(), null, null);
    String r =
        rpc.handleRequest(
            "{\"jsonrpc\":\"2.0\",\"method\":\"queryLedgerState/governanceProposals\",\"id\":3}");
    OgmiosSchema.assertConforms("QueryLedgerStateGovernanceProposalsResponse", r);
  }

  @Test
  void submitTransactionReject_feeTooSmall_conformsToSchema() {
    // A real node rejection bean's codec models: FeeTooSmall → the typed Ogmios 3122 error.
    byte[] reason =
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.FeeTooSmall(200_000L, 150_000L));
    TxSubmitter reject = genTx -> Optional.of(reason);
    OgmiosRpc rpc = new OgmiosRpc(new InMemoryIndex(), null, reject);
    String body =
        "{\"jsonrpc\":\"2.0\",\"method\":\"submitTransaction\",\"params\":{\"transaction\":{\"cbor\":\""
            + HEX.formatHex(minimalTx())
            + "\"}},\"id\":8}";
    OgmiosSchema.assertConforms("SubmitTransactionResponse", rpc.handleRequest(body));
  }

  @Test
  void submitTransactionReject_badInputs_conformsToSchema() {
    // BadInputsUtxo → the typed Ogmios 3117 UnknownOutputReferences error.
    byte[] reason =
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.BadInputsUtxo(List.of(new Transaction.Input(new byte[32], 0))));
    TxSubmitter reject = genTx -> Optional.of(reason);
    OgmiosRpc rpc = new OgmiosRpc(new InMemoryIndex(), null, reject);
    String body =
        "{\"jsonrpc\":\"2.0\",\"method\":\"submitTransaction\",\"params\":{\"transaction\":{\"cbor\":\""
            + HEX.formatHex(minimalTx())
            + "\"}},\"id\":8}";
    OgmiosSchema.assertConforms("SubmitTransactionResponse", rpc.handleRequest(body));
  }

  /** Submit a tx the (fake) node rejects with {@code reason}; assert the response is conformant. */
  private void assertRejectConforms(byte[] reason) {
    OgmiosSchema.assertConforms("SubmitTransactionResponse", rejectResponse(reason));
  }

  private String rejectResponse(byte[] reason) {
    TxSubmitter reject = genTx -> Optional.of(reason);
    OgmiosRpc rpc = new OgmiosRpc(new InMemoryIndex(), null, reject);
    String body =
        "{\"jsonrpc\":\"2.0\",\"method\":\"submitTransaction\",\"params\":{\"transaction\":{\"cbor\":\""
            + HEX.formatHex(minimalTx())
            + "\"}},\"id\":8}";
    return rpc.handleRequest(body);
  }

  @Test
  void submitTransactionReject_emptyInputSet_conformsToSchema() {
    assertRejectConforms(HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.InputSetEmpty()));
  }

  @Test
  void submitTransactionReject_maxTxSize_conformsToSchema() {
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.MaxTxSize(20_000L, 16_384L)));
  }

  @Test
  void submitTransactionReject_invalidMetadata_conformsToSchema() {
    // A UTXOW-level failure (not under UtxoFailure) → the typed Ogmios 3108 InvalidMetadata.
    assertRejectConforms(HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.InvalidMetadata()));
  }

  @Test
  void submitTransactionReject_missingScripts_conformsToSchema() {
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.MissingScripts(List.of(hash(28, 0x11)))));
  }

  @Test
  void submitTransactionReject_failingNativeScripts_conformsToSchema() {
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.FailingNativeScripts(List.of(hash(28, 0x22), hash(28, 0x33)))));
  }

  @Test
  void submitTransactionReject_extraneousScripts_conformsToSchema() {
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.ExtraneousScripts(List.of(hash(28, 0x44)))));
  }

  @Test
  void submitTransactionReject_malformedScripts_conformsToSchema() {
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.MalformedScripts(List.of(hash(28, 0x55)))));
  }

  @Test
  void submitTransactionReject_missingMetadataHash_conformsToSchema() {
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.MissingMetadataHash(hash(32, 0x66))));
  }

  @Test
  void submitTransactionReject_missingMetadata_conformsToSchema() {
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.MissingMetadata(hash(32, 0x77))));
  }

  @Test
  void submitTransactionReject_missingSignatories_conformsToSchema() {
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.MissingSignatories(List.of(hash(28, 0x88)))));
  }

  @Test
  void submitTransactionReject_noCollateralInputs_conformsToSchema() {
    assertRejectConforms(HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.NoCollateralInputs()));
  }

  @Test
  void submitTransactionReject_invalidWitnesses_conformsToSchema() {
    // NonEmpty VKey (plain list, no set tag) → typed Ogmios 3100 InvalidSignatories (32-byte keys).
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.InvalidWitnesses(List.of(hash(32, 0x99), hash(32, 0xAA)))));
  }

  @Test
  void submitTransactionReject_outsideValidityInterval_conformsToSchema() {
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.OutsideValidityInterval(
                OptionalLong.of(100), OptionalLong.of(200), 150)));
  }

  @Test
  void submitTransactionReject_outsideValidityInterval_openBound_conformsToSchema() {
    // invalidBefore absent (StrictMaybe SNothing → CBOR []) — exercises the open-interval path.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.OutsideValidityInterval(
                OptionalLong.empty(), OptionalLong.of(200), 250)));
  }

  @Test
  void submitTransactionReject_conflictingMetadataHash_conformsToSchema() {
    // Mismatch RelEQ TxAuxDataHash (ToGroup, no swap) → 3107 {provided:{hash}, computed:{hash}}.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.ConflictingMetadataHash(hash(32, 0xBB), hash(32, 0xCC))));
  }

  @Test
  void submitTransactionReject_insufficientCollateral_conformsToSchema() {
    // DeltaCoin balance may be negative (Value<Delta>) → 3128.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.InsufficientCollateral(-500, 1_000_000)));
  }

  @Test
  void submitTransactionReject_incorrectTotalCollateral_conformsToSchema() {
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.IncorrectTotalCollateral(2_000_000, 1_500_000)));
  }

  @Test
  void submitTransactionReject_outsideForecast_conformsToSchema() {
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.OutsideForecast(999_999)));
  }

  @Test
  void submitTransactionReject_valueNotConserved_adaOnly_conformsToSchema() {
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.ValueNotConserved(
                5_000_000, MultiAsset.EMPTY, 4_000_000, MultiAsset.EMPTY)));
  }

  @Test
  void submitTransactionReject_valueNotConserved_multiAsset_conformsToSchema() {
    // Exercises the multi-asset MaryValue codec (policy → asset → quantity) round-trip + render.
    MultiAsset consumed =
        new MultiAsset(Map.of(new AssetId(hash(28, 0x01), hash(4, 0x54)), BigInteger.valueOf(10)));
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.ValueNotConserved(
                5_000_000, consumed, 4_000_000, MultiAsset.EMPTY)));
  }

  @Test
  void submitTransactionReject_nonAdaCollateral_conformsToSchema() {
    MultiAsset value =
        new MultiAsset(Map.of(new AssetId(hash(28, 0x02), hash(4, 0x55)), BigInteger.valueOf(7)));
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.NonAdaCollateral(2_000_000, value)));
  }

  @Test
  void neutralErrorValueProjectionPreservesTypedOgmiosJson() {
    AssetId asset = new AssetId(hash(28, 0x02), hash(4, 0x55));
    MultiAsset value = new MultiAsset(Map.of(asset, BigInteger.valueOf(7)));
    String mismatch =
        rejectResponse(
            HardForkApplyTxErrCodec.encode(
                new ConwayApplyTxErr.ValueNotConserved(
                    5_000_000, value, 4_000_000, MultiAsset.EMPTY)));
    String collateral =
        rejectResponse(
            HardForkApplyTxErrCodec.encode(
                new ConwayApplyTxErr.NonAdaCollateral(2_000_000, value)));

    String policy = HEX.formatHex(asset.policyId());
    String name = HEX.formatHex(asset.assetName());
    assertTrue(
        mismatch.contains(
            "\"valueConsumed\":{\"ada\":{\"lovelace\":5000000},\""
                + policy
                + "\":{\""
                + name
                + "\":7}}"),
        mismatch);
    assertTrue(
        mismatch.contains("\"valueProduced\":{\"ada\":{\"lovelace\":4000000}}"), mismatch);
    assertTrue(
        collateral.contains(
            "\"unsuitableCollateralValue\":{\"ada\":{\"lovelace\":2000000},\""
                + policy
                + "\":{\""
                + name
                + "\":7}}"),
        collateral);
  }

  @Test
  void submitTransactionReject_executionUnitsTooLarge_conformsToSchema() {
    // Mismatch ExUnits, swapped (ToGroup swapMismatch) → [14, max, provided]; each [memory, steps].
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.ExecutionUnitsTooLarge(
                14_000_000, 10_000_000_000L, 14_000_000, 10_000_000_000L)));
  }

  @Test
  void submitTransactionReject_wrongNetwork_conformsToSchema() {
    // Network + NonEmptySet Addr → 3124 with discriminatedType:address + Bech32 invalidEntities.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.WrongNetwork(1, List.of(addrA))));
  }

  @Test
  void submitTransactionReject_govProposalDepositMismatch_conformsToSchema() {
    // GOV sub-tree entry: ConwayGovFailure(3) → ProposalDepositIncorrect(4) → 3155.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.GovernanceProposalDepositMismatch(500_000, 1_000_000)));
  }

  @Test
  void submitTransactionReject_outputTooBig_conformsToSchema() {
    // OutputTooBigUTxO → 3120: each Babbage TxOut rendered to an Ogmios TransactionOutput.
    ConwayApplyTxErr.OutputTooBig.Output out =
        new ConwayApplyTxErr.OutputTooBig.Output(addrA, 5_000_000, MultiAsset.EMPTY);
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.OutputTooBig(List.of(out))));
  }

  @Test
  void submitTransactionReject_drepAlreadyRegistered_conformsToSchema() {
    // GOVCERT (CERTS→CERT→GOVCERT 0): a single DRep Credential → 3152.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.DRepAlreadyRegistered(
                new ConwayApplyTxErr.Cred(0, hash(28, 0x07)))));
  }

  @Test
  void submitTransactionReject_drepNotRegistered_conformsToSchema() {
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.DRepNotRegistered(new ConwayApplyTxErr.Cred(1, hash(28, 0x08)))));
  }

  @Test
  void submitTransactionReject_unknownCommitteeMember_conformsToSchema() {
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.UnknownCommitteeMember(
                new ConwayApplyTxErr.Cred(0, hash(28, 0x09)))));
  }

  @Test
  void submitTransactionReject_scriptsNotPaid_conformsToSchema() {
    // UTXO ScriptsNotPaidUTxO(13): UTxO map → 3129 {unsuitableCollateralInputs}.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.ScriptsNotPaidUtxo(
                List.of(
                    new ConwayApplyTxErr.CollateralEntry(
                        new Transaction.Input(hash(32, 0xC1), 0),
                        new ConwayApplyTxErr.OutputTooBig.Output(
                            addrA, 2_000_000, MultiAsset.EMPTY))))));
  }

  @Test
  void submitTransactionReject_scriptIntegrityHashMismatch_conformsToSchema() {
    // UTXOW PPViewHashesDontMatch(13): Mismatch StrictMaybe hash → 3113 (provided present, computed
    // null).
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.ScriptIntegrityHashMismatch(hash(32, 0x91), null)));
  }

  @Test
  void submitTransactionReject_missingCostModels_conformsToSchema() {
    // UTXOS CollectErrors→NoCostModel(2) → 3115 {missingCostModels:[Language]}.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.MissingCostModels(List.of(2, 0))));
  }

  @Test
  void submitTransactionReject_missingRedeemers_conformsToSchema() {
    // UTXOW MissingRedeemers(10): NonEmpty (PlutusPurpose AsItem=spend, ScriptHash) → 3109.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.MissingRedeemers(
                List.of(
                    new ConwayApplyTxErr.SpendRedeemer(
                        new Transaction.Input(hash(32, 0xD1), 1), hash(28, 0xD2))))));
  }

  @Test
  void submitTransactionReject_extraneousRedeemers_conformsToSchema() {
    // UTXOW ExtraRedeemers(15): NonEmpty PlutusPurpose AsIx → 3110 {extraneousRedeemers}.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.ExtraneousRedeemers(
                List.of(
                    new ConwayApplyTxErr.RedeemerPointer(0, 2),
                    new ConwayApplyTxErr.RedeemerPointer(4, 0)))));
  }

  @Test
  void submitTransactionReject_collateralAndBootstrapFailures_conformToSchema() {
    // UTXO TooManyCollateralInputs(18)→3131; OutputBootAddrAttrsTooBig(10)→3126.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.TooManyCollateralInputs(3, 5)));
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.BootstrapAddrAttrsTooBig(
                List.of(
                    new ConwayApplyTxErr.OutputTooBig.Output(
                        addrA, 1_000_000L, MultiAsset.EMPTY)))));
  }

  @Test
  void submitTransactionReject_datumAndVrfFailures_conformToSchema() {
    // UTXOW datum failures (11/12) → 3111/3112; POOL VRFKeyHashAlreadyRegistered(6) → 3170.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.MissingRequiredDatums(
                List.of(hash(32, 0x81)), List.of(hash(32, 0x82)))));
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.NotAllowedSupplementalDatums(
                List.of(hash(32, 0x83)), List.of(hash(32, 0x84)))));
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered(hash(28, 0x85), hash(32, 0x86))));
  }

  @Test
  void submitTransactionReject_treasuryValueMismatch_conformsToSchema() {
    // LEDGER ConwayTreasuryValueMismatch(5): swapped Mismatch Coin → 3158.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.TreasuryValueMismatch(50_000_000, 49_000_000)));
  }

  @Test
  void submitTransactionReject_proposalCantFollow_conformsToSchema() {
    // GOV ProposalCantFollow(10): StrictMaybe GovActionId + Mismatch ProtVer → 3162.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.ProposalCantFollow(
                new Transaction.Input(hash(32, 0xF1), 0), 11, 0, 10, 3)));
    // SNothing prev-action variant too.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.ProposalCantFollow(null, 11, 0, 10, 3)));
  }

  @Test
  void submitTransactionReject_invalidGuardrailsScriptHash_conformsToSchema() {
    // GOV InvalidGuardrailsScriptHash(11): two StrictMaybe ScriptHash → 3163 (provided set,
    // expected null).
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.InvalidGuardrailsScriptHash(hash(28, 0xF2), null)));
  }

  @Test
  void submitTransactionReject_invalidPrevGovActionId_conformsToSchema() {
    // GOV InvalidPrevGovActionId(8): ProposalProcedure → 3159 (anchor + govaction type).
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.InvalidPrevGovActionId(
                1, "https://example.com/a", hash(32, 0xE1))));
  }

  @Test
  void submitTransactionReject_noDataGovFailures_conformToSchema() {
    // No-data GOV codes: ZeroTreasuryWithdrawals(15)→3168,
    // DisallowedProposalDuringBootstrap(12)→3165.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.ZeroTreasuryWithdrawals()));
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.DisallowedProposalDuringBootstrap()));
  }

  @Test
  void submitTransactionReject_networkMismatchAccounts_conformsToSchema() {
    // GOV reward-account network mismatches (2/3) → 3124 discriminatedType:rewardAccount.
    byte[] acct = new byte[29]; // stake-key reward account (header 0xE0), testnet
    acct[0] = (byte) 0xE0;
    for (int i = 1; i < 29; i++) {
      acct[i] = (byte) 0x9A;
    }
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.ProposalNetworkMismatch(acct, 1)));
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.TreasuryWithdrawalNetworkMismatch(List.of(acct), 1)));
  }

  @Test
  void submitTransactionReject_delegateeDRepNotRegistered_conformsToSchema() {
    // DELEG DelegateeDRepNotRegistered(5): a DRep Credential → 3153.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.DelegateeDRepNotRegistered(
                new ConwayApplyTxErr.Cred(0, hash(28, 0x71)))));
  }

  @Test
  void submitTransactionReject_wrongNetworkPool_conformsToSchema() {
    // POOL WrongNetworkPOOL(4): network mismatch → 3124 discriminatedType:stakePoolCertificate.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.WrongNetworkPool(1, 0, hash(28, 0x72))));
  }

  @Test
  void submitTransactionReject_poolFailures_conformToSchema() {
    // POOL sub-tree (CERTS→CertFailure→PoolFailure): NotRegistered(0) → 3140, CostTooLow(3) → 3143.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.PoolNotRegistered(hash(28, 0x61))));
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.StakePoolCostTooLow(170_000_000, 340_000_000)));
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.StakePoolRetirementWrongEpoch(500, 600, 518)));
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.PoolMetadataHashTooBig(hash(28, 0x62), 512)));
  }

  @Test
  void submitTransactionReject_delegFailures_conformToSchema() {
    // DELEG sub-tree (CERTS→CertFailure→DelegFailure): the five direct-data variants.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.StakeKeyAlreadyRegistered(
                new ConwayApplyTxErr.Cred(0, hash(28, 0x51)))));
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.StakeKeyNotRegistered(
                new ConwayApplyTxErr.Cred(1, hash(28, 0x52)))));
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.StakeKeyNonZeroBalance(1_500_000)));
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.DelegateeStakePoolNotRegistered(hash(28, 0x53))));
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.DelegDepositMismatch(2_000_000, 2_500_000)));
  }

  @Test
  void submitTransactionReject_refScriptsTooLarge_conformsToSchema() {
    // LEDGER ConwayTxRefScriptsSizeTooBig(6): ToGroup Mismatch Int (both values) → 3166.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.RefScriptsSizeTooBig(300_000, 200_000)));
  }

  @Test
  void submitTransactionReject_votingOnExpiredActions_conformsToSchema() {
    // GOV VotingOnExpiredGovAction(9): NonEmpty (Voter, GovActionId) → 3160 {invalidVotes}.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.VotingOnExpiredActions(
                List.of(
                    new ConwayApplyTxErr.VoterVote(
                        new ConwayApplyTxErr.Voter(4, hash(28, 0x41)),
                        new Transaction.Input(hash(32, 0x42), 1))))));
  }

  @Test
  void submitTransactionReject_disallowedVoters_conformsToSchema() {
    // GOV DisallowedVoters(5): NonEmpty (Voter, GovActionId) → 3137 {unauthorizedVotes}.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.DisallowedVoters(
                List.of(
                    new ConwayApplyTxErr.VoterVote(
                        new ConwayApplyTxErr.Voter(2, hash(28, 0x31)),
                        new Transaction.Input(hash(32, 0x32), 0))))));
  }

  @Test
  void submitTransactionReject_votersDoNotExist_conformsToSchema() {
    // GOV VotersDoNotExist(14): NonEmpty Voter → 3167; covers committee/drep/pool roles.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.VotersDoNotExist(
                List.of(
                    new ConwayApplyTxErr.Voter(0, hash(28, 0x21)), // committee key
                    new ConwayApplyTxErr.Voter(3, hash(28, 0x22)), // drep script
                    new ConwayApplyTxErr.Voter(4, hash(28, 0x23)))))); // stake pool (no `from`)
  }

  @Test
  void submitTransactionReject_drepIncorrectDeposit_conformsToSchema() {
    // GOVCERT DRepIncorrectDeposit(2): ToGroup Mismatch Coin (both values) → 3151.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.DRepIncorrectDeposit(400_000, 500_000)));
  }

  @Test
  void submitTransactionReject_govActionsDoNotExist_conformsToSchema() {
    // GOV GovActionsDoNotExist(0): NonEmpty GovActionId → 3138 {unknownProposals}.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.GovActionsDoNotExist(
                List.of(new Transaction.Input(hash(32, 0x0B), 2)))));
  }

  @Test
  void submitTransactionReject_committeeHasResigned_conformsToSchema() {
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.CommitteeHasPreviouslyResigned(
                new ConwayApplyTxErr.Cred(1, hash(28, 0x0A)))));
  }

  @Test
  void submitTransactionReject_conflictingCommitteeUpdate_conformsToSchema() {
    // GOV ConflictingCommitteeUpdate(6): Set Credential → 3156 {conflictingMembers:[{id,from}]}.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.ConflictingCommitteeUpdate(
                List.of(
                    new ConwayApplyTxErr.Cred(0, hash(28, 0x01)),
                    new ConwayApplyTxErr.Cred(1, hash(28, 0x02))))));
  }

  @Test
  void submitTransactionReject_wdrlNotDelegatedToDRep_conformsToSchema() {
    // Direct LEDGER failure (ledgerTag 4): NonEmpty KeyHash → 3150 {marginalizedCredentials}.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.WithdrawalsNotDelegatedToDRep(List.of(hash(28, 0xDD)))));
  }

  @Test
  void submitTransactionReject_nonDisjointRefInputs_conformsToSchema() {
    // BabbageNonDisjointRefInputs (NonEmpty TxIn) → 3164 {conflictingReferences}.
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.BabbageNonDisjointRefInputs(
                List.of(new Transaction.Input(hash(32, 0xAB), 1)))));
  }

  @Test
  void submitTransactionReject_babbageOutputTooSmall_conformsToSchema() {
    // BabbageOutputTooSmallUTxO → 3125: {output, minimumRequiredValue}.
    ConwayApplyTxErr.OutputTooBig.Output out =
        new ConwayApplyTxErr.OutputTooBig.Output(addrA, 500_000, MultiAsset.EMPTY);
    assertRejectConforms(
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.BabbageOutputTooSmall(
                List.of(new ConwayApplyTxErr.BabbageOutputTooSmall.Entry(out, 1_000_000)))));
  }

  /** An {@code n}-byte hash filled with {@code fill} (a distinct, valid-length fixture hash). */
  private static byte[] hash(int n, int fill) {
    byte[] h = new byte[n];
    java.util.Arrays.fill(h, (byte) fill);
    return h;
  }

  @Test
  void queryLedgerStateUtxoByOutputReferences_conformsToSchema() {
    InMemoryIndex index = indexWithBlock();
    Match m = index.matchesByAddress(addrA).get(0); // the 1 ADA output
    OgmiosRpc rpc = new OgmiosRpc(index, null, null);
    String body =
        "{\"jsonrpc\":\"2.0\",\"method\":\"queryLedgerState/utxo\",\"params\":{\"outputReferences\":[{\"transaction\":{\"id\":\""
            + m.ref().txIdHex()
            + "\"},\"index\":"
            + m.ref().index()
            + "}]},\"id\":4}";
    OgmiosSchema.assertConforms("QueryLedgerStateUtxoResponse", rpc.handleRequest(body));
  }

  @Test
  void queryLedgerStateUtxoWholeSet_returnsExplicitError_notEmptyArray() {
    // H4: an unsupported whole-UTxO query must error, never silently return [] ("the UTxO is
    // empty").
    OgmiosRpc rpc = new OgmiosRpc(new InMemoryIndex(), null, null);
    String r =
        rpc.handleRequest("{\"jsonrpc\":\"2.0\",\"method\":\"queryLedgerState/utxo\",\"id\":9}");
    assertTrue(r.contains("\"error\"") && r.contains("-32601"), r);
    assertFalse(r.contains("\"result\":[]"), "must not masquerade as an empty UTxO: " + r);
  }
}
