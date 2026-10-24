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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayTx;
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
import java.util.zip.CRC32;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * NDC-5 (g): the two bootstrap-witness failures a stock node reports from UTXOW are structured.
 *
 * <ul>
 *   <li>a bootstrap witness whose signature does not verify is {@code InvalidWitnessesUTXOW}
 *       carrying the witness's verification key ({@code bwKey}; Shelley {@code Rules/Utxow.hs}
 *       :402-418 at {@code a8202cd7f3});
 *   <li>a Byron input whose address root no witness supplies is {@code MissingVKeyWitnessesUTXOW}
 *       carrying that root, the needed key hash of a bootstrap address (:423-434; Shelley {@code
 *       UTxO.hs} :224-225).
 * </ul>
 *
 * Both are judged with the ADR-04 owner gate off (the Byron spend rule alone) and on (the whole
 * family). Shape, redeem-address and network refusals stay text: upstream refuses those in the
 * decoder. The texts of both failures are unchanged.
 */
final class Regression_ndc5_bootstrap_witness_failures {

  private static final byte[] ATTRIBUTES = {(byte) 0xa0}; // empty map: Byron mainnet
  private static final byte[] SEED_A = filled(32, 0x11);
  private static final byte[] SEED_B = filled(32, 0x22);
  private static final byte[] CHAIN_A = filled(32, 0x33);
  private static final byte[] CHAIN_B = filled(32, 0x44);
  private static final Transaction.Input INPUT =
      new Transaction.Input(Blake2b.hash256(new byte[] {0x55}), 0);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private record Spend(Transaction transaction, WitnessSet.BootstrapWitness.Valid witness) {}

