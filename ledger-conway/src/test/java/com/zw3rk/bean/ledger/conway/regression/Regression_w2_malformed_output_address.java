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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression test for DEF-03 / W-2: Output addresses must be structurally validated at output
 * creation (mempool admission and block validation), rejecting {@link
 * Addresses.PaymentAddress.Malformed}, independent of the bootstrap witness enforcement flag.
 */
final class Regression_w2_malformed_output_address {

  private static final byte[] SEED = new byte[32];

  static {
    Arrays.fill(SEED, (byte) 0x12);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] validEnterpriseAddress() {
    byte[] addr = new byte[29];
    addr[0] = 0x60; // Enterprise testnet (type 6, net 0)
    Arrays.fill(addr, 1, 29, (byte) 0xAA);
    return addr;
  }

  private static byte[] validBaseAddress() {
    byte[] addr = new byte[57];
    addr[0] = 0x00; // Base testnet (type 0, net 0)
    Arrays.fill(addr, 1, 29, (byte) 0xAA);
    Arrays.fill(addr, 29, 57, (byte) 0xBB);
    return addr;
  }

  private static WitnessSet witnessFor(byte[] txId) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    return new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, txId))));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx, WitnessSet ws) {
    return new ConwayBlockBody.BlockTransaction(tx, filled(20, 0), ws, filled(10, 0), null, true);
  }

  @Test
  void validOutputsAreAcceptedAtAdmissionAndBlockValidation() {
    byte[] keyHash = Blake2b.hash224(Ed25519.derivePublicKey(SEED));
    Transaction.Input input = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {1, 2, 3});

    Transaction.Output validOut1 =
        new Transaction.Output(validEnterpriseAddress(), Transaction.Value.ada(1_000_000));
    Transaction.Output validOut2 =
        new Transaction.Output(validBaseAddress(), Transaction.Value.ada(1_000_000));

    Transaction tx =
        new Transaction(
            txId,
            List.of(input),
            List.of(validOut1, validOut2),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(), null, 0));

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, new UtxoEntry(2_000_000, Credential.keyHash(keyHash), MultiAsset.EMPTY));

    WitnessSet ws = witnessFor(txId);
    LedgerValidator validator = new LedgerValidator(utxo, null, 0);
    assertDoesNotThrow(() -> validator.applyTransaction(tx, ws));
  }

  @Test
  void malformedShortAddressRejectedAtAdmission() {
    byte[] keyHash = Blake2b.hash224(Ed25519.derivePublicKey(SEED));
    Transaction.Input input = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {1, 2, 4});

    byte[] malformedShort = new byte[] {0x00, 1, 2};
    Transaction.Output badOut =
        new Transaction.Output(malformedShort, Transaction.Value.ada(1_000_000));

    Transaction tx =
        new Transaction(
            txId,
            List.of(input),
            List.of(badOut),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(), null, 0));

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, new UtxoEntry(1_000_000, Credential.keyHash(keyHash), MultiAsset.EMPTY));

    WitnessSet ws = witnessFor(txId);
    LedgerValidator validator = new LedgerValidator(utxo, null, 0);
    ValidationException err =
        assertThrows(ValidationException.class, () -> validator.applyTransaction(tx, ws));
    assertTrue(err.getMessage().contains("malformed output address"), err.getMessage());
  }

  @Test
  void malformedShortAddressRejectedAtBlockValidation() {
    byte[] keyHash = Blake2b.hash224(Ed25519.derivePublicKey(SEED));
    Transaction.Input input = new Transaction.Input(filled(32, 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {1, 2, 5});

    byte[] malformedShort = new byte[] {0x00, 1, 2};
    Transaction.Output badOut =
        new Transaction.Output(malformedShort, Transaction.Value.ada(1_000_000));

    Transaction tx =
        new Transaction(
            txId,
            List.of(input),
            List.of(badOut),
            0,
            0,
            0,
            Certificates.NONE,
            new Transaction.Collateral(List.of(), null, 0));

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, new UtxoEntry(1_000_000, Credential.keyHash(keyHash), MultiAsset.EMPTY));

    WitnessSet ws = witnessFor(txId);
    LedgerValidator validator = new LedgerValidator(utxo, null, 0);
    ValidationException err =
        assertThrows(
            ValidationException.class, () -> validator.applyBlockTransaction(blockTx(tx, ws)));
    assertTrue(err.getMessage().contains("malformed output address"), err.getMessage());
  }

  @Test
  void malformedCollateralReturnAddressRejectedAtAdmission() {
    byte[] keyHash = Blake2b.hash224(Ed25519.derivePublicKey(SEED));
    Transaction.Input regularIn = new Transaction.Input(filled(32, 0x01), 0);
    Transaction.Input collateralIn = new Transaction.Input(filled(32, 0x02), 0);
    byte[] txId = Blake2b.hash256(new byte[] {1, 2, 6});

    byte[] malformedShort = new byte[] {(byte) 0x82};
    Transaction.Output retOut =
        new Transaction.Output(malformedShort, Transaction.Value.ada(1_000_000));
    Transaction.Collateral collateral =
        new Transaction.Collateral(List.of(collateralIn), retOut, 2_000_000, true);

    Transaction.Output validOut =
        new Transaction.Output(validEnterpriseAddress(), Transaction.Value.ada(1_000_000));

    Transaction tx =
        new Transaction(
            txId, List.of(regularIn), List.of(validOut), 0, 0, 0, Certificates.NONE, collateral);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(regularIn, new UtxoEntry(1_000_000, Credential.keyHash(keyHash), MultiAsset.EMPTY));
    utxo.put(collateralIn, new UtxoEntry(3_000_000, Credential.keyHash(keyHash), MultiAsset.EMPTY));

    WitnessSet ws = witnessFor(txId);
    LedgerValidator validator = new LedgerValidator(utxo, null, 0);
    ValidationException err =
        assertThrows(ValidationException.class, () -> validator.applyTransaction(tx, ws));
    assertTrue(err.getMessage().contains("malformed collateral return address"), err.getMessage());
  }

  @Test
  void malformedCollateralReturnAddressRejectedAtBlockValidation() {
    byte[] keyHash = Blake2b.hash224(Ed25519.derivePublicKey(SEED));
    Transaction.Input regularIn = new Transaction.Input(filled(32, 0x01), 0);
    Transaction.Input collateralIn = new Transaction.Input(filled(32, 0x02), 0);
    byte[] txId = Blake2b.hash256(new byte[] {1, 2, 7});

    byte[] malformedShort = new byte[] {(byte) 0x82};
    Transaction.Output retOut =
        new Transaction.Output(malformedShort, Transaction.Value.ada(1_000_000));
    Transaction.Collateral collateral =
        new Transaction.Collateral(List.of(collateralIn), retOut, 2_000_000, true);

    Transaction.Output validOut =
        new Transaction.Output(validEnterpriseAddress(), Transaction.Value.ada(1_000_000));

    Transaction tx =
        new Transaction(
            txId, List.of(regularIn), List.of(validOut), 0, 0, 0, Certificates.NONE, collateral);

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(regularIn, new UtxoEntry(1_000_000, Credential.keyHash(keyHash), MultiAsset.EMPTY));
    utxo.put(collateralIn, new UtxoEntry(3_000_000, Credential.keyHash(keyHash), MultiAsset.EMPTY));

    WitnessSet ws = witnessFor(txId);
    LedgerValidator validator = new LedgerValidator(utxo, null, 0);
    ValidationException err =
        assertThrows(
            ValidationException.class, () -> validator.applyBlockTransaction(blockTx(tx, ws)));
    assertTrue(err.getMessage().contains("malformed collateral return address"), err.getMessage());
  }
}
