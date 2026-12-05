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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** Forward application: inputs-exist, witnesses, value conservation, min-fee. */
final class LedgerValidatorTest {

  private static final byte[] SEED = filled(32, 0x42);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Output output(long coin) {
    return new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(coin));
  }

  private static WitnessSet witnessFor(byte[] txId) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    return new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))));
  }

  private static Map<Transaction.Input, UtxoEntry> utxoWith(Transaction.Input input, long coin) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, UtxoEntry.ofCoin(coin));
    return utxo;
  }

  @Test
  void recordsBlockDiffWithIntraBlockNettingAndRollsBack() {
    Transaction.Input a = new Transaction.Input(filled(32, 0x0A), 0);
    byte[] h1 = Blake2b.hash256(new byte[] {1});
    byte[] h2 = Blake2b.hash256(new byte[] {2});
    Transaction.Input b = new Transaction.Input(h1, 0); // produced by tx1, spent by tx2
    Transaction.Input c = new Transaction.Input(h2, 0); // produced by tx2 (survives the block)
    // No-credential outputs (bootstrap header 0x80): spending them needs no vkey witness and no
    // script, keeping this test focused on diff netting, not witnessing. (Pre-TX-10 this used a
    // script-locked output; TX-10 now requires a script-locked input's script to be present, so the
    // no-witness shortcut is a null credential.)
    Transaction.Output scriptOut =
        new Transaction.Output(filled(29, 0x80), Transaction.Value.ada(1000));
    Transaction tx1 = new Transaction(h1, List.of(a), List.of(scriptOut), 0);
    Transaction tx2 = new Transaction(h2, List.of(b), List.of(scriptOut), 0);
    ConwayBlockBody.BlockTransaction bt1 =
        new ConwayBlockBody.BlockTransaction(
            tx1, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
    ConwayBlockBody.BlockTransaction bt2 =
        new ConwayBlockBody.BlockTransaction(
            tx2, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(a, UtxoEntry.ofCoin(1000));
    LedgerPoint start = new LedgerPoint(0, filled(32, 0x00));
    LedgerDb db = new LedgerDb(utxo, start, 10);
    LedgerValidator validator = new LedgerValidator(utxo); // shares the db's map

    validator.beginBlock();
    validator.applyBlockTransaction(bt1);
    validator.applyBlockTransaction(bt2);
    LedgerDiff diff = validator.endBlock();

    // net diff: consumed {A}; produced {C}; B (created then spent in-block) nets out.
    assertEquals(1, diff.consumed().size());
    assertTrue(diff.consumed().containsKey(a));
    assertEquals(1, diff.produced().size());
    assertTrue(diff.produced().containsKey(c));
    assertFalse(diff.produced().containsKey(b), "intra-block output must net out of the diff");

    LedgerPoint p1 = new LedgerPoint(1, filled(32, 0x01));
    db.commit(p1, diff); // the validator already mutated the shared map
    assertEquals(p1, db.tip());
    assertTrue(db.contains(c) && !db.contains(a) && !db.contains(b));

    db.rollbackTo(start);
    assertTrue(db.contains(a) && !db.contains(c), "rollback restores A, removes C");
  }

  @Test
  void appliesValidTransaction() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx = new Transaction(txId, List.of(spent), List.of(output(1_000_000)), 170_000);

    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_170_000));
    validator.applyTransaction(tx, witnessFor(txId));

    assertFalse(validator.contains(spent), "spent input must be removed");
    assertTrue(validator.contains(new Transaction.Input(txId, 0)), "new output must be added");
  }

  @Test
  void rejectsMissingInput() {
    Transaction tx =
        new Transaction(
            Blake2b.hash256(new byte[] {1}),
            List.of(new Transaction.Input(filled(32, 0x09), 0)),
            List.of(),
            0);
    LedgerValidator validator = new LedgerValidator(new HashMap<>());
    assertThrows(
        ValidationException.class, () -> validator.applyTransaction(tx, new WitnessSet(List.of())));
  }

  @Test
  void rejectsTransactionWithNoInputs() {
    // TX-13: the node rejects an empty input set (InputSetEmptyUTxO); bean must too.
    byte[] txId = Blake2b.hash256(new byte[] {13});
    Transaction tx = new Transaction(txId, List.of(), List.of(output(1)), 0);
    LedgerValidator validator = new LedgerValidator(new HashMap<>());
    assertThrows(
        ValidationException.class, () -> validator.applyTransaction(tx, new WitnessSet(List.of())));
  }

  @Test
  void rejectsInvalidWitness() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx = new Transaction(txId, List.of(spent), List.of(), 0);
    byte[] wrongSig = Ed25519.sign(SEED, Blake2b.hash256(new byte[] {8})); // signs a different id
    WitnessSet ws =
        new WitnessSet(
            List.of(new WitnessSet.VkeyWitness(Ed25519.derivePublicKey(SEED), wrongSig)));

    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_000));
    assertThrows(ValidationException.class, () -> validator.applyTransaction(tx, ws));
    assertTrue(validator.contains(spent), "a rejected tx must not mutate the UTxO");
  }

  @Test
  void preVerifiedWitnessesSkipThePerTxVkeyCheck() {
    // T2: when the block orchestrator has already batch-verified every witness in parallel
    // (Witnessing.allVkeyWitnessesValid), the per-tx UTXOW rule skips the now-redundant serial
    // Ed25519 re-verify. Proof that the skip really happens (not just that double-verifying is also
    // correct): a tx whose ONLY fault is an invalid vkey signature is rejected per-tx by default,
    // but applies cleanly once the validator is told the batch pre-verified it — nothing else about
    // the tx changes. Same vkey in both, only the signature is wrong, so the completeness check
    // (which hashes the vkey, not the signature) behaves identically; the value conserves
    // (1_170_000 in = 1_000_000 out + 170_000 fee) and pparams=null skips the fee/size rules.
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx = new Transaction(txId, List.of(spent), List.of(output(1_000_000)), 170_000);
    byte[] wrongSig = Ed25519.sign(SEED, Blake2b.hash256(new byte[] {8})); // signs a different id
    WitnessSet badWs =
        new WitnessSet(
            List.of(new WitnessSet.VkeyWitness(Ed25519.derivePublicKey(SEED), wrongSig)));
    ConwayBlockBody.BlockTransaction bt =
        new ConwayBlockBody.BlockTransaction(tx, filled(10, 0), badWs, filled(10, 0), null, true);

    // Default (pre-verified=false): the bad signature is caught per-tx.
    LedgerValidator strict = new LedgerValidator(utxoWith(spent, 1_170_000));
    strict.beginBlock();
    assertThrows(ValidationException.class, () -> strict.applyBlockTransaction(bt));

    // Pre-verified=true: the per-tx vkey re-verify is skipped, so the otherwise-valid tx applies.
    LedgerValidator lenient = new LedgerValidator(utxoWith(spent, 1_170_000));
    lenient.beginBlock();
    lenient.setVkeyWitnessesPreVerified(true);
    lenient.applyBlockTransaction(bt); // must NOT throw — the signature check was skipped
    assertTrue(lenient.contains(new Transaction.Input(txId, 0)), "the output is produced");
    assertFalse(lenient.contains(spent), "the input is spent");
  }

  @Test
  void poolRegistrationTxIsNotRejectedByAdaConservation() {
    // A first-time pool registration charges the 500-ADA pool deposit, which depends on
    // registered-pool state we do not track. cardano-node accepts the tx; bean must NOT reject it
    // for "value not conserved" just because it cannot account that deposit (TX-11). (The M4.5
    // pool-registration gate only passed because it used the witness-only mempool, not full
    // validation.)
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {11});
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(output(490_000_000)),
            2_000_000,
            0,
            0,
            new Certificates(0, 0, true, 0, 0)); // poolRegistration = true
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 992_000_000));
    // consumed 992 ADA, produced 492 ADA — the ~500 ADA gap is the unaccounted pool deposit.
    validator.applyTransaction(tx, new WitnessSet(List.of()));
    assertFalse(validator.contains(spent), "a pool-registration tx still spends its inputs");
    assertTrue(validator.contains(new Transaction.Input(txId, 0)), "and produces its outputs");
  }

  @Test
  void poolRegistrationConservationAccountsTheDepositWithCertState() {
    // HE-B4: with a live CertState wired, the pool-registration deposit is accounted in
    // conservation
    // (closing the carve-out). A FIRST registration must balance with poolDeposit on the produced
    // side; a re-registration with none. poolDeposit = 500 ADA.
    byte[] poolId = filled(28, 0x77);
    Certificates certs =
        new Certificates(
            0, 0, true, 0, 0, List.of(new Cert.PoolRegister(poolId, new byte[32], null)));
    ProtocolParams pp = new ProtocolParams(0, 0, 0, 500_000_000, 0, 0); // poolDeposit 500 ADA
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {77});

    // First registration: in 992 == out 490 + fee 2 + poolDeposit 500. Conserves.
    Transaction tx =
        new Transaction(txId, List.of(spent), List.of(output(490_000_000)), 2_000_000, 0, 0, certs);
    LedgerValidator firstReg = new LedgerValidator(utxoWith(spent, 992_000_000), pp);
    firstReg.setCertState(CertState.EMPTY); // pool not yet registered → deposit charged
    firstReg.applyTransaction(tx, new WitnessSet(List.of()));
    assertTrue(firstReg.contains(new Transaction.Input(txId, 0)), "first registration conserves");

    // First registration missing the deposit (in 992 != out 990 + fee 2) → rejected.
    Transaction wrong =
        new Transaction(txId, List.of(spent), List.of(output(990_000_000)), 2_000_000, 0, 0, certs);
    LedgerValidator wrongV = new LedgerValidator(utxoWith(spent, 992_000_000), pp);
    wrongV.setCertState(CertState.EMPTY);
    assertThrows(
        ValidationException.class,
        () -> wrongV.applyTransaction(wrong, new WitnessSet(List.of())),
        "a first registration that does not pay the pool deposit is rejected");

    // Re-registration: the pool is already in CertState → no deposit; in 492 == out 490 + fee 2.
    CertState withPool =
        CertState.EMPTY.registerPool(HexFormat.of().formatHex(poolId), 500_000_000);
    LedgerValidator reReg = new LedgerValidator(utxoWith(spent, 492_000_000), pp);
    reReg.setCertState(withPool);
    reReg.applyTransaction(tx, new WitnessSet(List.of()));
    assertTrue(reReg.contains(new Transaction.Input(txId, 0)), "re-registration pays no deposit");
  }

  @Test
  void rejectsAWrongNetworkWithdrawalAccount() {
    // TX-6: a withdrawal whose reward account is on the wrong network is rejected
    // (WrongNetworkWithdrawal). networkId 0 (testnet); the reward account header's low nibble is 1
    // (mainnet) → mismatch.
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {6});
    byte[] mainnetRewardAccount = filled(29, 0x00);
    mainnetRewardAccount[0] = (byte) 0xE1; // stake key-hash header, network nibble 1 (mainnet)
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(output(1_000_000)),
            0,
            1_000_000, // withdrawal of 1 ADA so consumed == produced
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(new Transaction.Withdrawal(mainnetRewardAccount, 1_000_000)));
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_000_000), null, 0); // testnet
    assertThrows(
        ValidationException.class, () -> validator.applyTransaction(tx, new WitnessSet(List.of())));
  }

  @Test
  void rejectsValueNotConserved() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    // input 1_000_000 but produces only 500_000 + 100_000 fee = 600_000.
    Transaction tx = new Transaction(txId, List.of(spent), List.of(output(500_000)), 100_000);
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_000_000));
    assertThrows(ValidationException.class, () -> validator.applyTransaction(tx, witnessFor(txId)));
  }

  @Test
  void enforcesMinFee() {
    ProtocolParams pp = new ProtocolParams(44, 155_381);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    WitnessSet ws = witnessFor(txId);
    byte[] body = filled(100, 0x00);
    byte[] wits = filled(40, 0x00);
    // no aux => size = 1 + 100 + 40 + 1 = 142 => min-fee = 142*44 + 155381 = 161_629.

    Transaction adequate = new Transaction(txId, List.of(spent), List.of(), 200_000);
    new LedgerValidator(utxoWith(spent, 200_000), pp)
        .applyBlockTransaction(
            new ConwayBlockBody.BlockTransaction(adequate, body, ws, wits, null, true));

    Transaction underpaid = new Transaction(txId, List.of(spent), List.of(), 1_000);
    assertThrows(
        ValidationException.class,
        () ->
            new LedgerValidator(utxoWith(spent, 1_000), pp)
                .applyBlockTransaction(
                    new ConwayBlockBody.BlockTransaction(underpaid, body, ws, wits, null, true)));
  }

  @Test
  void acceptsOutputMeetingMinUtxo() {
    ProtocolParams pp = new ProtocolParams(0, 0, 0, 0, 0, 4_310); // coinsPerUTxOByte
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    // serializedSize 40 => minUTxO = (160 + 40) * 4310 = 862_000; 900_000 >= that.
    Transaction.Output out =
        new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(900_000), 40);
    Transaction tx = new Transaction(txId, List.of(spent), List.of(out), 100_000);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), witnessFor(txId), filled(10, 0), null, true);
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_000_000), pp);
    validator.applyBlockTransaction(blockTx);
    assertFalse(validator.contains(spent), "output meets min-UTxO: applied");
  }

  @Test
  void rejectsOutputBelowMinUtxo() {
    ProtocolParams pp = new ProtocolParams(0, 0, 0, 0, 0, 4_310);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    // 500_000 < minUTxO 862_000; ADA still conserves (600_000 in = 500_000 out + 100_000 fee).
    Transaction.Output out =
        new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(500_000), 40);
    Transaction tx = new Transaction(txId, List.of(spent), List.of(out), 100_000);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), witnessFor(txId), filled(10, 0), null, true);
    assertThrows(
        ValidationException.class,
        () -> new LedgerValidator(utxoWith(spent, 600_000), pp).applyBlockTransaction(blockTx));
  }

  @Test
  void applyTransactionRejectsOutputBelowMinUtxo() {
    // TX-MINUTXO: the min-UTxO rule binds on the mempool admission path (applyTransaction), not
    // only
    // on the block path — cardano-node rejects a below-min output at admission
    // (OutputTooSmallUTxO),
    // so bean must not admit (and then diffuse) such a transaction. Mirrors
    // rejectsOutputBelowMinUtxo
    // but via the mempool entry point.
    ProtocolParams pp = new ProtocolParams(0, 0, 0, 0, 0, 4_310);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    // 500_000 < minUTxO 862_000; ADA still conserves (600_000 in = 500_000 out + 100_000 fee).
    Transaction.Output out =
        new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(500_000), 40);
    Transaction tx = new Transaction(txId, List.of(spent), List.of(out), 100_000);
    assertThrows(
        ValidationException.class,
        () ->
            new LedgerValidator(utxoWith(spent, 600_000), pp)
                .applyTransaction(tx, witnessFor(txId)));
  }

  @Test
  void applyTransactionAcceptsOutputMeetingMinUtxo() {
    ProtocolParams pp = new ProtocolParams(0, 0, 0, 0, 0, 4_310);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    // serializedSize 40 => minUTxO = (160 + 40) * 4310 = 862_000; 900_000 >= that.
    Transaction.Output out =
        new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(900_000), 40);
    Transaction tx = new Transaction(txId, List.of(spent), List.of(out), 100_000);
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_000_000), pp);
    validator.applyTransaction(tx, witnessFor(txId));
    assertFalse(validator.contains(spent), "output meets min-UTxO: applied on the mempool path");
  }

  @Test
  void minFeeIncludesTheReferenceScriptSurcharge() {
    // TX-3: a tx spending an input whose output carries a reference script pays the Conway tiered
    // reference-script surcharge (price/byte over the script size). With minFeeA=minFeeB=0 and a
    // ref-script price of 15/byte, a 100-byte reference script costs 1500; underpaying it is
    // rejected, paying it is accepted. Previously the surcharge was always 0 (UtxoEntry carried no
    // reference-script size), so bean under-charged a script-referencing tx the network rejects.
    ProtocolParams pp = new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.of(15, 1));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction.Output out =
        new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(998_500), 40);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    // the spent input resolves to an output carrying a 100-byte reference script → surcharge 1500.
    utxo.put(spent, new UtxoEntry(1_000_000, null, MultiAsset.EMPTY, 100));

    // fee 1499 < surcharge 1500 → rejected (the min-fee check precedes value conservation).
    Transaction under = new Transaction(txId, List.of(spent), List.of(out), 1499);
    ConwayBlockBody.BlockTransaction underTx =
        new ConwayBlockBody.BlockTransaction(
            under, filled(10, 0), witnessFor(txId), filled(10, 0), null, true);
    assertThrows(
        ValidationException.class,
        () -> new LedgerValidator(new HashMap<>(utxo), pp).applyBlockTransaction(underTx));

    // fee 1500 == surcharge, and 998_500 + 1500 = 1_000_000 conserves → accepted.
    Transaction exact = new Transaction(txId, List.of(spent), List.of(out), 1500);
    ConwayBlockBody.BlockTransaction exactTx =
        new ConwayBlockBody.BlockTransaction(
            exact, filled(10, 0), witnessFor(txId), filled(10, 0), null, true);
    new LedgerValidator(new HashMap<>(utxo), pp).applyBlockTransaction(exactTx); // must not throw
  }

  @Test
  void acceptsOutputOnExpectedNetwork() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    // output() uses a 0x00 header => testnet (network 0).
    Transaction tx = new Transaction(txId, List.of(spent), List.of(output(900_000)), 100_000);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), witnessFor(txId), filled(10, 0), null, true);
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_000_000), null, 0);
    validator.applyBlockTransaction(blockTx);
    assertFalse(validator.contains(spent), "testnet output accepted on testnet");
  }

  @Test
  void rejectsOutputOnWrongNetwork() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    byte[] mainnetAddr = filled(29, 0x61); // header type 6, low nibble 1 => mainnet
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(new Transaction.Output(mainnetAddr, Transaction.Value.ada(900_000))),
            100_000);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), witnessFor(txId), filled(10, 0), null, true);
    // validator expects testnet (0); the output is mainnet (1).
    assertThrows(
        ValidationException.class,
        () ->
            new LedgerValidator(utxoWith(spent, 1_000_000), null, 0)
                .applyBlockTransaction(blockTx));
  }

  @Test
  void rejectsBodyDeclaredOnWrongNetwork() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {8});
    byte[] testnetAddr =
        filled(29, 0x60); // header low nibble 0 => testnet: the output itself is fine
    // Body declares network_id = mainnet (1) while the validator expects testnet (0); the
    // per-output network check passes, so this isolates the body-level network-id check (M-3).
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(new Transaction.Output(testnetAddr, Transaction.Value.ada(900_000))),
            100_000,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            1,
            -1,
            List.of(),
            List.of());
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), witnessFor(txId), filled(10, 0), null, true);
    assertThrows(
        ValidationException.class,
        () ->
            new LedgerValidator(utxoWith(spent, 1_000_000), null, 0)
                .applyBlockTransaction(blockTx));
  }

  @Test
  void rejectsOversizedTransaction() {
    ProtocolParams pp = new ProtocolParams(0, 0, 0, 0, 100); // maxTxSize 100, zero min-fee
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    WitnessSet ws = witnessFor(txId);
    // size = 1 + 100 + 40 + 1 = 142 > 100.
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            new Transaction(txId, List.of(spent), List.of(), 0),
            filled(100, 0),
            ws,
            filled(40, 0),
            null,
            true);
    assertThrows(
        ValidationException.class,
        () -> new LedgerValidator(utxoWith(spent, 0), pp).applyBlockTransaction(blockTx));
  }

  private static Transaction withValidity(
      byte[] txId, Transaction.Input spent, OptionalLong start, OptionalLong end) {
    return new Transaction(
        txId,
        List.of(spent),
        List.of(),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        new Transaction.ValidityInterval(start, end),
        MultiAsset.EMPTY);
  }

  @Test
  void acceptsWithinValidityInterval() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx = withValidity(txId, spent, OptionalLong.of(50), OptionalLong.of(100));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), witnessFor(txId), filled(10, 0), null, true);
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 0));
    validator.applyBlockTransaction(blockTx, 75); // 50 <= 75 < 100
    assertFalse(validator.contains(spent), "within interval: applied");
  }

  @Test
  void rejectsExpiredTransaction() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx = withValidity(txId, spent, OptionalLong.empty(), OptionalLong.of(100));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), witnessFor(txId), filled(10, 0), null, true);
    assertThrows(
        ValidationException.class,
        () ->
            new LedgerValidator(utxoWith(spent, 0))
                .applyBlockTransaction(blockTx, 100)); // slot >= end
  }

  @Test
  void rejectsNotYetValidTransaction() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx = withValidity(txId, spent, OptionalLong.of(50), OptionalLong.empty());
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), witnessFor(txId), filled(10, 0), null, true);
    assertThrows(
        ValidationException.class,
        () ->
            new LedgerValidator(utxoWith(spent, 0))
                .applyBlockTransaction(blockTx, 49)); // slot < start
  }

  @Test
  void conservesWithCertificateDeposit() {
    ProtocolParams pp = new ProtocolParams(0, 0, 2_000_000, 500_000_000); // zero min-fee
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    WitnessSet ws = witnessFor(txId);
    // One stake registration => +keyDeposit. consumed = input; produced = fee + keyDeposit.
    Transaction tx =
        new Transaction(
            txId, List.of(spent), List.of(), 170_000, 0, 0, new Certificates(1, 0, false, 0, 0));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(tx, filled(50, 0), ws, filled(20, 0), null, true);

    // input = fee 170_000 + keyDeposit 2_000_000 = 2_170_000 conserves.
    new LedgerValidator(utxoWith(spent, 2_170_000), pp).applyBlockTransaction(blockTx);

    // missing the deposit => not conserved.
    assertThrows(
        ValidationException.class,
        () -> new LedgerValidator(utxoWith(spent, 170_000), pp).applyBlockTransaction(blockTx));
  }

  @Test
  void poolRegistrationExcludedFromConservation() {
    // Regression: a pool RE-registration pays no new deposit, but we cannot tell
    // first-vs-re-registration without the registered-pool set. So a tx carrying
    // a pool registration must be excluded from value conservation rather than
    // wrongly charged poolDeposit. (Discovered on Preview tx c30f0335…, which was
    // rejected with produced exactly one poolDeposit too high.)
    ProtocolParams pp = new ProtocolParams(0, 0, 2_000_000, 500_000_000); // zero min-fee
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    WitnessSet ws = witnessFor(txId);
    // input 1_000_000 == output 830_000 + fee 170_000, with NO deposit charged.
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(output(830_000)),
            170_000,
            0,
            0,
            new Certificates(0, 0, true, 0, 0));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(tx, filled(50, 0), ws, filled(20, 0), null, true);

    // Must not throw: a pool registration excludes the tx from the check, so the
    // (untracked) poolDeposit is never wrongly added to the produced side.
    new LedgerValidator(utxoWith(spent, 1_000_000), pp).applyBlockTransaction(blockTx);
  }

  @Test
  void requiresWitnessForKeyLockedInput() {
    // The spent input is key-locked by the witness's own key hash => complete.
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Credential payCred = Credential.keyHash(Blake2b.hash224(vkey));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx = new Transaction(txId, List.of(spent), List.of(output(900_000)), 100_000);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, new UtxoEntry(1_000_000, payCred, MultiAsset.EMPTY));
    new LedgerValidator(utxo).applyTransaction(tx, witnessFor(txId));
    assertFalse(new LedgerValidator(utxo).contains(spent), "applied: input spent");
  }

  @Test
  void rejectsMissingWitnessForKeyLockedInput() {
    // The input is locked by a different key hash than any present witness.
    Credential otherKey = Credential.keyHash(filled(28, 0x55));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx = new Transaction(txId, List.of(spent), List.of(output(900_000)), 100_000);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, new UtxoEntry(1_000_000, otherKey, MultiAsset.EMPTY));
    // witnessFor(txId) is a valid signature, but not by the input's required key.
    assertThrows(
        ValidationException.class,
        () -> new LedgerValidator(utxo).applyTransaction(tx, witnessFor(txId)));
    assertTrue(new LedgerValidator(utxo).contains(spent), "rejected tx must not spend the input");
  }

  @Test
  void acceptsPresentRequiredSigner() {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(output(900_000)),
            100_000,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(Blake2b.hash224(vkey))); // explicit required signer = the witness key
    new LedgerValidator(utxoWith(spent, 1_000_000)).applyTransaction(tx, witnessFor(txId));
  }

  @Test
  void rejectsMissingRequiredSigner() {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(output(900_000)),
            100_000,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(filled(28, 0x77))); // a required signer no witness provides
    // input carries no credential (ofCoin), so only the required_signer drives completeness.
    assertThrows(
        ValidationException.class,
        () ->
            new LedgerValidator(utxoWith(spent, 1_000_000)).applyTransaction(tx, witnessFor(txId)));
  }

  @Test
  void evaluatesSatisfiedNativeScriptForScriptLockedInput() {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    NativeScript script =
        new NativeScript.Signature(Blake2b.hash224(vkey)); // require the witness key
    byte[] scriptHash = filled(28, 0x33); // credential == this hash on both sides
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx = new Transaction(txId, List.of(spent), List.of(output(900_000)), 100_000);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, new UtxoEntry(1_000_000, Credential.scriptHash(scriptHash), MultiAsset.EMPTY));
    WitnessSet ws =
        new WitnessSet(
            List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))),
            List.of(new WitnessSet.NativeScriptWitness(scriptHash, script)));
    LedgerValidator validator = new LedgerValidator(utxo);
    validator.applyBlockTransaction(
        new ConwayBlockBody.BlockTransaction(tx, filled(50, 0), ws, filled(20, 0), null, true));
    assertFalse(validator.contains(spent), "satisfied script: input spent");
  }

  @Test
  void rejectsUnsatisfiedNativeScript() {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    NativeScript script = new NativeScript.Signature(filled(28, 0x66)); // require a key not signed
    byte[] scriptHash = filled(28, 0x33);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx = new Transaction(txId, List.of(spent), List.of(output(900_000)), 100_000);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, new UtxoEntry(1_000_000, Credential.scriptHash(scriptHash), MultiAsset.EMPTY));
    WitnessSet ws =
        new WitnessSet(
            List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))),
            List.of(new WitnessSet.NativeScriptWitness(scriptHash, script)));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(tx, filled(50, 0), ws, filled(20, 0), null, true);
    assertThrows(
        ValidationException.class, () -> new LedgerValidator(utxo).applyBlockTransaction(blockTx));
  }

  @Test
  void defersScriptLockedInputWhenReferenceScriptMayProvideIt() {
    // TX-10: a script-locked input with no provided native script is deferred (not rejected for a
    // missing witness) when the tx might draw on a reference script bean cannot resolve — here the
    // spent input itself carries a reference script (refScriptSize > 0), so the missing-script
    // check
    // is skipped and the native-script authorisation is deferred (Plutus/reference, evaluated
    // later).
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx = new Transaction(txId, List.of(spent), List.of(output(900_000)), 100_000);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        spent,
        new UtxoEntry(1_000_000, Credential.scriptHash(filled(28, 0x44)), MultiAsset.EMPTY, 120));
    LedgerValidator validator = new LedgerValidator(utxo);
    validator.applyBlockTransaction(
        new ConwayBlockBody.BlockTransaction(
            tx, filled(50, 0), new WitnessSet(List.of()), filled(20, 0), null, true));
    assertFalse(validator.contains(spent), "deferred script input still applied");
  }

  // ---- TX-9: native minting-policy script satisfaction --------------------

  @Test
  void rejectsUnsatisfiedNativeMintingPolicy() {
    // TX-9: minting under a native policy whose script is not satisfied must be rejected, exactly
    // as for a script-locked input. The policy id is the native script's hash.
    byte[] policyHash = filled(28, 0x99);
    NativeScript policy =
        new NativeScript.Signature(filled(28, 0x66)); // requires a key never signed
    Map<AssetId, BigInteger> mintMap = new HashMap<>();
    mintMap.put(new AssetId(policyHash, new byte[] {'T', 'K'}), BigInteger.ONE);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(output(1_000_000)),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            new MultiAsset(mintMap));
    WitnessSet ws =
        new WitnessSet(List.of(), List.of(new WitnessSet.NativeScriptWitness(policyHash, policy)));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(tx, filled(50, 0), ws, filled(20, 0), null, true);
    assertThrows(
        ValidationException.class,
        () -> new LedgerValidator(utxoWith(spent, 1_000_000)).applyBlockTransaction(blockTx));
  }

  @Test
  void acceptsSatisfiedNativeMintingPolicy() {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] policyHash = filled(28, 0x99);
    NativeScript policy =
        new NativeScript.Signature(Blake2b.hash224(vkey)); // satisfied by the signer
    AssetId minted = new AssetId(policyHash, new byte[] {'T', 'K'});
    Map<AssetId, BigInteger> mintMap = new HashMap<>();
    mintMap.put(minted, BigInteger.ONE);
    Map<AssetId, BigInteger> outAssets = new HashMap<>();
    outAssets.put(minted, BigInteger.ONE); // output carries the mint so out - in == mint holds
    Transaction.Output out =
        new Transaction.Output(
            com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), new Transaction.Value(1_000_000, new MultiAsset(outAssets)));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(out),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            new MultiAsset(mintMap));
    WitnessSet ws =
        new WitnessSet(
            List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))),
            List.of(new WitnessSet.NativeScriptWitness(policyHash, policy)));
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_000_000));
    validator.applyBlockTransaction(
        new ConwayBlockBody.BlockTransaction(tx, filled(50, 0), ws, filled(20, 0), null, true));
    assertFalse(validator.contains(spent), "satisfied minting policy: tx applied");
  }

  @Test
  void defersMintingPolicyWhenReferenceScriptMayProvideIt() {
    // TX-10: a mint policy with no provided native script is deferred (not rejected for a missing
    // witness) when the tx might draw on a reference script bean cannot resolve — here the spent
    // input carries a reference script (refScriptSize > 0), so the missing-script check is skipped
    // and the policy authorisation is deferred (Plutus/reference, evaluated later).
    byte[] policyHash = filled(28, 0x99);
    AssetId minted = new AssetId(policyHash, new byte[] {'T', 'K'});
    Map<AssetId, BigInteger> mintMap = new HashMap<>();
    mintMap.put(minted, BigInteger.ONE);
    Map<AssetId, BigInteger> outAssets = new HashMap<>();
    outAssets.put(minted, BigInteger.ONE);
    Transaction.Output out =
        new Transaction.Output(
            com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), new Transaction.Value(1_000_000, new MultiAsset(outAssets)));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(out),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            new MultiAsset(mintMap));
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, new UtxoEntry(1_000_000, null, MultiAsset.EMPTY, 120)); // carries a ref script
    LedgerValidator validator = new LedgerValidator(utxo);
    validator.applyBlockTransaction(
        new ConwayBlockBody.BlockTransaction(
            tx, filled(50, 0), new WitnessSet(List.of()), filled(20, 0), null, true));
    assertFalse(validator.contains(spent), "deferred minting policy still applied");
  }

  // ---- TX-9: native reward-account (rewarding) script satisfaction --------

  @Test
  void rejectsUnsatisfiedNativeRewardAccountScript() {
    // TX-9: withdrawing from a script-credential reward account whose native script is not
    // satisfied must be rejected. Header 0xF0 => script-credential stake reward account.
    byte[] scriptHash = filled(28, 0x77);
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xF0;
    System.arraycopy(scriptHash, 0, rewardAccount, 1, 28);
    NativeScript rscript =
        new NativeScript.Signature(filled(28, 0x66)); // requires a key never signed
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(output(1_000_000)),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(new Transaction.Withdrawal(rewardAccount, 0)));
    WitnessSet ws =
        new WitnessSet(List.of(), List.of(new WitnessSet.NativeScriptWitness(scriptHash, rscript)));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(tx, filled(50, 0), ws, filled(20, 0), null, true);
    assertThrows(
        ValidationException.class,
        () -> new LedgerValidator(utxoWith(spent, 1_000_000)).applyBlockTransaction(blockTx));
  }

  @Test
  void acceptsSatisfiedNativeRewardAccountScript() {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] scriptHash = filled(28, 0x77);
    byte[] rewardAccount = new byte[29];
    rewardAccount[0] = (byte) 0xF0;
    System.arraycopy(scriptHash, 0, rewardAccount, 1, 28);
    NativeScript rscript = new NativeScript.Signature(Blake2b.hash224(vkey)); // satisfied
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    // consumed = input 1_000_000 + withdrawals 500_000 == produced output 1_500_000 + fee 0
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(output(1_500_000)),
            0,
            500_000,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(new Transaction.Withdrawal(rewardAccount, 500_000)));
    WitnessSet ws =
        new WitnessSet(
            List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))),
            List.of(new WitnessSet.NativeScriptWitness(scriptHash, rscript)));
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_000_000));
    // #204: a fixture that validates a withdrawal must supply the account state it is judged
    // against — the withdrawal rule fails closed rather than silently skipping. This account is
    // registered with a 500_000 balance, which the 500_000-lovelace withdrawal above drains
    // exactly (E1: conservation sums the per-account entries, not the aggregate field).
    validator.setRewardAccounts(
        registeredAccounts(Map.of(Addresses.rewardAccountCredential(rewardAccount), 500_000L)));
    validator.applyBlockTransaction(
        new ConwayBlockBody.BlockTransaction(tx, filled(50, 0), ws, filled(20, 0), null, true));
    assertFalse(validator.contains(spent), "satisfied reward-account script: tx applied");
  }

  /**
   * A fixed {@link RewardAccountView} over {@code balances}: every listed credential is registered
   * with that balance, anything else is unregistered. Version is constant — these fixtures do not
   * exercise state transitions (see Regression_204 for those).
   */
  private static RewardAccountView registeredAccounts(Map<Credential, Long> balances) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(java.util.Collection<Credential> credentials) {
        java.util.Set<Credential> queried = new java.util.LinkedHashSet<>();
        Map<Credential, Long> resolved = new HashMap<>();
        for (Credential c : credentials) {
          if (c == null) {
            continue;
          }
          queried.add(c);
          Long b = balances.get(c);
          if (b != null) {
            resolved.put(c, b);
          }
        }
        return new Accounts(queried, resolved, 1L);
      }

      @Override
      public long accountsVersion() {
        return 1L;
      }
    };
  }

  // ---- TX-10: missing script witnesses (MissingScriptWitnessesUTXOW) -------

  @Test
  void rejectsMissingScriptWitnessForScriptLockedInput() {
    // TX-10: a script-locked input whose script is supplied neither in the witness set nor (since
    // there are no reference scripts) via a reference input must be rejected — the node raises
    // MissingScriptWitnessesUTXOW; pre-TX-10 bean deferred (accepted) it.
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx = new Transaction(txId, List.of(spent), List.of(output(900_000)), 100_000);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        spent, new UtxoEntry(1_000_000, Credential.scriptHash(filled(28, 0x44)), MultiAsset.EMPTY));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(50, 0), new WitnessSet(List.of()), filled(20, 0), null, true);
    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () -> new LedgerValidator(utxo).applyBlockTransaction(blockTx));
    assertTrue(ex.getMessage().contains("MissingScriptWitnessesUTXOW"), ex.getMessage());
  }

  @Test
  void rejectsMissingScriptWitnessForMintingPolicy() {
    // TX-10: minting under a policy with no provided script and no reference scripts is rejected.
    byte[] policyHash = filled(28, 0x99);
    AssetId minted = new AssetId(policyHash, new byte[] {'T', 'K'});
    Map<AssetId, BigInteger> mintMap = new HashMap<>();
    mintMap.put(minted, BigInteger.ONE);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(output(1_000_000)),
            0,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            new MultiAsset(mintMap));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(50, 0), new WitnessSet(List.of()), filled(20, 0), null, true);
    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () -> new LedgerValidator(utxoWith(spent, 1_000_000)).applyBlockTransaction(blockTx));
    assertTrue(ex.getMessage().contains("MissingScriptWitnessesUTXOW"), ex.getMessage());
  }

  /**
   * A tx with explicit script-credential certificates and a governance-actions flag (TX-9/TX-10).
   */
  private static Transaction txWith(
      byte[] txId,
      List<Transaction.Input> inputs,
      List<Transaction.Output> outputs,
      long fee,
      List<byte[]> certScriptHashes,
      boolean hasGovernanceActions) {
    return new Transaction(
        txId,
        inputs,
        outputs,
        fee,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(),
        certScriptHashes,
        hasGovernanceActions);
  }

  @Test
  void rejectsUnsatisfiedNativeCertificateScript() {
    // TX-9 (certifying): a script-credential certificate's native script must be satisfied.
    byte[] certHash = filled(28, 0x55);
    NativeScript script =
        new NativeScript.Signature(filled(28, 0x66)); // requires a key never signed
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx =
        txWith(txId, List.of(spent), List.of(output(1_000_000)), 0, List.of(certHash), false);
    WitnessSet ws =
        new WitnessSet(List.of(), List.of(new WitnessSet.NativeScriptWitness(certHash, script)));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(tx, filled(50, 0), ws, filled(20, 0), null, true);
    assertThrows(
        ValidationException.class,
        () -> new LedgerValidator(utxoWith(spent, 1_000_000)).applyBlockTransaction(blockTx));
  }

  @Test
  void acceptsSatisfiedNativeCertificateScript() {
    // TX-9 (certifying): a satisfied native cert script is present and valid; the tx applies.
    byte[] certHash = filled(28, 0x55);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {8});
    Transaction tx =
        txWith(txId, List.of(spent), List.of(output(1_000_000)), 0, List.of(certHash), false);
    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(new WitnessSet.NativeScriptWitness(certHash, new NativeScript.All(List.of()))));
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_000_000));
    validator.applyBlockTransaction(
        new ConwayBlockBody.BlockTransaction(tx, filled(50, 0), ws, filled(20, 0), null, true));
    assertFalse(validator.contains(spent), "satisfied certificate script: tx applied");
  }

  @Test
  void rejectsExtraneousScriptWitness() {
    // TX-10 (extraneous): a provided script that nothing in the tx needs is rejected
    // (ExtraneousScriptWitnessesUTXOW).
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx = new Transaction(txId, List.of(spent), List.of(output(1_000_000)), 0);
    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(
                new WitnessSet.NativeScriptWitness(
                    filled(28, 0xAA), new NativeScript.All(List.of()))));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(tx, filled(50, 0), ws, filled(20, 0), null, true);
    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () -> new LedgerValidator(utxoWith(spent, 1_000_000)).applyBlockTransaction(blockTx));
    assertTrue(ex.getMessage().contains("ExtraneousScriptWitnessesUTXOW"), ex.getMessage());
  }

  @Test
  void rejectsExtraneousScriptWitnessOnGovernanceTransaction() {
    // TX-10: the voting/proposing needs are now strictly decoded, so the extraneous check enforces
    // for governance txs too — a script that no governance (or other) need requires is rejected.
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx =
        txWith(txId, List.of(spent), List.of(output(1_000_000)), 0, List.of(), true); // governance
    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(
                new WitnessSet.NativeScriptWitness(
                    filled(28, 0xAA), new NativeScript.All(List.of()))));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(tx, filled(50, 0), ws, filled(20, 0), null, true);
    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () -> new LedgerValidator(utxoWith(spent, 1_000_000)).applyBlockTransaction(blockTx));
    assertTrue(ex.getMessage().contains("ExtraneousScriptWitnessesUTXOW"), ex.getMessage());
  }

  @Test
  void acceptsNeededGovernanceScriptWitness() {
    // TX-10: a governance tx that provides exactly the script a voter/proposal needs is accepted —
    // the strictly-decoded governance need (here modelled via requiredScriptWitnesses) makes the
    // provided script not-extraneous.
    byte[] voterScript = filled(28, 0xBB);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {8});
    Transaction tx =
        txWith(txId, List.of(spent), List.of(output(1_000_000)), 0, List.of(voterScript), true);
    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(
                new WitnessSet.NativeScriptWitness(voterScript, new NativeScript.All(List.of()))));
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_000_000));
    validator.applyBlockTransaction(
        new ConwayBlockBody.BlockTransaction(tx, filled(50, 0), ws, filled(20, 0), null, true));
    assertFalse(validator.contains(spent), "governance tx with the needed script applied");
  }

  // ---- GOV: proposal deposit + reward-account network (stateless GOV rule) -

  /** A governance tx submitting the given proposals (hasGovernanceActions = true). */
  private static Transaction txWithProposals(
      byte[] txId,
      List<Transaction.Input> inputs,
      List<Transaction.Output> outputs,
      long fee,
      List<Governance.ProposalProcedure> proposals) {
    return new Transaction(
        txId,
        inputs,
        outputs,
        fee,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        true,
        new Governance.TxGovernance(proposals, java.util.Map.of()));
  }

  @Test
  void acceptsProposalWithCorrectDepositAndConservation() {
    // govActionDeposit = 100; the proposal locks exactly that, and conservation balances
    // (in 1_000_000 == out 999_900 + fee 0 + deposit 100).
    ProtocolParams pp =
        new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 100); // govActionDeposit
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(
            100, filled(29, 0xE0), new Governance.GovAction.InfoAction());
    Transaction tx =
        txWithProposals(txId, List.of(spent), List.of(output(999_900)), 0, List.of(proposal));
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1_000_000), pp);
    validator.applyBlockTransaction(
        new ConwayBlockBody.BlockTransaction(
            tx, filled(50, 0), new WitnessSet(List.of()), filled(20, 0), null, true));
    assertFalse(validator.contains(spent), "valid proposal tx applied");
  }

  @Test
  void rejectsProposalWithWrongDeposit() {
    // govActionDeposit = 200, but the proposal locks 100 -> ProposalDepositIncorrect. Conservation
    // still balances (it accounts the declared deposit), so the GOV deposit check is what rejects.
    ProtocolParams pp = new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 200);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(
            100, filled(29, 0xE0), new Governance.GovAction.InfoAction());
    Transaction tx =
        txWithProposals(txId, List.of(spent), List.of(output(999_900)), 0, List.of(proposal));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(50, 0), new WitnessSet(List.of()), filled(20, 0), null, true);
    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () ->
                new LedgerValidator(utxoWith(spent, 1_000_000), pp).applyBlockTransaction(blockTx));
    assertTrue(ex.getMessage().contains("ProposalDepositIncorrect"), ex.getMessage());
  }

  @Test
  void rejectsProposalRewardAccountWrongNetwork() {
    // On a mainnet validator, a testnet (header low-nibble 0) proposal reward account is rejected
    // (ProposalProcedureNetworkIdMismatch). govActionDeposit unset (0) so only the network check
    // fires; the output is on mainnet so requireNetwork passes first.
    ProtocolParams pp = new ProtocolParams(0, 0);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction.Output mainnetOut =
        new Transaction.Output(filled(29, 0x61), Transaction.Value.ada(1000)); // network nibble 1
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(
            0, filled(29, 0xE0), new Governance.GovAction.InfoAction());
    Transaction tx =
        txWithProposals(txId, List.of(spent), List.of(mainnetOut), 0, List.of(proposal));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(50, 0), new WitnessSet(List.of()), filled(20, 0), null, true);
    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () -> new LedgerValidator(utxoWith(spent, 1000), pp, 1).applyBlockTransaction(blockTx));
    assertTrue(ex.getMessage().contains("ProposalProcedureNetworkIdMismatch"), ex.getMessage());
  }

  @Test
  void rejectsZeroTreasuryWithdrawal() {
    // A treasury-withdrawals action whose withdrawals sum to zero is rejected
    // (ZeroTreasuryWithdrawals).
    ProtocolParams pp = new ProtocolParams(0, 0); // govActionDeposit unset; networkId -1 below
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(
            0,
            filled(29, 0xE0),
            new Governance.GovAction.TreasuryWithdrawals(List.of(filled(29, 0xE0)), 0));
    Transaction tx =
        txWithProposals(txId, List.of(spent), List.of(output(1000)), 0, List.of(proposal));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(50, 0), new WitnessSet(List.of()), filled(20, 0), null, true);
    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () -> new LedgerValidator(utxoWith(spent, 1000), pp).applyBlockTransaction(blockTx));
    assertTrue(ex.getMessage().contains("ZeroTreasuryWithdrawals"), ex.getMessage());
  }

  @Test
  void rejectsTreasuryWithdrawalWrongNetwork() {
    // On a mainnet validator, a testnet treasury-withdrawal target is rejected
    // (TreasuryWithdrawalsNetworkIdMismatch). The proposal return account + output are mainnet so
    // the
    // earlier network checks pass first.
    ProtocolParams pp = new ProtocolParams(0, 0);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction.Output mainnetOut =
        new Transaction.Output(filled(29, 0x61), Transaction.Value.ada(1000));
    byte[] mainnetReturn = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x01);
    mainnetReturn[0] = (byte) 0xE1; // a key account address, mainnet (network bit 1)
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(
            0,
            mainnetReturn, // mainnet proposal return account
            new Governance.GovAction.TreasuryWithdrawals(
                List.of(filled(29, 0xE0)), 1000)); // testnet
    Transaction tx =
        txWithProposals(txId, List.of(spent), List.of(mainnetOut), 0, List.of(proposal));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(50, 0), new WitnessSet(List.of()), filled(20, 0), null, true);
    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () -> new LedgerValidator(utxoWith(spent, 1000), pp, 1).applyBlockTransaction(blockTx));
    assertTrue(ex.getMessage().contains("TreasuryWithdrawalsNetworkIdMismatch"), ex.getMessage());
  }

  @Test
  void acceptsValidTreasuryWithdrawal() {
    // A positive-sum, correct-network treasury withdrawal is accepted (the withdrawal amount is
    // paid
    // from the treasury at enactment, not from this tx, so it does not enter conservation).
    ProtocolParams pp = new ProtocolParams(0, 0);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {8});
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(
            0,
            filled(29, 0xE0),
            new Governance.GovAction.TreasuryWithdrawals(List.of(filled(29, 0xE0)), 5_000_000));
    Transaction tx =
        txWithProposals(txId, List.of(spent), List.of(output(1000)), 0, List.of(proposal));
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1000), pp);
    validator.applyBlockTransaction(
        new ConwayBlockBody.BlockTransaction(
            tx, filled(50, 0), new WitnessSet(List.of()), filled(20, 0), null, true));
    assertFalse(validator.contains(spent), "valid treasury-withdrawal proposal applied");
  }

  // ---- GOV: DisallowedVoters (role x action, resolved via the gov-action resolver) ---------

  /** A governance tx casting the given votes (hasGovernanceActions = true, no proposals). */
  private static Transaction txWithVotes(
      byte[] txId,
      List<Transaction.Input> inputs,
      List<Transaction.Output> outputs,
      Map<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> votes) {
    return new Transaction(
        txId,
        inputs,
        outputs,
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of(),
        List.of(),
        true,
        new Governance.TxGovernance(List.of(), votes));
  }

  /** A resolver that maps the single {@code actionId} to {@code action} (else unknown). */
  private static java.util.function.Function<
          Governance.GovActionId, java.util.Optional<Governance.GovAction>>
      resolverOf(Governance.GovActionId actionId, Governance.GovAction action) {
    return id -> id.equals(actionId) ? java.util.Optional.of(action) : java.util.Optional.empty();
  }

  @Test
  void rejectsDisallowedSpoVoteOnTreasuryWithdrawal() {
    // A stake pool may not vote on a TreasuryWithdrawals action (DisallowedVoters).
    Governance.GovActionId actionId = new Governance.GovActionId(filled(32, 0x09), 0);
    Governance.Voter spo = new Governance.Voter(Governance.Role.POOL_KEY, MempoolTxs.keyHash(0xAA));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx =
        txWithVotes(
            txId,
            List.of(spent),
            List.of(output(1000)),
            Map.of(spo, Map.of(actionId, Governance.Vote.YES)));
    var resolver = resolverOf(actionId, new Governance.GovAction.TreasuryWithdrawals());
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(50, 0), MempoolTxs.voterSignatures(tx), filled(20, 0), null, true);
    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () ->
                new LedgerValidator(utxoWith(spent, 1000), null, -1, resolver)
                    .applyBlockTransaction(blockTx));
    assertTrue(ex.getMessage().contains("DisallowedVoters"), ex.getMessage());
  }

  @Test
  void rejectsDisallowedCommitteeVoteOnNoConfidence() {
    // The constitutional committee may not vote on a NoConfidence action (DisallowedVoters).
    Governance.GovActionId actionId = new Governance.GovActionId(filled(32, 0x09), 0);
    Governance.Voter cc =
        new Governance.Voter(Governance.Role.CC_HOT_KEY, MempoolTxs.keyHash(0xBB));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx =
        txWithVotes(
            txId,
            List.of(spent),
            List.of(output(1000)),
            Map.of(cc, Map.of(actionId, Governance.Vote.NO)));
    var resolver =
        resolverOf(actionId, new Governance.GovAction.NoConfidence(java.util.Optional.empty()));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(50, 0), MempoolTxs.voterSignatures(tx), filled(20, 0), null, true);
    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () ->
                new LedgerValidator(utxoWith(spent, 1000), null, -1, resolver)
                    .applyBlockTransaction(blockTx));
    assertTrue(ex.getMessage().contains("DisallowedVoters"), ex.getMessage());
  }

  @Test
  void acceptsDRepVoteOnAnyResolvedAction() {
    // DReps may vote on every action — even NoConfidence — so a resolved DRep vote is accepted.
    Governance.GovActionId actionId = new Governance.GovActionId(filled(32, 0x09), 0);
    Governance.Voter drep =
        new Governance.Voter(Governance.Role.DREP_KEY, MempoolTxs.keyHash(0xCC));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {8});
    Transaction tx =
        txWithVotes(
            txId,
            List.of(spent),
            List.of(output(1000)),
            Map.of(drep, Map.of(actionId, Governance.Vote.YES)));
    var resolver =
        resolverOf(actionId, new Governance.GovAction.NoConfidence(java.util.Optional.empty()));
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1000), null, -1, resolver);
    validator.applyBlockTransaction(
        new ConwayBlockBody.BlockTransaction(
            tx, filled(50, 0), MempoolTxs.voterSignatures(tx), filled(20, 0), null, true));
    assertFalse(validator.contains(spent), "DRep vote on any action is allowed");
  }

  @Test
  void defersVoteOnUnresolvedAction() {
    // A vote on an action bean cannot resolve (no resolver / not tabled) is deferred, not rejected
    // —
    // bean does not make the GovActionsDoNotExist judgement, so an incomplete view never
    // false-rejects.
    Governance.GovActionId actionId = new Governance.GovActionId(filled(32, 0x09), 0);
    Governance.Voter spo = new Governance.Voter(Governance.Role.POOL_KEY, MempoolTxs.keyHash(0xAA));
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx =
        txWithVotes(
            txId,
            List.of(spent),
            List.of(output(1000)),
            Map.of(spo, Map.of(actionId, Governance.Vote.YES)));
    // Default constructor: no resolver, so the action is unknown -> the vote check defers.
    LedgerValidator validator = new LedgerValidator(utxoWith(spent, 1000));
    validator.applyBlockTransaction(
        new ConwayBlockBody.BlockTransaction(
            tx, filled(50, 0), MempoolTxs.voterSignatures(tx), filled(20, 0), null, true));
    assertFalse(validator.contains(spent), "vote on an unresolved action is deferred (applied)");
  }

  @Test
  void requiresCertificateAndWithdrawalKeyWitnesses() {
    // H-2: a tx whose withdrawal/cert/pool-owner authorizer is a key credential must carry that
    // signature. The spent input has no credential (no vkey of its own and no script to provide),
    // so the required-key witness is the sole thing gating the tx.
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {9});
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] authorizer = Blake2b.hash224(vkey); // the reward-account / certificate key-hash
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(),
            1_000_000, // fee == input, so value conserves once the witness check passes
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(authorizer),
            List.of());
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(1_000_000)); // no payment credential: no input witness/script

    assertThrows(
        ValidationException.class,
        () ->
            new LedgerValidator(new HashMap<>(utxo))
                .applyTransaction(tx, new WitnessSet(List.of())),
        "missing the authorizer's signature must be rejected (the H-2 bypass is closed)");

    WitnessSet ws =
        new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))));
    new LedgerValidator(new HashMap<>(utxo)).applyTransaction(tx, ws); // with it, the tx applies
  }

  @Test
  void conservesMultiAssetTransfer() {
    AssetId asset = new AssetId(filled(28, 0x0A), new byte[] {0x42});
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction.Output out =
        new Transaction.Output(
            com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00),
            new Transaction.Value(900_000, new MultiAsset(Map.of(asset, BigInteger.valueOf(100)))));
    Transaction tx = new Transaction(txId, List.of(spent), List.of(out), 100_000);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        spent,
        new UtxoEntry(1_000_000, null, new MultiAsset(Map.of(asset, BigInteger.valueOf(100)))));
    // ADA: 1_000_000 == 900_000 + 100_000; asset: out 100 - in 100 == 0 mint.
    new LedgerValidator(utxo).applyTransaction(tx, new WitnessSet(List.of()));
  }

  @Test
  void mintsMultiAsset() {
    AssetId asset = new AssetId(filled(28, 0x0A), new byte[] {0x42});
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction.Output out =
        new Transaction.Output(
            com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00),
            new Transaction.Value(900_000, new MultiAsset(Map.of(asset, BigInteger.valueOf(50)))));
    // mint 50 of the asset: out 50 - in 0 == mint 50.
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(out),
            100_000,
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            new MultiAsset(Map.of(asset, BigInteger.valueOf(50))));

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(1_000_000)); // no input assets
    // TX-9/TX-10: the mint policy's native script must be present and satisfied; All([]) is
    // vacuously satisfied and supplies the required minting-policy witness.
    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(
                new WitnessSet.NativeScriptWitness(
                    filled(28, 0x0A), new NativeScript.All(List.of()))));
    new LedgerValidator(utxo).applyTransaction(tx, ws);
  }

  @Test
  void rejectsUnbalancedMultiAsset() {
    AssetId asset = new AssetId(filled(28, 0x0A), new byte[] {0x42});
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    // output has 100 of the asset, but the input has none and there is no mint.
    Transaction.Output out =
        new Transaction.Output(
            com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00),
            new Transaction.Value(900_000, new MultiAsset(Map.of(asset, BigInteger.valueOf(100)))));
    Transaction tx = new Transaction(txId, List.of(spent), List.of(out), 100_000);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(spent, UtxoEntry.ofCoin(1_000_000)); // ADA conserves, asset does not
    assertThrows(
        ValidationException.class,
        () -> new LedgerValidator(utxo).applyTransaction(tx, new WitnessSet(List.of())));
  }

  @Test
  void enforcesMinFeeOnInvalidTransactions() {
    // feesOK is unconditional: a phase-2-failed (is_valid=false) tx whose fee is below the min-fee
    // is rejected before its collateral is collected (M-4).
    ProtocolParams pp = new ProtocolParams(44, 155_381);
    Transaction.Input regular = new Transaction.Input(filled(32, 0x01), 0);
    Transaction.Input collateralIn = new Transaction.Input(filled(32, 0x02), 0);
    byte[] txId = Blake2b.hash256(new byte[] {9});
    Transaction.Collateral collateral = new Transaction.Collateral(List.of(collateralIn), null, 0);
    Transaction tx =
        new Transaction(
            txId, List.of(regular), List.of(), 1_000, 0, 0, Certificates.NONE, collateral);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(50, 0), witnessFor(txId), filled(20, 0), null, false);
    Map<Transaction.Input, UtxoEntry> utxo = utxoWith(collateralIn, 5_000_000);
    assertThrows(
        ValidationException.class,
        () -> new LedgerValidator(utxo, pp).applyBlockTransaction(blockTx),
        "an invalid tx underpaying the min-fee must be rejected");
  }

  @Test
  void rejectsNonAdaOnlyCollateral() {
    // feesOK requires collateral to be ada-only (M-4): a multi-asset collateral input is rejected.
    AssetId asset = new AssetId(filled(28, 0x0A), new byte[] {0x42});
    Transaction.Input regular = new Transaction.Input(filled(32, 0x01), 0);
    Transaction.Input collateralIn = new Transaction.Input(filled(32, 0x02), 0);
    byte[] txId = Blake2b.hash256(new byte[] {9});
    Transaction.Collateral collateral = new Transaction.Collateral(List.of(collateralIn), null, 0);
    Transaction tx =
        new Transaction(txId, List.of(regular), List.of(), 0, 0, 0, Certificates.NONE, collateral);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), witnessFor(txId), filled(10, 0), null, false);
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        collateralIn,
        new UtxoEntry(5_000_000, null, new MultiAsset(Map.of(asset, BigInteger.valueOf(7)))));
    assertThrows(
        ValidationException.class,
        () -> new LedgerValidator(utxo).applyBlockTransaction(blockTx),
        "non-ada-only collateral must be rejected");
  }

  @Test
  void rejectsInsufficientCollateral() {
    // collateralPercentage = 150%: collateral must cover 1.5 × minFee. With minFeeB = 1_000_000 and
    // minFeeA = 0, minFee = 1_000_000, so the collateral collected must be ≥ 1_500_000 (M-4).
    ProtocolParams pp = new ProtocolParams(0, 1_000_000, 0, 0, 0, 0, Ratio.ZERO, 150);
    Transaction.Input regular = new Transaction.Input(filled(32, 0x01), 0);
    Transaction.Input collateralIn = new Transaction.Input(filled(32, 0x02), 0);
    byte[] txId = Blake2b.hash256(new byte[] {9});
    Transaction.Collateral collateral = new Transaction.Collateral(List.of(collateralIn), null, 0);
    Transaction tx =
        new Transaction(
            txId, List.of(regular), List.of(), 1_000_000, 0, 0, Certificates.NONE, collateral);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), witnessFor(txId), filled(10, 0), null, false);

    // AR4-03: the regular input must exist in the UTxO (bad-inputs is unconditional upstream),
    // else the tx is rejected for a missing input before the collateral-sufficiency check.
    // Owner approval 2026-10-01 (WS65 pinned defaults): INVALID_TX_RULES now enforces value
    // conservation on the chain-invalid branch by default, so `regular`'s coin must balance
    // against the tx's declared fee (1_000_000) with no outputs — it used to be an arbitrary
    // 10_000_000, irrelevant while that rule was count-only. The collateral-sufficiency intent
    // this test exercises is unaffected: only `collateralIn`'s value (varied below) controls it.
    java.util.function.LongFunction<Map<Transaction.Input, UtxoEntry>> utxo =
        col -> {
          Map<Transaction.Input, UtxoEntry> u = new HashMap<>();
          u.put(regular, UtxoEntry.ofCoin(1_000_000));
          u.put(collateralIn, UtxoEntry.ofCoin(col));
          return u;
        };
    // 1_000_000 collateral covers only minFee, not 1.5 × minFee → rejected.
    assertThrows(
        ValidationException.class,
        () -> new LedgerValidator(utxo.apply(1_000_000), pp).applyBlockTransaction(blockTx));
    // 2_000_000 collateral (≥ 1.5 × minFee) is sufficient → applies.
    new LedgerValidator(utxo.apply(2_000_000), pp).applyBlockTransaction(blockTx);
  }

  @Test
  void appliesInvalidTransactionViaCollateral() {
    // A phase-2-failed tx consumes its collateral, not its regular inputs, and
    // produces the collateral return at TxIx = number of regular outputs.
    Transaction.Input regular = new Transaction.Input(filled(32, 0x01), 0);
    Transaction.Input collateralIn = new Transaction.Input(filled(32, 0x02), 0);
    byte[] txId = Blake2b.hash256(new byte[] {9});
    Transaction.Output colReturn =
        new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(3_000_000));
    // Σ collateral 5_000_000 == return 3_000_000 + total 2_000_000.
    Transaction.Collateral collateral =
        new Transaction.Collateral(List.of(collateralIn), colReturn, 2_000_000);
    Transaction tx =
        new Transaction(
            txId,
            List.of(regular),
            List.of(output(10_000_000)),
            170_000,
            0,
            0,
            Certificates.NONE,
            collateral);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(50, 0), witnessFor(txId), filled(20, 0), null, false);

    Map<Transaction.Input, UtxoEntry> utxo = utxoWith(regular, 10_170_000);
    utxo.put(collateralIn, UtxoEntry.ofCoin(5_000_000L));
    LedgerValidator validator = new LedgerValidator(utxo);
    validator.applyBlockTransaction(blockTx);

    assertFalse(validator.contains(collateralIn), "collateral input must be spent");
    assertTrue(validator.contains(regular), "regular input must be untouched on phase-2 failure");
    assertFalse(
        validator.contains(new Transaction.Input(txId, 0)), "no regular output is produced");
    assertTrue(
        validator.contains(new Transaction.Input(txId, 1)),
        "collateral return is produced at index = number of regular outputs");
  }

  @Test
  void rejectsInvalidTransactionWithoutCollateral() {
    byte[] txId = Blake2b.hash256(new byte[] {9});
    Transaction tx = new Transaction(txId, List.of(), List.of(), 0);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), witnessFor(txId), filled(10, 0), null, false);
    assertThrows(
        ValidationException.class,
        () -> new LedgerValidator(new HashMap<>()).applyBlockTransaction(blockTx));
  }

  @Test
  void rejectsUnbalancedCollateral() {
    Transaction.Input collateralIn = new Transaction.Input(filled(32, 0x02), 0);
    byte[] txId = Blake2b.hash256(new byte[] {9});
    Transaction.Output colReturn =
        new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00), Transaction.Value.ada(3_000_000));
    // Σ collateral 5_000_000 != return 3_000_000 + total 1_000_000.
    Transaction.Collateral collateral =
        new Transaction.Collateral(List.of(collateralIn), colReturn, 1_000_000);
    Transaction tx =
        new Transaction(txId, List.of(), List.of(), 0, 0, 0, Certificates.NONE, collateral);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), witnessFor(txId), filled(10, 0), null, false);
    assertThrows(
        ValidationException.class,
        () ->
            new LedgerValidator(utxoWith(collateralIn, 5_000_000)).applyBlockTransaction(blockTx));
  }

  // ---- TX-8: UTXO-rule size / budget limits -------------------------------

  @Test
  void rejectsOutputValueExceedingMaxValueSize() {
    // maxValueSize = 30 bytes; a single-asset value canonically serializes to ~36 bytes (> 30).
    ProtocolParams pp = new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 30, 0, 0, 0);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Map<AssetId, BigInteger> q = new HashMap<>();
    q.put(new AssetId(filled(28, 0xAB), new byte[0]), BigInteger.valueOf(1));
    Transaction.Value value = new Transaction.Value(1_000_000, new MultiAsset(q));
    int wire = MaryValueEncoder.encodedSize(value); // genuine canonical size, > 30
    Transaction.Output big = new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), value, 0, wire);
    Transaction tx = new Transaction(txId, List.of(spent), List.of(big), 0);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () ->
                new LedgerValidator(utxoWith(spent, 1_000_000), pp).applyBlockTransaction(blockTx));
    assertTrue(ex.getMessage().contains("OutputTooBigUTxO"), ex.getMessage());
  }

  @Test
  void acceptsOutputValueWithinMaxValueSize() {
    ProtocolParams pp = new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 5000, 0, 0, 0);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {8});
    // A small value (100 bytes) on a script-locked output (no vkey witness needed); conserves 1000.
    Transaction.Output small =
        new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(1000), 0, 100);
    Transaction tx = new Transaction(txId, List.of(spent), List.of(small), 0);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
    // The full apply path runs to completion: the size check is the no-op of interest.
    new LedgerValidator(utxoWith(spent, 1000), pp).applyBlockTransaction(blockTx);
  }

  @Test
  void acceptsValueWithinCanonicalLimitDespiteLargerWireSize() {
    // The recorded wire size (6000) exceeds maxValueSize, but the value is ada-only — its canonical
    // serialization is a handful of bytes, so node accepts it and so must we. This is the
    // wire-vs-canonical gap MaryValueEncoder closes: re-encode at the boundary rather than
    // over-reject on the inflated wire size.
    ProtocolParams pp = new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 5000, 0, 0, 0);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {8});
    Transaction.Output out =
        new Transaction.Output(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10), Transaction.Value.ada(1000), 0, 6000);
    Transaction tx = new Transaction(txId, List.of(spent), List.of(out), 0);
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
    // No throw: 6000 > maxValueSize on the wire, but the canonical ada-only value is ~6 bytes.
    new LedgerValidator(utxoWith(spent, 1000), pp).applyBlockTransaction(blockTx);
  }

  @Test
  void rejectsTooManyCollateralInputs() {
    // maxCollateralInputs = 3.
    ProtocolParams pp = new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 3, 0, 0);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {9});
    List<Transaction.Input> col =
        List.of(
            new Transaction.Input(filled(32, 0xC0), 0),
            new Transaction.Input(filled(32, 0xC1), 0),
            new Transaction.Input(filled(32, 0xC2), 0),
            new Transaction.Input(filled(32, 0xC3), 0)); // 4 > maxCollateralInputs 3
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(output(1000)),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(col, null, 0));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(
            tx, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () -> new LedgerValidator(utxoWith(spent, 1000), pp).applyBlockTransaction(blockTx));
    assertTrue(ex.getMessage().contains("TooManyCollateralInputs"), ex.getMessage());
  }

  @Test
  void rejectsExecutionUnitsExceedingMaxTxExUnits() {
    // maxTxExUnits memory = 1000 (steps unconstrained).
    ProtocolParams pp = new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 1000, 0);
    Transaction.Input spent = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {10});
    Transaction tx = new Transaction(txId, List.of(spent), List.of(output(1000)), 0);
    // Two redeemers summing 1200 mem > maxTxExUnitsMem 1000.
    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], new byte[0], 600, 0),
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND, 1, new byte[0], new byte[0], 600, 0)));
    ConwayBlockBody.BlockTransaction blockTx =
        new ConwayBlockBody.BlockTransaction(tx, filled(10, 0), ws, filled(10, 0), null, true);
    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () -> new LedgerValidator(utxoWith(spent, 1000), pp).applyBlockTransaction(blockTx));
    assertTrue(ex.getMessage().contains("ExUnitsTooBigUTxO"), ex.getMessage());
  }
}
