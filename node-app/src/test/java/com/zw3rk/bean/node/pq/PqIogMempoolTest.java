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
package com.zw3rk.bean.node.pq;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqSignatures;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.PqWitnessValidator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.node.wallet.PqWalletKeys;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * IOG-profile transaction admission end to end: a raw ML-DSA-44-witnessed transaction applies
 * under an IOG-configured {@link LedgerValidator} and is admitted by the relaxed mempool,
 * while classical Ed25519 and CIP-0206-object witnesses are legacy-refused under IOG (and the
 * raw witness is refused when the IOG decode arm / gate is absent).
 */
final class PqIogMempoolTest {

  private static byte[] seed32(byte fill) {
    byte[] s = new byte[32];
    java.util.Arrays.fill(s, fill);
    return s;
  }

  @AfterEach
  void disarmDecode() {
    PqWitnessValidator.armIogDecode(false);
  }

  @Test
  void iogRawWitnessAppliesAndAdmitsClassicalAndObjectFormsRefused() {
    PqConfig iog = PqConfig.iogEnabled(seed32((byte) 0x51), 0);
    byte[] paySeed = seed32((byte) 0x21);
    byte[] rawPk = PqSignatures.publicKey(PqAlgId.ML_DSA_44, paySeed);
    byte[] paymentHash = Blake2b.hash224(rawPk);
    byte[] addr = new byte[29];
    addr[0] = 0x60; // enterprise, testnet
    System.arraycopy(paymentHash, 0, addr, 1, 28);
    Transaction.Input spent = new Transaction.Input(seed32((byte) 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(new Transaction.Output(addr, Transaction.Value.ada(1_000_000))),
            170_000);
    // applyTransaction consumes the UTxO map entry, so each validator gets a fresh copy.
    java.util.function.Supplier<Map<Transaction.Input, UtxoEntry>> freshUtxo =
        () -> {
          Map<Transaction.Input, UtxoEntry> m = new HashMap<>();
          m.put(spent, new UtxoEntry(1_170_000, Credential.keyHash(paymentHash), MultiAsset.EMPTY));
          return m;
        };

    // Raw ML-DSA-44 witness under the IOG validator: applies.
    byte[] rawSig = PqSignatures.sign(PqAlgId.ML_DSA_44, paySeed, txId);
    WitnessSet rawWitnesses =
        new WitnessSet(List.of(new WitnessSet.VkeyWitness(rawPk, rawSig)));
    LedgerValidator iogValidator = new LedgerValidator(freshUtxo.get());
    iogValidator.setPqConfig(iog);
    iogValidator.applyTransaction(tx, rawWitnesses);
    assertFalse(iogValidator.contains(spent), "raw IOG-witnessed tx must apply");

    // Classical Ed25519 witness under IOG: legacy-refused.
    byte[] edSeed = seed32((byte) 0x42);
    WitnessSet classical =
        new WitnessSet(
            List.of(
                new WitnessSet.VkeyWitness(
                    Ed25519.derivePublicKey(edSeed), Ed25519.sign(edSeed, txId))));
    LedgerValidator iogValidator2 = new LedgerValidator(freshUtxo.get());
    iogValidator2.setPqConfig(iog);
    ValidationException legacy =
        assertThrows(ValidationException.class, () -> iogValidator2.applyTransaction(tx, classical));
    assertTrue(legacy.getMessage().contains(PqConfig.ERR_LEGACY_REJECTED.getMessage()), legacy.getMessage());

    // CIP-0206 object witness under IOG: legacy-refused (the IOG profile is raw-only).
    PqWalletKeys.SigSkey objectKey =
        PqWalletKeys.sigKey(PqAlgId.ML_DSA_44, PqWalletKeys.KIND_PAYMENT, paySeed);
    byte[][] objectWitness = PqWalletKeys.signTxHash(objectKey, txId);
    WitnessSet objectWitnesses =
        new WitnessSet(List.of(new WitnessSet.VkeyWitness(objectWitness[0], objectWitness[1])));
    LedgerValidator iogValidator3 = new LedgerValidator(freshUtxo.get());
    iogValidator3.setPqConfig(iog);
    ValidationException objectRefusal =
        assertThrows(ValidationException.class, () -> iogValidator3.applyTransaction(tx, objectWitnesses));
    assertTrue(
        objectRefusal.getMessage().contains(PqConfig.ERR_LEGACY_REJECTED.getMessage()),
        objectRefusal.getMessage());

    // Raw witness under a Dingo-configured validator: legacy-refused (profiles are isolated).
    LedgerValidator dingoValidator = new LedgerValidator(freshUtxo.get());
    dingoValidator.setPqConfig(new PqConfig(true, seed32((byte) 0x51), PqAlgId.SUM6_KES_FN_DSA_512, false));
    ValidationException dingoRefusal =
        assertThrows(ValidationException.class, () -> dingoValidator.applyTransaction(tx, rawWitnesses));
    assertTrue(
        dingoRefusal.getMessage().contains(PqConfig.ERR_LEGACY_REJECTED.getMessage()),
        dingoRefusal.getMessage());
  }

  @Test
  void relaxedMempoolAdmitsRawIogTxWhenGateAndDecodeArmed() {
    PqConfig iog = PqConfig.iogEnabled(seed32((byte) 0x51), 0);
    byte[] paySeed = seed32((byte) 0x21);
    byte[] rawPk = PqSignatures.publicKey(PqAlgId.ML_DSA_44, paySeed);
    byte[] paymentHash = Blake2b.hash224(rawPk);
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentHash, 0, addr, 1, 28);
    Transaction.Input spent = new Transaction.Input(seed32((byte) 0x01), 0);
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(spent.txId())
            .writeUInt(spent.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr)
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeUInt(170_000)
            .toByteArray();
    byte[] txId = Blake2b.hash256(rawBody);
    byte[] rawSig = PqSignatures.sign(PqAlgId.ML_DSA_44, paySeed, txId);
    byte[] rawWits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(rawPk)
            .writeBytes(rawSig)
            .toByteArray();
    byte[] txCbor =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(rawBody)
            .writeEncoded(rawWits)
            .writeBool(true)
            .writeNull()
            .toByteArray();

    // Without the decode arm the raw sizes are refused at decode, exactly as before IOG.
    Mempool disarmed = Mempool.witnessesValid(1 << 20);
    disarmed.setPqConfig(iog);
    assertTrue(
        disarmed.admit(txCbor) instanceof Mempool.Rejected,
        "raw IOG tx must be refused while the IOG decode arm is off");

    PqWitnessValidator.armIogDecode(true);
    Mempool gated = Mempool.witnessesValid(1 << 20);
    gated.setPqConfig(iog);
    assertTrue(
        gated.admit(txCbor) instanceof Mempool.Accepted,
        "raw IOG-witnessed tx must be admitted on an IOG network");
    assertEquals(1, gated.size());
  }
}
