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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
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
import org.junit.jupiter.api.Test;

/**
 * <b>C2</b> — an input at a Byron (bootstrap) address needs its bootstrap witness, whatever the
 * ADR-04 owner gate says.
 *
 * <p>The rule (cardano-ledger {@code a8202cd7f3}; the relays' {@code
 * cardano-ledger-conway-1.22.1.0} has the same text): {@code getShelleyWitsVKeyNeededNoGov} folds
 * over {@code spendableInputsTxBodyF} and, for an output at a bootstrap address, adds {@code
 * bootstrapKeyHash bootAddr} (the address root) to the needed key hashes ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/UTxO.hs:224-225}). {@code validateNeededWitnesses}
 * then requires {@code needed ⊆ witsKeyHashes} or fails with {@code MissingVKeyWitnessesUTXOW}
 * ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:423-434}), where {@code
 * witsKeyHashes} is {@code keyHashWitnessesTxWits}: the vkey witness hashes together with {@code
 * bootstrapWitKeyHash} of every bootstrap witness ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:542-548}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Keys/Bootstrap.hs:158-192}). {@code
 * validateVerifiedWits} refuses a bootstrap witness whose signature over the body hash does not
 * verify ({@code Utxow.hs:402-418}, {@code InvalidWitnessesUTXOW}).
 *
 * <p>bean ran the whole bootstrap family only behind the owner gate, which is off unless the node
 * is started with it. A Byron output has no Shelley payment credential, so with the gate off the
 * key loop asked for no signer and the input was spent unauthorised, at admission and on the
 * followed-block path alike.
 *
 * <p>The valid neighbours pin what must not move: a Byron spend with its witness is still taken,
 * and so is everything the gate alone used to decide (an entry whose address bean could not decode
 * as Byron keeps the gate's posture, see {@code BootstrapWitnessMempoolTest}).
 */
final class Regression_c2_byron_input_needs_bootstrap_witness {

  private static final byte[] ATTRIBUTES = {(byte) 0xa0}; // empty map: Byron mainnet
  private static final byte[] SEED_A = filled(32, 0x11);
  private static final byte[] SEED_B = filled(32, 0x22);
  private static final byte[] CHAIN_A = filled(32, 0x33);
  private static final byte[] CHAIN_B = filled(32, 0x44);
  private static final Transaction.Input INPUT =
      new Transaction.Input(Blake2b.hash256(new byte[] {0x55}), 0);
  private static final Transaction.Input COLLATERAL_INPUT =
      new Transaction.Input(Blake2b.hash256(new byte[] {0x56}), 1);

  // ---- (−) the gate is not set: the witness is still owed ---------------------------------------

  @Test
  void admissionRefusesAByronInputWithNoBootstrapWitness() {
    DecodedSpend spend = spend(null);
    Map<Transaction.Input, UtxoEntry> base = byronBase(witnessA(spend).addressRoot());
    Mempool mempool = new Mempool(base, null, 1, 1 << 20); // owner gate left at its default

    assertFalse(
        mempool.add(tx(spend, List.of(), List.of())),
        "MissingVKeyWitnessesUTXOW: the address root is a needed key hash and nothing supplies it");
    assertEquals(0, mempool.size(), "the refused spend must not be held for the forge");
    assertTrue(base.containsKey(INPUT), "the Byron output stays unspent");
  }

  @Test
  void admissionRefusesAByronInputWitnessedByAnotherKey() {
    DecodedSpend spend = spend(null);
    WitnessSet.BootstrapWitness.Valid foreign =
        witness(SEED_B, CHAIN_B, spend.transaction().txId());
    Mempool mempool = new Mempool(byronBase(witnessA(spend).addressRoot()), null, 1, 1 << 20);

    assertFalse(
        mempool.add(tx(spend, List.of(foreign), List.of())),
        "a bootstrap witness whose rebuilt root is not the address root supplies nothing");
  }

