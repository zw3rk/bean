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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/** Decoding Conway transaction bodies and witness sets from synthetic CBOR. */
final class ConwayTxTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A tx_body map {0: set[input], 1: [output], 2: fee} with a post-alonzo output. */
  private static byte[] txBody(byte[] inputTxId, long index, byte[] address, long coin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0) // inputs
        .writeTag(258) // set
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(index)
        .writeUInt(1) // outputs
        .writeArrayHeader(1)
        .writeMapHeader(2) // post-alonzo output {0: addr, 1: value}
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2) // fee
        .writeUInt(fee)
        .toByteArray();
  }

  @Test
  void decodesAStandaloneTransactionPreservingRawParts() {
    // transaction = [transaction_body, transaction_witness_set, bool valid, auxiliary_data/null]
    byte[] rawBody = txBody(filled(32, 0xAB), 0, com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), 1_000_000, 170_000);
    byte[] rawWits = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] tx =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(rawBody)
            .writeEncoded(rawWits)
            .writeBool(true)
            .writeNull()
            .toByteArray();

    ConwayTx.DecodedTransaction d = ConwayTx.decodeTransaction(tx);
    assertArrayEquals(rawBody, d.rawBody(), "raw body preserved verbatim (for byte-exact forging)");
    assertArrayEquals(rawWits, d.rawWitnessSet(), "raw witness set preserved verbatim");
    assertNull(d.rawAuxiliaryData(), "no auxiliary data");
    assertTrue(d.valid());
    assertEquals(170_000, d.body().fee(), "the decoded body drives validation");
  }

  @Test
  void decodesDijkstraThreeElementTransaction() {
    // The Dijkstra era drops the top-level is_valid bool: a Dijkstra transaction is the 3-element
    // [transaction_body, transaction_witness_set, auxiliary_data/null] (vs Conway's 4-element
    // [..., bool valid, auxiliary_data/null]). This is a real tx built by cardano-cli 11.0.0.0
    // (leios-prototype, magic-164), top byte 0x83. bean used to read the trailing aux null (0xf6)
    // where it expected the is_valid bool -> "expected boolean but found 0xf6"; it must decode the
    // 3-element form, defaulting valid=true (a Dijkstra standalone tx is always phase-1 valid).
    byte[] tx =
        java.util.HexFormat.of()
            .parseHex(
                "83a300d901028182582001c5d93d0d819cc846211e0503e562014ae8458be55c07a78145e7da6d416a8d00018282581d60835d206be661f51cb7c108b054b7a5b7726c97ef65e7672eb5f0f46c1a3b9aca0082581d601faeec190a498f3f9fe91511c9e76b12c07d7d4f25184d53630439791b00000002186978e0021a0007a120a100d90102818258200d709d9e78c2b40d6be3c21247098e1bb99dbb5238b70981b8aaaa9a0edc33105840fb57b9a852d00b9d94908873d11e13fde98441784698fadf9004ddc5cd6f9bcf7fd99e0aa2302152639e591d2ed5855ea7ba9244efea940c058dcd720189d10ef6");
    ConwayTx.DecodedTransaction d = ConwayTx.decodeTransaction(tx);
    assertTrue(d.valid(), "Dijkstra tx has no top-level is_valid -> defaults to valid");
    assertNull(d.rawAuxiliaryData(), "auxiliary_data is null (0xf6)");
    assertEquals(500_000, d.body().fee(), "fee decoded from the 3-element Dijkstra tx");
  }

  @Test
  void decodesBodyFieldsAndTxId() {
    byte[] inputTxId = filled(32, 0xAB);
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    byte[] body = txBody(inputTxId, 7, address, 1_000_000, 170_000);
    byte[] segment = new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray();

    List<Transaction> txs = ConwayTx.decodeBodies(segment);
    assertEquals(1, txs.size());
    Transaction tx = txs.get(0);

    // tx id = Blake2b-256 of the exact body bytes.
    assertArrayEquals(Blake2b.hash256(body), tx.txId());

    assertEquals(1, tx.inputs().size());
    assertArrayEquals(inputTxId, tx.inputs().get(0).txId());
    assertEquals(7, tx.inputs().get(0).index());

    assertEquals(1, tx.outputs().size());
    assertArrayEquals(address, tx.outputs().get(0).address());
    assertEquals(1_000_000, tx.outputs().get(0).value().coin());
    assertFalse(tx.outputs().get(0).value().hasMultiAsset());
    assertTrue(tx.outputs().get(0).serializedSize() > 0, "output records its serialized CBOR size");

    assertEquals(170_000, tx.fee());
  }

  @Test
  void decodesReferenceInputsNetworkIdAndTreasuryValue() {
    byte[] spentTxId = filled(32, 0xAB);
    byte[] refTxId = filled(32, 0xCD);
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    // tx_body { 0: inputs, 1: outputs, 2: fee, 15: network_id, 18: reference_inputs,
    //           21: current_treasury_value } — keys 15/18/21 were silently dropped before M-3.
    byte[] body =
        new CborWriter()
            .writeMapHeader(6)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(spentTxId)
            .writeUInt(3)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeUInt(170_000)
            .writeUInt(15)
            .writeUInt(0) // network_id = testnet
            .writeUInt(18)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(refTxId)
            .writeUInt(7)
            .writeUInt(21)
            .writeUInt(42_000_000) // current_treasury_value
            .toByteArray();
    byte[] segment = new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray();

    Transaction tx = ConwayTx.decodeBodies(segment).get(0);
    assertEquals(0, tx.networkId());
    assertEquals(42_000_000, tx.currentTreasuryValue());
    assertEquals(1, tx.referenceInputs().size());
    assertArrayEquals(refTxId, tx.referenceInputs().get(0).txId());
    assertEquals(7, tx.referenceInputs().get(0).index());
    // a reference input is read, not spent: it must not appear among the spending inputs
    assertEquals(1, tx.inputs().size());
    assertArrayEquals(spentTxId, tx.inputs().get(0).txId());
  }

  @Test
  void rejectsDuplicateTransactionInputs() {
    // Conway (decoder v9+) decodes the input set with decodeSetEnforceNoDuplicates: a set carrying
    // the same transaction input twice FAILS to decode, so cardano-node rejects such a transaction
    // outright. Bean must mirror this or it would admit (and diffuse) a tx the network rejects at
    // deserialization — an accept-divergence and a network-split lever (TX-14, audit 2026-06-13).
    byte[] dupTxId = filled(32, 0xAB);
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs: the SAME (txId, index) twice
            .writeTag(258)
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeBytes(dupTxId)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeBytes(dupTxId)
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2) // fee
            .writeUInt(170_000)
            .toByteArray();
    assertThrows(IllegalStateException.class, () -> ConwayTx.decodeBody(body));
  }

  @Test
  void acceptsSameTxIdDifferentIndexInputs() {
    // Two outputs of the SAME transaction (same tx_id, different index) are DISTINCT set elements;
    // they must decode, not be mistaken for duplicates by the TX-14 no-duplicate enforcement.
    byte[] txId = filled(32, 0xAB);
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(2)
            .writeArrayHeader(2)
            .writeBytes(txId)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeBytes(txId)
            .writeUInt(1)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(170_000)
            .toByteArray();
    Transaction tx = ConwayTx.decodeBody(body);
    assertEquals(2, tx.inputs().size());
  }

  @Test
  void capturesScriptCertificateCredentialAndGovernanceFlag() {
    // TX-9/TX-10: a script-credential certificate's hash is captured into requiredScriptWitnesses,
    // and the presence of voting_procedures (key 19) sets hasGovernanceActions for the extraneous
    // check's guard. Body { 0: inputs, 1: outputs, 2: fee, 4: [ stake_dereg [1, [1, scriptHash]] ],
    // 19: {} }.
    byte[] certScript = filled(28, 0x55);
    byte[] body =
        new CborWriter()
            .writeMapHeader(5)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(170_000) // fee
            .writeUInt(4) // certificates
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(1) // stake_deregistration
            .writeArrayHeader(2)
            .writeUInt(1) // credential type 1 = script
            .writeBytes(certScript)
            .writeUInt(19) // voting_procedures (governance)
            .writeMapHeader(0)
            .toByteArray();
    Transaction tx = ConwayTx.decodeBody(body);
    assertEquals(1, tx.requiredScriptWitnesses().size(), "script cert credential captured");
    assertArrayEquals(certScript, tx.requiredScriptWitnesses().get(0));
    assertTrue(tx.hasGovernanceActions(), "voting_procedures sets the governance flag");
  }

  @Test
  void capturesGovernanceVoterAndProposalScriptNeeds() {
    // TX-9/TX-10 voting+proposing: a DRep script voter (voter type 3) and a parameter_change
    // guardrail policy (gov_action 0, trailing policy_hash) are captured as scripts needed.
    byte[] drepScript = filled(28, 0x71);
    byte[] guardrail = filled(28, 0x72);
    byte[] body =
        new CborWriter()
            .writeMapHeader(5)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(170_000) // fee
            .writeUInt(19) // voting_procedures = { [3, drepScript] => {} }
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(3)
            .writeBytes(drepScript)
            .writeMapHeader(0)
            .writeUInt(
                20) // proposal_procedures = [ [deposit, reward_account, gov_action, anchor] ]
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(1_000_000) // deposit
            .writeBytes(filled(29, 0xE0)) // reward_account
            .writeArrayHeader(4) // parameter_change = [0, gov_action_id/nil, pparam_update, policy]
            .writeUInt(0)
            .writeNull()
            .writeMapHeader(0)
            .writeBytes(guardrail)
            .writeNull() // anchor
            .toByteArray();
    Transaction tx = ConwayTx.decodeBody(body);
    assertTrue(
        tx.requiredScriptWitnesses().stream().anyMatch(h -> Arrays.equals(h, drepScript)),
        "DRep script voter captured");
    assertTrue(
        tx.requiredScriptWitnesses().stream().anyMatch(h -> Arrays.equals(h, guardrail)),
        "parameter-change guardrail policy captured");
    assertTrue(tx.hasGovernanceActions());
  }

  @Test
  void rejectsUnknownVoterType() {
    // Strict governance decode: a voter type outside the Conway range (0..4) is malformed and must
    // be rejected at decode — this guarantees the needed-set is complete (so extraneous can
    // enforce).
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(2)
            .writeUInt(170_000) // fee
            .writeUInt(19) // voting_procedures = { [5, hash] => {} } — voter type 5 is undefined
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(5)
            .writeBytes(filled(28, 0x01))
            .writeMapHeader(0)
            .toByteArray();
    assertThrows(IllegalStateException.class, () -> ConwayTx.decodeBody(body));
  }

  @Test
  void rejectsUnknownGovActionType() {
    // Strict governance decode: a gov_action type outside the Conway range (0..6) is malformed and
    // must be rejected at decode (it might carry an unrecognised guardrail we would otherwise
    // miss).
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(2)
            .writeUInt(170_000) // fee
            .writeUInt(20) // proposal_procedures = [ [deposit, reward_account, [7], anchor] ]
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(1_000_000)
            .writeBytes(filled(29, 0xE0))
            .writeArrayHeader(1)
            .writeUInt(7) // gov_action type 7 is undefined
            .writeNull()
            .toByteArray();
    assertThrows(IllegalStateException.class, () -> ConwayTx.decodeBody(body));
  }

  @Test
  void capturesGovernanceProposals() {
    // GOV: a proposal_procedure [deposit, reward_account, gov_action(info=[6]), anchor] decodes
    // into
    // Transaction.governanceProposals for per-tx validation (deposit + reward-account checks).
    byte[] rewardAccount = filled(29, 0xE0);
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(170_000) // fee
            .writeUInt(20) // proposal_procedures
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(500_000_000L) // deposit
            .writeBytes(rewardAccount) // reward_account
            .writeArrayHeader(1)
            .writeUInt(6) // gov_action = info_action [6]
            .writeNull() // anchor
            .toByteArray();
    Transaction tx = ConwayTx.decodeBody(body);
    assertEquals(1, tx.governanceProposals().size());
    Governance.ProposalProcedure p = tx.governanceProposals().get(0);
    assertEquals(500_000_000L, p.deposit());
    assertArrayEquals(rewardAccount, p.rewardAccount());
    assertTrue(p.action() instanceof Governance.GovAction.InfoAction, "info action decoded");
  }

  @Test
  void capturesTreasuryWithdrawals() {
    // GOV: treasury_withdrawals_action [2, {reward_account => coin}, guardrail/nil] captures the
    // withdrawal accounts + total (for the network and zero-sum checks).
    byte[] withdrawTo = filled(29, 0xE1);
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(0) // inputs
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(170_000) // fee
            .writeUInt(20) // proposal_procedures
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeUInt(1_000_000) // deposit
            .writeBytes(filled(29, 0xE0)) // proposal return account
            .writeArrayHeader(3) // gov_action = treasury_withdrawals
            .writeUInt(2)
            .writeMapHeader(1)
            .writeBytes(withdrawTo)
            .writeUInt(7_000_000L) // {reward_account => coin}
            .writeNull() // guardrails_script_hash/nil
            .writeNull() // anchor
            .toByteArray();
    Transaction tx = ConwayTx.decodeBody(body);
    Governance.ProposalProcedure p = tx.governanceProposals().get(0);
    Governance.GovAction.TreasuryWithdrawals tw =
        (Governance.GovAction.TreasuryWithdrawals) p.action();
    // The total is an exact unsigned magnitude (A-HIGH-13) — same value, BigInteger-typed.
    assertEquals(BigInteger.valueOf(7_000_000L), tw.totalWithdrawal());
    assertEquals(1, tw.rewardAccounts().size());
    assertArrayEquals(withdrawTo, tw.rewardAccounts().get(0));
  }

  @Test
  void rejectsMetadatumTextLeafOver64Bytes() {
    // TX-21: a transaction_metadatum text leaf > 64 bytes is invalid (Conway text .size 0..64);
    // cardano-node rejects such a tx, so bean must reject it on the admission path too.
    // auxiliary_data = #6.259({ 0: { 7: <65-char text> } }).
    byte[] aux =
        new CborWriter()
            .writeTag(259)
            .writeMapHeader(1)
            .writeUInt(0) // metadata
            .writeMapHeader(1)
            .writeUInt(7) // metadatum label
            .writeText("x".repeat(65)) // 65 UTF-8 bytes > 64
            .toByteArray();
    assertThrows(IllegalStateException.class, () -> ConwayTx.requireValidMetadata(aux));
  }

  @Test
  void rejectsMetadatumByteLeafOver64BytesNestedInArray() {
    // The size rule binds at any nesting depth, e.g. a bytes leaf inside an array metadatum.
    byte[] aux =
        new CborWriter()
            .writeTag(259)
            .writeMapHeader(1)
            .writeUInt(0)
            .writeMapHeader(1)
            .writeUInt(1)
            .writeArrayHeader(1) // metadatum array
            .writeBytes(new byte[65]) // 65-byte bytes leaf
            .toByteArray();
    assertThrows(IllegalStateException.class, () -> ConwayTx.requireValidMetadata(aux));
  }

  @Test
  void acceptsMetadataWithinLimitAndDoesNotSizeCheckScripts() {
    // A 64-byte text leaf is exactly at the limit (OK). A large byte string under key 2 (a Plutus
    // script sharing the auxiliary-data structure) must NOT be size-checked — only the metadata map
    // (key 0) is bounded by the 64-byte rule.
    byte[] aux =
        new CborWriter()
            .writeTag(259)
            .writeMapHeader(2)
            .writeUInt(0) // metadata
            .writeMapHeader(1)
            .writeUInt(7)
            .writeText("y".repeat(64)) // exactly 64 bytes — OK
            .writeUInt(2) // plutus_v1_script list
            .writeArrayHeader(1)
            .writeBytes(new byte[200]) // a 200-byte script — must not trip the metadatum rule
            .toByteArray();
    ConwayTx.requireValidMetadata(aux); // must not throw
  }

  @Test
  void decodesReferenceScriptSizeFromATxOut() {
    // TX-3: a post-alonzo TxOut { 0: addr, 1: value, 3: #6.24(bstr .cbor script) } carries a
    // reference script at key 3, where script = [type, content] (type 1/2/3 = PlutusV1/V2/V3,
    // 0 = native). Its originalBytes size — the inner CONTENT alone, EXCLUDING the [type, content]
    // union wrapper — feeds the Conway reference-script min-fee surcharge (cardano-ledger
    // txNonDistinctRefScriptsSize → originalBytesSize). For a Plutus script the content is the raw
    // flat program; the [2, …] union header is not part of originalBytes.
    byte[] flat = filled(120, 0x5C); // a 120-byte flat program (the script's originalBytes)
    byte[] scriptUnion =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeBytes(flat)
            .toByteArray(); // [2, h'…']
    byte[] txOut =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00)) // address
            .writeUInt(1)
            .writeUInt(2_000_000) // value (ada)
            .writeUInt(3)
            .writeTag(24)
            .writeBytes(scriptUnion) // script_ref = #6.24(bstr .cbor [type, content])
            .toByteArray();
    UtxoEntry e = ConwayTx.decodeTxOutEntry(txOut);
    assertEquals(
        120, e.refScriptSize(), "reference-script size = the flat program, not the union wrapper");
    assertEquals(2_000_000, e.coin());
  }

  @Test
  void retainsDecodedNativeReferenceScriptBody() {
    byte[] nativeScript =
        new CborWriter().writeArrayHeader(2).writeUInt(1).writeArrayHeader(0).toByteArray();
    byte[] scriptUnion =
        new CborWriter().writeArrayHeader(2).writeUInt(0).writeEncoded(nativeScript).toByteArray();
    byte[] txOut =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0))
            .writeUInt(1)
            .writeUInt(2_000_000)
            .writeUInt(3)
            .writeTag(24)
            .writeBytes(scriptUnion)
            .toByteArray();

    UtxoEntry decoded = ConwayTx.decodeTxOutEntry(txOut);
    assertArrayEquals(nativeScript, decoded.referenceNativeScript().rawScript());
    assertArrayEquals(NativeScript.hashOf(nativeScript), decoded.referenceScriptHash());
  }

  @Test
  void txOutWithoutAReferenceScriptHasZeroRefScriptSize() {
    byte[] txOut =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
            .writeUInt(1)
            .writeUInt(2_000_000)
            .toByteArray();
    assertEquals(0, ConwayTx.decodeTxOutEntry(txOut).refScriptSize());
    // a legacy array output [addr, value] likewise has no script_ref field.
    byte[] legacy =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x01))
            .writeUInt(2_000_000)
            .toByteArray();
    assertEquals(0, ConwayTx.decodeTxOutEntry(legacy).refScriptSize());
  }

  @Test
  void rejectsUnknownTransactionBodyKey() {
    // Conway's transaction_body decoder is strict; an out-of-range key is malformed, not skippable.
    byte[] body = new CborWriter().writeMapHeader(1).writeUInt(99).writeUInt(0).toByteArray();
    byte[] segment = new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray();
    assertThrows(IllegalStateException.class, () -> ConwayTx.decodeBodies(segment));
  }

  /**
   * A single-tx segment whose one output holds a {@code [coin, multiasset]} value; {@code
   * multiasset} is written by {@code assets} (it must emit a complete {@code { policy => { name =>
   * amount } }} map, header included).
   */
  private static byte[] txWithOutputMultiAsset(Consumer<CborWriter> assets) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0xAB))
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00))
            .writeUInt(1)
            .writeArrayHeader(2) // value = [coin, multiasset]
            .writeUInt(1_000_000);
    assets.accept(w);
    w.writeUInt(2).writeUInt(170_000); // fee
    return new CborWriter().writeArrayHeader(1).writeEncoded(w.toByteArray()).toByteArray();
  }

  @Test
  void decodesAFullUnsigned64AssetQuantityAsPositive() {
    byte[] policy = filled(28, 0x11);
    byte[] name = {0x42};
    // amount = 2^64 - 1 (writeUInt(-1L) emits the 8-byte 0xFF..FF uint): a signed long would read
    // this as -1 and corrupt conservation (H-1); it must decode as the positive BigInteger.
    byte[] segment =
        txWithOutputMultiAsset(
            w ->
                w.writeMapHeader(1)
                    .writeBytes(policy)
                    .writeMapHeader(1)
                    .writeBytes(name)
                    .writeUInt(-1L));
    Transaction tx = ConwayTx.decodeBodies(segment).get(0);
    BigInteger q =
        tx.outputs().get(0).value().multiAsset().quantities().get(new AssetId(policy, name));
    assertEquals(
        new BigInteger("18446744073709551615"), q, "2^64-1 decodes as a positive quantity");
  }

  @Test
  void rejectsNonPositiveOutputAssetQuantities() {
    byte[] policy = filled(28, 0x11);
    byte[] name = {0x42};
    // zero (positive_coin requires >= 1)
    assertThrows(
        IllegalStateException.class,
        () ->
            ConwayTx.decodeBodies(
                txWithOutputMultiAsset(
                    w ->
                        w.writeMapHeader(1)
                            .writeBytes(policy)
                            .writeMapHeader(1)
                            .writeBytes(name)
                            .writeUInt(0))));
    // negative (a burn amount has no place in an output value)
    assertThrows(
        IllegalStateException.class,
        () ->
            ConwayTx.decodeBodies(
                txWithOutputMultiAsset(
                    w ->
                        w.writeMapHeader(1)
                            .writeBytes(policy)
                            .writeMapHeader(1)
                            .writeBytes(name)
                            .writeInt(-5))));
  }

  @Test
  void collectsWithdrawalAndCertificateKeyWitnesses() {
    byte[] stakeKey = filled(28, 0x55); // a stake_deregistration credential (key)
    byte[] rewardKey = filled(28, 0x66); // a reward account's stake key
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xE0; // reward address header, key credential (bit 4 clear)
    System.arraycopy(rewardKey, 0, rewardAccount, 1, 28);
    // tx_body { 0: inputs, 1: outputs, 2: fee, 4: [stake_deregistration], 5: withdrawals }
    byte[] body =
        new CborWriter()
            .writeMapHeader(5)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0xAB))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(4) // certificates
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(1) // stake_deregistration
            .writeArrayHeader(2)
            .writeUInt(0) // credential type 0 = key
            .writeBytes(stakeKey)
            .writeUInt(5) // withdrawals
            .writeMapHeader(1)
            .writeBytes(rewardAccount)
            .writeUInt(500)
            .toByteArray();
    byte[] segment = new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray();

    Transaction tx = ConwayTx.decodeBodies(segment).get(0);
    assertTrue(
        tx.requiredKeyWitnesses().stream().anyMatch(h -> Arrays.equals(h, stakeKey)),
        "the stake-deregistration credential must be a required witness");
    assertTrue(
        tx.requiredKeyWitnesses().stream().anyMatch(h -> Arrays.equals(h, rewardKey)),
        "the withdrawal reward-account key must be a required witness");
  }

  @Test
  void emptyInnerAssetMapRejectedButEmptyMultiassetDecodesAsAda() {
    byte[] policy = filled(28, 0x11);
    // a policy mapping to an empty asset map is malformed (Conway requires ≥1 asset per policy)
    assertThrows(
        IllegalStateException.class,
        () ->
            ConwayTx.decodeBodies(
                txWithOutputMultiAsset(
                    w -> w.writeMapHeader(1).writeBytes(policy).writeMapHeader(0))));
    // a [coin, multiasset] value whose multiasset map is empty decodes as the bare-coin (ada-only)
    // form — some encoders emit [coin, {}] and the Haskell ledger accepts it (slot-114551628
    // regression: rejecting it wedged the node follower).
    Transaction tx = ConwayTx.decodeBodies(txWithOutputMultiAsset(w -> w.writeMapHeader(0))).get(0);
    assertEquals(1_000_000, tx.outputs().get(0).value().coin());
    assertTrue(tx.outputs().get(0).value().multiAsset().isEmpty());
  }

  @Test
  void decodesLegacyOutputAndMultiAssetValue() {
    // tx_body with a legacy array output [addr, [coin, multiasset], datum_hash].
    byte[] address = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x01);
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1) // inputs as a plain (untagged) array
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x05))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeArrayHeader(3) // legacy output [addr, value, datum_hash]
            .writeBytes(address)
            .writeArrayHeader(2) // value = [coin, multiasset]
            .writeUInt(2_500_000)
            .writeMapHeader(1) // multiasset { policy => { asset_name => amount } }
            .writeBytes(filled(28, 0x07)) // policy id
            .writeMapHeader(1)
            .writeBytes(new byte[] {0x41}) // asset name "A"
            .writeUInt(42) // quantity
            .writeBytes(filled(32, 0x09)) // datum_hash
            .writeUInt(2)
            .writeUInt(200_000)
            .toByteArray();
    byte[] segment = new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray();

    Transaction tx = ConwayTx.decodeBodies(segment).get(0);
    assertEquals(1, tx.outputs().size());
    assertEquals(2_500_000, tx.outputs().get(0).value().coin());
    assertTrue(tx.outputs().get(0).value().hasMultiAsset());
    assertEquals(
        BigInteger.valueOf(42),
        tx.outputs()
            .get(0)
            .value()
            .multiAsset()
            .quantities()
            .get(new AssetId(filled(28, 0x07), new byte[] {0x41})));
    assertEquals(200_000, tx.fee());
  }

  @Test
  void decodesVkeyWitnesses() {
    byte[] vkey = filled(32, 0x11);
    byte[] signature = filled(64, 0x22);
    byte[] segment =
        new CborWriter()
            .writeArrayHeader(1) // [witness_set]
            .writeMapHeader(1)
            .writeUInt(0) // vkey witnesses
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(vkey)
            .writeBytes(signature)
            .toByteArray();

    List<WitnessSet> sets = ConwayTx.decodeWitnessSets(segment);
    assertEquals(1, sets.size());
    assertEquals(1, sets.get(0).vkeyWitnesses().size());
    assertArrayEquals(vkey, sets.get(0).vkeyWitnesses().get(0).vkey());
    assertArrayEquals(signature, sets.get(0).vkeyWitnesses().get(0).signature());
  }

  @Test
  void decodesCertificateDeposits() {
    byte[] keyhash = filled(28, 0xAA);
    // tx_body with key 4 = [ reg_cert(7, cred, 2_000_000), stake_registration(0, cred) ]
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x01))
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2) // fee
            .writeUInt(170_000)
            .writeUInt(4) // certificates
            .writeArrayHeader(2)
            .writeArrayHeader(3) // reg_cert (7, [0, keyhash], coin)
            .writeUInt(7)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(keyhash)
            .writeUInt(2_000_000)
            .writeArrayHeader(2) // stake_registration (0, [0, keyhash])
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(keyhash)
            .toByteArray();

    Transaction tx = ConwayTx.decodeBody(body);
    assertEquals(2_000_000, tx.certificates().explicitDeposits());
    assertEquals(1, tx.certificates().keyRegistrations());
    assertEquals(0, tx.certificates().keyDeregistrations());
  }

  @Test
  void decodesMint() {
    byte[] policy = filled(28, 0x0E);
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x01))
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2) // fee
            .writeUInt(170_000)
            .writeUInt(9) // mint { policy => { asset_name => amount } }
            .writeMapHeader(1)
            .writeBytes(policy)
            .writeMapHeader(1)
            .writeBytes(new byte[] {0x42}) // asset name "B"
            .writeUInt(1000)
            .toByteArray();

    Transaction tx = ConwayTx.decodeBody(body);
    assertEquals(
        BigInteger.valueOf(1000),
        tx.mint().quantities().get(new AssetId(policy, new byte[] {0x42})));
  }

  @Test
  void decodesRequiredSigners() {
    byte[] signer = filled(28, 0xAB);
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x01))
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(0)
            .writeUInt(2) // fee
            .writeUInt(170_000)
            .writeUInt(14) // required_signers = set<addr_keyhash>
            .writeTag(258)
            .writeArrayHeader(1)
            .writeBytes(signer)
            .toByteArray();

    Transaction tx = ConwayTx.decodeBody(body);
    assertEquals(1, tx.requiredSigners().size());
    assertArrayEquals(signer, tx.requiredSigners().get(0));
  }

  @Test
  void decodesCollateral() {
    byte[] colTxId = filled(32, 0xCC);
    byte[] addr = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);
    // tx_body { 0: inputs, 1: outputs(empty), 2: fee, 13: collateral, 16: return, 17: total }
    byte[] body =
        new CborWriter()
            .writeMapHeader(6)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x01))
            .writeUInt(0)
            .writeUInt(1) // outputs (empty: collateral return index would be 0)
            .writeArrayHeader(0)
            .writeUInt(2) // fee
            .writeUInt(170_000)
            .writeUInt(13) // collateral inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(colTxId)
            .writeUInt(1)
            .writeUInt(16) // collateral return output {0: addr, 1: coin}
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr)
            .writeUInt(1)
            .writeUInt(5_000_000)
            .writeUInt(17) // total collateral
            .writeUInt(2_000_000)
            .toByteArray();

    Transaction tx = ConwayTx.decodeBody(body);
    Transaction.Collateral collateral = tx.collateral();
    assertEquals(1, collateral.inputs().size());
    assertArrayEquals(colTxId, collateral.inputs().get(0).txId());
    assertEquals(1, collateral.inputs().get(0).index());
    assertEquals(5_000_000, collateral.returnOutput().value().coin());
    assertEquals(2_000_000, collateral.total());
  }

  @Test
  void decodesSetTaggedVkeyWitnesses() {
    // Regression: released Conway encodes vkey witnesses as a set (tag 258), not
    // always a plain array. (Discovered running PreviewForwardValidationIT.)
    byte[] vkey = filled(32, 0x11);
    byte[] signature = filled(64, 0x22);
    byte[] segment =
        new CborWriter()
            .writeArrayHeader(1)
            .writeMapHeader(1)
            .writeUInt(0)
            .writeTag(258) // set
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(vkey)
            .writeBytes(signature)
            .toByteArray();

    List<WitnessSet> sets = ConwayTx.decodeWitnessSets(segment);
    assertEquals(1, sets.get(0).vkeyWitnesses().size());
    assertArrayEquals(vkey, sets.get(0).vkeyWitnesses().get(0).vkey());
  }

  @Test
  void bodyInputsReadsRequestedKeyLenientlyIgnoringOtherEraKeys() {
    // For era-agnostic UTxO replay, bodyInputs reads only the requested input key (0 = spent,
    // 13 = collateral) and tolerates other body keys — here key 6 (update), an Alonzo/Babbage field
    // Conway removed. The strict whole-body decoder still rejects key 6 (negative-test guarantee).
    byte[] in0 = filled(32, 0xAB);
    byte[] coll = filled(32, 0xCD);
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(in0)
            .writeUInt(0)
            .writeUInt(6) // update (removed in Conway) — must be tolerated by the projection
            .writeUInt(0)
            .writeUInt(13) // collateral inputs
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(coll)
            .writeUInt(1)
            .toByteArray();

    List<Transaction.Input> spent = ConwayTx.bodyInputs(body, 0);
    assertEquals(1, spent.size());
    assertArrayEquals(in0, spent.get(0).txId());
    assertEquals(0, spent.get(0).index());

    List<Transaction.Input> collateral = ConwayTx.bodyInputs(body, 13);
    assertEquals(1, collateral.size());
    assertArrayEquals(coll, collateral.get(0).txId());
    assertEquals(1, collateral.get(0).index());

    assertTrue(ConwayTx.bodyInputs(body, 99).isEmpty(), "absent key -> empty list");

    byte[] segment = new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray();
    assertThrows(
        IllegalStateException.class,
        () -> ConwayTx.decodeBodies(segment),
        "the strict whole-body decoder still rejects key 6 — bodyInputs does not weaken it");
  }

  @Test
  void bodyInputsCollapsesPreConwayDuplicateInputArrayElements() {
    // A real Babbage transaction (Preview chunk 11754) lists the SAME input twice in its key-0
    // array. Pre-Conway decodeSet collapses duplicates; only Conway's decodeSetEnforceNoDuplicates
    // (TX-14) rejects them. bodyInputs mirrors the lenient pre-Conway form for replay.
    byte[] dup =
        java.util.HexFormat.of()
            .parseHex("38242dd3b8a4189fd854c61cdf9cd086b975d459f9dac664b1d0666ba0c0f6d9");
    byte[] body =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(2) // two elements...
            .writeArrayHeader(2)
            .writeBytes(dup)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeBytes(dup)
            .writeUInt(0) // ...identical
            .toByteArray();

    List<Transaction.Input> inputs = ConwayTx.bodyInputs(body, 0);
    assertEquals(1, inputs.size(), "duplicate input array elements collapse to one distinct input");
    assertArrayEquals(dup, inputs.get(0).txId());
    assertEquals(0, inputs.get(0).index());

    byte[] segment = new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray();
    assertThrows(
        IllegalStateException.class,
        () -> ConwayTx.decodeBodies(segment),
        "Conway's strict decoder rejects the duplicate (TX-14) — bodyInputs must not inherit that");
  }

  // -------------------------------------------------------------------------------------------
  // required_signers carries CREDENTIALS, not bare key hashes.
  //
  // Captured off magic-164 on 2026-09-05 after the follow stopped dead at 04:54Z with
  // "expected major type 2 but found major type 4" (ConwayTx:455 -> decodeKeyHashes). Field 14
  // reads: 0e d9 0102 81 8200 581c <28 bytes> -- tag 258, array(1), and the element is the
  // 2-element credential [0, hash], not a bare bytestring. Corroborated by the tx's own output
  // address 581d 60 26ef..427c carrying the SAME hash, so this is a self-signed key credential
  // and the parse is coherent rather than a misaligned read.
  // -------------------------------------------------------------------------------------------

  /** The exact body that wedged the magic-164 follow. */
  private static final String WEDGED_BODY_HEX =
      "a800d9010282825820702a426dc3bac7d7d00732cb73c1d7268a764cb5c8102e01fe002a24d3d073460082"
          + "5820702a426dc3bac7d7d00732cb73c1d7268a764cb5c8102e01fe002a24d3d07346010dd901028182"
          + "5820bf3bc6e6ef3aabcd2c1ae57e172faefceca164a6722a258abf54ece8dc9e3b830001818258"
          + "1d6026ef2714badd53e3477ca0aa94443e3522c4e4e895a67efb90ff427c1b000000025327eb6a1082"
          + "581d6026ef2714badd53e3477ca0aa94443e3522c4e4e895a67efb90ff427c1a00293ab4111a00048c"
          + "0c021a000308080ed90102818200581c26ef2714badd53e3477ca0aa94443e3522c4e4e895a67efb90"
          + "ff427c0b582082b3a686ebb951a71174fddf711e3d06c9e9ae0d41acb36c8a58737e902c7d82";

  @Test
  @DisplayName("(+) THE WEDGE: required_signers as [0, hash] credentials decodes")
  void requiredSignersAcceptsKeyCredentialForm() {
    byte[] body = java.util.HexFormat.of().parseHex(WEDGED_BODY_HEX);

    Transaction tx = ConwayTx.decodeBody(body);

    assertEquals(1, tx.requiredSigners().size(), "the single required signer must survive");
    assertEquals(
        "26ef2714badd53e3477ca0aa94443e3522c4e4e895a67efb90ff427c",
        java.util.HexFormat.of().formatHex(tx.requiredSigners().get(0)),
        "the 28-byte hash must be unwrapped from the credential, not the whole [0, hash] array");
  }

  @Test
  @DisplayName("(-) the OLD bare-bytestring form must still decode — this is not a replacement")
  void requiredSignersStillAcceptsBareKeyHash() {
    // Same body with field 14 rewritten to the pre-change shape: 0e d9 0102 81 581c <28 bytes>.
    String bare = WEDGED_BODY_HEX.replace(
        "0ed90102818200581c26ef2714badd53e3477ca0aa94443e3522c4e4e895a67efb90ff427c",
        "0ed9010281581c26ef2714badd53e3477ca0aa94443e3522c4e4e895a67efb90ff427c");
    assertNotEquals(WEDGED_BODY_HEX, bare, "the rewrite must actually change the body");

    Transaction tx = ConwayTx.decodeBody(java.util.HexFormat.of().parseHex(bare));

    assertEquals(1, tx.requiredSigners().size());
    assertEquals(
        "26ef2714badd53e3477ca0aa94443e3522c4e4e895a67efb90ff427c",
        java.util.HexFormat.of().formatHex(tx.requiredSigners().get(0)));
  }

  @Test
  @DisplayName("(-) a SCRIPT credential in required_signers is not a vkey-witness need")
  void requiredSignersDropsScriptCredential() {
    // Same body, credential type flipped 0 -> 1. A script credential is script-authorized, so
    // admitting it would manufacture a witness requirement no signature can satisfy and
    // false-reject the transaction. NOTE: this pins OUR reading of the new shape; it has not been
    // cross-checked against the upstream ledger, so treat it as a decision, not a proven rule.
    String scriptCred = WEDGED_BODY_HEX.replace(
        "0ed90102818200581c26ef2714badd53e3477ca0aa94443e3522c4e4e895a67efb90ff427c",
        "0ed90102818201581c26ef2714badd53e3477ca0aa94443e3522c4e4e895a67efb90ff427c");
    assertNotEquals(WEDGED_BODY_HEX, scriptCred, "the rewrite must actually change the body");

    Transaction tx = ConwayTx.decodeBody(java.util.HexFormat.of().parseHex(scriptCred));

    assertEquals(
        0, tx.requiredSigners().size(), "a script credential contributes no vkey-witness need");
  }

  @Test
  @DisplayName("(-) an unknown credential type is a malformed body, not a silent skip")
  void requiredSignersRejectsUnknownCredentialType() {
    String bogus = WEDGED_BODY_HEX.replace(
        "0ed90102818200581c26ef2714badd53e3477ca0aa94443e3522c4e4e895a67efb90ff427c",
        "0ed90102818207581c26ef2714badd53e3477ca0aa94443e3522c4e4e895a67efb90ff427c");
    byte[] body = java.util.HexFormat.of().parseHex(bogus);

    assertThrows(IllegalStateException.class, () -> ConwayTx.decodeBody(body));
  }
}
