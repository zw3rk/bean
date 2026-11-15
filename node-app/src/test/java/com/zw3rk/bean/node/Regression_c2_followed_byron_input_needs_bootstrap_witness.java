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
package com.zw3rk.bean.node;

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
 * <b>C2</b> on the followed-block path: a block transaction that spends an input at a Byron
 * (bootstrap) address without the bootstrap witness of that address is a phase-1 divergence,
 * whatever the ADR-04 owner gate says.
 *
 * <p>The rule (cardano-ledger {@code a8202cd7f3}; the relays' {@code
 * cardano-ledger-conway-1.22.1.0} has the same text): {@code getShelleyWitsVKeyNeededNoGov} adds
 * {@code bootstrapKeyHash bootAddr} for every spendable input at a bootstrap address ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/UTxO.hs:224-225}) and {@code
 * validateNeededWitnesses} refuses the transaction when a needed hash is not among the witness key
 * hashes ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Utxow.hs:423-434}, {@code
 * MissingVKeyWitnessesUTXOW}).
 *
 * <p>With the gate at its default the validator asked a Byron input for nothing, so an enforcing
 * follower took a block every stock node refuses. The valid neighbour is the same block carrying
 * the witness.
 */
final class Regression_c2_followed_byron_input_needs_bootstrap_witness {

  private static final byte[] ATTRIBUTES = {(byte) 0xa0}; // empty map: Byron mainnet
  private static final byte[] SEED = filled(32, 0x11);
  private static final byte[] CHAIN_CODE = filled(32, 0x33);
  private static final Transaction.Input INPUT =
      new Transaction.Input(Blake2b.hash256(new byte[] {0x55}), 0);

  @Test
  void anEnforcingFollowerRefusesABlockSpendingAByronInputWithNoBootstrapWitness() {
    byte[] bodyBytes = spendBody();
    Map<Transaction.Input, UtxoEntry> live = byronBase(witness(bodyBytes).addressRoot());
    BlockValidator validator = new BlockValidator(live, null, 1, true); // owner gate at its default

    ValidationException refused =
        assertThrows(
            ValidationException.class, () -> validator.check(10, block(bodyBytes, List.of())));

    assertTrue(refused.getMessage().contains("missing bootstrap witness"), refused.getMessage());
    assertEquals(1, live.size(), "follow validation is read-only");
    assertTrue(live.containsKey(INPUT));
  }

  @Test
  void aMonitoringFollowerReportsTheSameBlockAsAPhase1Divergence() {
    byte[] bodyBytes = spendBody();
    BlockValidator validator =
        new BlockValidator(byronBase(witness(bodyBytes).addressRoot()), null, 1, false);

    List<String> divergences = validator.divergences(10, block(bodyBytes, List.of()));

    assertEquals(1, divergences.size(), divergences.toString());
    assertTrue(divergences.get(0).contains("missing bootstrap witness"), divergences.get(0));
  }

  @Test
  void theSameBlockCarryingTheBootstrapWitnessIsStillFollowed() {
    byte[] bodyBytes = spendBody();
    WitnessSet.BootstrapWitness.Valid witness = witness(bodyBytes);
    Map<Transaction.Input, UtxoEntry> live = byronBase(witness.addressRoot());
    BlockValidator validator = new BlockValidator(live, null, 1, true);

    assertTrue(validator.check(10, block(bodyBytes, List.of(witness))));
    assertFalse(live.isEmpty(), "follow validation is read-only");
  }

  // ---- harness ----------------------------------------------------------------------------------

  private static WitnessSet.BootstrapWitness.Valid witness(byte[] bodyBytes) {
    return new WitnessSet.BootstrapWitness.Valid(
        Ed25519.derivePublicKey(SEED),
        Ed25519.sign(SEED, ConwayTx.txId(bodyBytes)),
        CHAIN_CODE,
        ATTRIBUTES);
  }

  /** A one-transaction block, {@code is_valid = true}, with the given bootstrap witnesses. */
  private static ConwayBlockBody block(
      byte[] bodyBytes, List<WitnessSet.BootstrapWitness.Valid> bootstrapWitnesses) {
    CborWriter witnessSet = new CborWriter().writeMapHeader(bootstrapWitnesses.isEmpty() ? 0 : 1);
    if (!bootstrapWitnesses.isEmpty()) {
      witnessSet.writeUInt(2).writeArrayHeader(bootstrapWitnesses.size());
      for (WitnessSet.BootstrapWitness.Valid witness : bootstrapWitnesses) {
        witnessSet
            .writeArrayHeader(4)
            .writeBytes(witness.vkey())
            .writeBytes(witness.signature())
            .writeBytes(witness.chainCode())
            .writeBytes(witness.attributesCbor());
      }
    }
    ConwayBlockBody decoded =
        ConwayBlockBody.decode(
            List.of(
                new CborWriter().writeArrayHeader(1).writeEncoded(bodyBytes).toByteArray(),
                new CborWriter()
                    .writeArrayHeader(1)
                    .writeEncoded(witnessSet.toByteArray())
                    .toByteArray(),
                new CborWriter().writeMapHeader(0).toByteArray(),
                new CborWriter().writeArrayHeader(0).toByteArray()));
    ConwayBlockBody.BlockTransaction only = decoded.transactions().get(0);
    if (!Arrays.equals(bodyBytes, only.bodyBytes()) || !only.valid() || !only.decoded()) {
      throw new AssertionError("block decoder must preserve the exact body and is_valid = true");
    }
    return decoded;
  }

  /** One input, one 1 000-lovelace mainnet enterprise output, no fee. */
  private static byte[] spendBody() {
    byte[] outputAddress = com.zw3rk.bean.testkit.TestAddresses.enterprise(0);
    outputAddress[0] = 0x61;
    return new CborWriter()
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
  }

  /** A UTxO holding one output at the Byron public-key address whose root is {@code root}. */
  private static Map<Transaction.Input, UtxoEntry> byronBase(byte[] root) {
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
    if (!(decoded instanceof Addresses.PaymentAddress.Bootstrap)) {
      throw new AssertionError("fixture must decode as a Byron address");
    }
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(
        INPUT,
        new UtxoEntry(1_000, null, null, MultiAsset.EMPTY, null, null, null, null, 0, decoded));
    return base;
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }
}