  @Test
  void admissionRefusesAByronInputWhoseWitnessDoesNotSignThisBody() {
    DecodedSpend spend = spend(null);
    WitnessSet.BootstrapWitness.Valid valid = witnessA(spend);
    byte[] badSignature = valid.signature();
    badSignature[0] ^= 1;
    WitnessSet.BootstrapWitness.Valid forged =
        new WitnessSet.BootstrapWitness.Valid(
            valid.vkey(), badSignature, valid.chainCode(), valid.attributesCbor());
    Mempool mempool = new Mempool(byronBase(valid.addressRoot()), null, 1, 1 << 20);

    assertFalse(
        mempool.add(tx(spend, List.of(forged), List.of())),
        "InvalidWitnessesUTXOW: the root matches but the signature is not over this body hash");
  }

  @Test
  void admissionRefusesAByronCollateralInputWithNoBootstrapWitness() {
    // spendableInputsTxBodyF is inputs ∪ collateral: the same need binds a Byron collateral input.
    DecodedSpend spend = spend(COLLATERAL_INPUT);
    byte[] txId = spend.transaction().txId();
    byte[] regularVkey = Ed25519.derivePublicKey(SEED_B);
    WitnessSet.VkeyWitness regular =
        new WitnessSet.VkeyWitness(regularVkey, Ed25519.sign(SEED_B, txId));
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(
        INPUT,
        new UtxoEntry(1_000, Credential.keyHash(Blake2b.hash224(regularVkey)), MultiAsset.EMPTY));
    base.put(COLLATERAL_INPUT, byronEntry(500, witnessA(spend).addressRoot()));
    Mempool mempool = new Mempool(base, null, 1, 1 << 20);

    assertFalse(mempool.add(tx(spend, List.of(), List.of(regular))));
    assertEquals(2, base.size(), "nothing was spent");
  }

  @Test
  void aFollowedBlockTransactionSpendingAByronInputWithNoWitnessIsADivergence() {
    DecodedSpend spend = spend(null);
    Map<Transaction.Input, UtxoEntry> live = byronBase(witnessA(spend).addressRoot());
    LedgerValidator validator = new LedgerValidator(live, null, 1); // gate left at its default

    assertThrows(
        ValidationException.class,
        () -> validator.applyBlockTransaction(blockTx(spend, List.of()), 10),
        "the followed-block path runs the same UTXOW rule as admission");
    assertTrue(live.containsKey(INPUT), "a refused transaction spends nothing");
  }

  // ---- (+) the valid neighbours
  // ------------------------------------------------------------------

  @Test
  void aByronInputWithItsBootstrapWitnessIsStillAdmitted() {
    DecodedSpend spend = spend(null);
    WitnessSet.BootstrapWitness.Valid witness = witnessA(spend);
    Mempool mempool = new Mempool(byronBase(witness.addressRoot()), null, 1, 1 << 20);

    assertTrue(
        mempool.add(tx(spend, List.of(witness), List.of())),
        "root and signature both hold: needed ⊆ witsKeyHashes");
    assertEquals(1, mempool.size());
  }

  @Test
  void aFollowedBlockTransactionSpendingAByronInputWithItsWitnessStillApplies() {
    DecodedSpend spend = spend(null);
    WitnessSet.BootstrapWitness.Valid witness = witnessA(spend);
    Map<Transaction.Input, UtxoEntry> live = byronBase(witness.addressRoot());
    LedgerValidator validator = new LedgerValidator(live, null, 1);

    validator.applyBlockTransaction(blockTx(spend, List.of(witness)), 10);

    assertFalse(live.containsKey(INPUT), "the witnessed spend is applied");
  }

  @Test
  void aShelleyKeySpendNeedsNoBootstrapWitness() {
    DecodedSpend spend = spend(null);
    byte[] vkey = Ed25519.derivePublicKey(SEED_B);
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(
        INPUT, new UtxoEntry(1_000, Credential.keyHash(Blake2b.hash224(vkey)), MultiAsset.EMPTY));
    Mempool mempool = new Mempool(base, null, 1, 1 << 20);

    assertTrue(
        mempool.add(
            tx(
                spend,
                List.of(),
                List.of(
                    new WitnessSet.VkeyWitness(
                        vkey, Ed25519.sign(SEED_B, spend.transaction().txId()))))));
  }

  // ---- harness ----------------------------------------------------------------------------------