  /** One Byron input (address rooted at SEED_A / CHAIN_A), one enterprise output, no fee. */
  private static Spend spend() {
    byte[] outputAddress = filled(29, 0);
    outputAddress[0] = 0x61; // enterprise key address, mainnet
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(INPUT.txId())
            .writeUInt(INPUT.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(outputAddress)
            .writeUInt(1)
            .writeUInt(1_000)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    Transaction transaction = ConwayTx.decodeBody(body);
    return new Spend(transaction, witness(SEED_A, CHAIN_A, transaction.txId()));
  }

  private static WitnessSet.BootstrapWitness.Valid witness(
      byte[] seed, byte[] chainCode, byte[] txId) {
    return new WitnessSet.BootstrapWitness.Valid(
        Ed25519.derivePublicKey(seed), Ed25519.sign(seed, txId), chainCode, ATTRIBUTES);
  }

  private static WitnessSet.BootstrapWitness.Valid forged(WitnessSet.BootstrapWitness.Valid valid) {
    byte[] signature = valid.signature();
    signature[0] ^= 1;
    return new WitnessSet.BootstrapWitness.Valid(
        valid.vkey(), signature, valid.chainCode(), valid.attributesCbor());
  }

  private static WitnessSet witnesses(List<WitnessSet.BootstrapWitness> bootstrap) {
    return new WitnessSet(
        List.of(), bootstrap, List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
  }

  /** The UTxO holding one output at the Byron address whose root is {@code root}. */
  private static LedgerValidator validator(byte[] root, boolean ownerGate) {
    byte[] payload =
        new CborWriter()
            .writeArrayHeader(3)
            .writeBytes(root)
            .writeEncoded(ATTRIBUTES)
            .writeUInt(0)
            .toByteArray();
    CRC32 crc = new CRC32();
    crc.update(payload);
    byte[] address =
        new CborWriter()
            .writeArrayHeader(2)
            .writeCborInCbor(payload)
            .writeUInt(crc.getValue())
            .toByteArray();
    Addresses.PaymentAddress decoded = Addresses.decodePaymentAddress(address);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(
        INPUT,
        new UtxoEntry(1_000, null, null, MultiAsset.EMPTY, null, null, null, null, 0, decoded));
    LedgerValidator validator = new LedgerValidator(live, null, 1);
    validator.setBootstrapWitnessEnforce(ownerGate);
    return validator;
  }

  private static ConwayApplyTxErr rejected(LedgerValidator validator, Spend spend, WitnessSet ws) {
    ValidationException e =
        assertThrows(
            ValidationException.class, () -> validator.applyTransaction(spend.transaction(), ws));
    return e.structuredError().orElseThrow(() -> new AssertionError("text only: " + e));
  }

  @Test
  @DisplayName("(+) gate off: a Byron input with no witness is MissingSignatories [address root]")
  void missingWitnessWithTheGateOff() {
    Spend spend = spend();
    byte[] root = spend.witness().addressRoot();
    ConwayApplyTxErr err = rejected(validator(root, false), spend, witnesses(List.of()));
    assertArrayEquals(
        root, assertInstanceOf(ConwayApplyTxErr.MissingSignatories.class, err).keyHashes().get(0));
  }

  @Test
  @DisplayName("(+) gate off: a witness over another body is InvalidWitnesses [its vkey]")
  void invalidSignatureWithTheGateOff() {
    Spend spend = spend();
    WitnessSet.BootstrapWitness.Valid bad = forged(spend.witness());
    ConwayApplyTxErr err =
        rejected(validator(spend.witness().addressRoot(), false), spend, witnesses(List.of(bad)));
    assertArrayEquals(
        bad.vkey(), assertInstanceOf(ConwayApplyTxErr.InvalidWitnesses.class, err).vkeys().get(0));
  }

  @Test
  @DisplayName("(+) gate on: a foreign witness leaves the root missing, MissingSignatories [root]")
  void missingWitnessWithTheGateOn() {
    Spend spend = spend();
    byte[] root = spend.witness().addressRoot();
    WitnessSet.BootstrapWitness.Valid foreign =
        witness(SEED_B, CHAIN_B, spend.transaction().txId());
    ConwayApplyTxErr err = rejected(validator(root, true), spend, witnesses(List.of(foreign)));
    assertArrayEquals(
        root, assertInstanceOf(ConwayApplyTxErr.MissingSignatories.class, err).keyHashes().get(0));
  }

  @Test
  @DisplayName("(+) gate on: a bad signature is InvalidWitnesses [its vkey]")
  void invalidSignatureWithTheGateOn() {
    Spend spend = spend();
    WitnessSet.BootstrapWitness.Valid bad = forged(spend.witness());
    ConwayApplyTxErr err =
        rejected(validator(spend.witness().addressRoot(), true), spend, witnesses(List.of(bad)));
    assertArrayEquals(
        bad.vkey(), assertInstanceOf(ConwayApplyTxErr.InvalidWitnesses.class, err).vkeys().get(0));
  }

  @Test
  @DisplayName("(-) the right witness is accepted with the gate off and on")
  void aValidWitnessIsAccepted() {
    for (boolean gate : new boolean[] {false, true}) {
      Spend spend = spend();
      assertDoesNotThrow(
          () ->
              validator(spend.witness().addressRoot(), gate)
                  .applyTransaction(spend.transaction(), witnesses(List.of(spend.witness()))));
    }
  }

  @Test
  @DisplayName("(-) gate on: a malformed key length stays a text refusal (decoder-level upstream)")
  void shapeRefusalStaysText() {
    Spend spend = spend();
    WitnessSet.BootstrapWitness.Valid good = spend.witness();
    WitnessSet.BootstrapWitness.Valid shortKey =
        new WitnessSet.BootstrapWitness.Valid(
            Arrays.copyOf(good.vkey(), 31),
            good.signature(),
            good.chainCode(),
            good.attributesCbor());
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () ->
                validator(good.addressRoot(), true)
                    .applyTransaction(spend.transaction(), witnesses(List.of(shortKey))));
    assertTrue(e.getMessage().contains("invalid bootstrap witness shape"), e.getMessage());
    assertTrue(e.structuredError().isEmpty());
  }
}