  private static WitnessSet.BootstrapWitness.Valid witnessA(DecodedSpend spend) {
    return witness(SEED_A, CHAIN_A, spend.transaction().txId());
  }

  private static WitnessSet.BootstrapWitness.Valid witness(
      byte[] seed, byte[] chainCode, byte[] txId) {
    byte[] vkey = Ed25519.derivePublicKey(seed);
    return new WitnessSet.BootstrapWitness.Valid(
        vkey, Ed25519.sign(seed, txId), chainCode, ATTRIBUTES);
  }

  private static Mempool.Tx tx(
      DecodedSpend spend,
      List<WitnessSet.BootstrapWitness> bootstrapWitnesses,
      List<WitnessSet.VkeyWitness> vkeyWitnesses) {
    return MempoolTxs.ofParts(
        spend.transaction(), spend.bodyBytes(), witnessSet(bootstrapWitnesses, vkeyWitnesses));
  }

  private static ConwayBlockBody.BlockTransaction blockTx(
      DecodedSpend spend, List<WitnessSet.BootstrapWitness> bootstrapWitnesses) {
    return new ConwayBlockBody.BlockTransaction(
        spend.transaction(),
        spend.bodyBytes(),
        witnessSet(bootstrapWitnesses, List.of()),
        new byte[10],
        null,
        /* valid= */ true);
  }

  private static WitnessSet witnessSet(
      List<WitnessSet.BootstrapWitness> bootstrapWitnesses,
      List<WitnessSet.VkeyWitness> vkeyWitnesses) {
    return new WitnessSet(
        vkeyWitnesses,
        bootstrapWitnesses,
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of());
  }

  /** A UTxO holding one output at the Byron address whose root is {@code root}. */
  private static Map<Transaction.Input, UtxoEntry> byronBase(byte[] root) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(INPUT, byronEntry(1_000, root));
    return base;
  }

  /** The entry the output decoder builds for a Byron address: no credential, the address kept. */
  private static UtxoEntry byronEntry(long coin, byte[] root) {
    byte[] address = bootstrapAddress(root);
    Addresses.PaymentAddress decoded = Addresses.decodePaymentAddress(address);
    if (!(decoded instanceof Addresses.PaymentAddress.Bootstrap)
        || Addresses.paymentCredentialOf(address) != null) {
      throw new AssertionError("fixture must be a Byron address with no Shelley credential");
    }
    return new UtxoEntry(coin, null, null, MultiAsset.EMPTY, null, null, null, null, 0, decoded);
  }

  /** {@code [#6.24(bytes .cbor [root, attributes, 0]), crc32]}: a Byron public-key address. */
  private static byte[] bootstrapAddress(byte[] root) {
    byte[] payload =
        new CborWriter()
            .writeArrayHeader(3)
            .writeBytes(root)
            .writeEncoded(ATTRIBUTES)
            .writeUInt(0)
            .toByteArray();
    CRC32 crc = new CRC32();
    crc.update(payload);
    return new CborWriter()
        .writeArrayHeader(2)
        .writeCborInCbor(payload)
        .writeUInt(crc.getValue())
        .toByteArray();
  }

  /** One input, one 1 000-lovelace enterprise output, no fee; optionally one collateral input. */
  private static DecodedSpend spend(Transaction.Input collateralInput) {
    byte[] outputAddress = filled(29, 0);
    outputAddress[0] = 0x61; // enterprise key address, mainnet
    CborWriter writer =
        new CborWriter()
            .writeMapHeader(collateralInput == null ? 3 : 4)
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
            .writeUInt(0);
    if (collateralInput != null) {
      writer
          .writeUInt(13)
          .writeTag(258)
          .writeArrayHeader(1)
          .writeArrayHeader(2)
          .writeBytes(collateralInput.txId())
          .writeUInt(collateralInput.index());
    }
    byte[] body = writer.toByteArray();
    Transaction transaction = ConwayTx.decodeBody(body);
    if (!Arrays.equals(ConwayTx.txId(body), transaction.txId())) {
      throw new AssertionError("decoded transaction id must hash the exact body bytes");
    }
    return new DecodedSpend(transaction, body);
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private record DecodedSpend(Transaction transaction, byte[] bodyBytes) {}
}
