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
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/** ADR-04 bootstrap authorization on the followed-block phase-1 path. */
final class BlockValidatorBootstrapWitnessTest {

  private static final byte[] ATTRIBUTES = {(byte) 0xa0};
  private static final byte[] SEED_A = filled(32, 0x11);
  private static final byte[] SEED_B = filled(32, 0x22);
  private static final byte[] CHAIN_A = filled(32, 0x33);
  private static final byte[] CHAIN_B = filled(32, 0x44);
  private static final Transaction.Input INPUT =
      new Transaction.Input(Blake2b.hash256(new byte[] {0x55}), 0);
  private static final Transaction.Input COLLATERAL_INPUT =
      new Transaction.Input(Blake2b.hash256(new byte[] {0x56}), 1);

  @Test
  void ownerGateRejectsEveryMalformedOrUnauthorizedFollowedSpendWithoutChangingState() {
    DecodedSpend spend = spend(INPUT, null);
    byte[] txId = spend.transaction().txId();
    WitnessSet.BootstrapWitness.Valid a = witness(SEED_A, CHAIN_A, txId);
    WitnessSet.BootstrapWitness.Valid b = witness(SEED_B, CHAIN_B, txId);
    byte[] badSignature = a.signature().clone();
    badSignature[0] ^= 1;
    Addresses.PaymentAddress validAddress =
        Addresses.decodePaymentAddress(bootstrapAddress(a.addressRoot()));
    byte[] crcBad = bootstrapAddress(a.addressRoot());
    crcBad[crcBad.length - 1] ^= 1;

    List<RejectionCase> cases =
        List.of(
            new RejectionCase("absent witness", validAddress, List.of()),
            new RejectionCase("wrong witness", validAddress, List.of(b)),
            new RejectionCase(
                "swapped signature",
                validAddress,
                List.of(
                    new WitnessSet.BootstrapWitness.Valid(
                        a.vkey(), b.signature(), a.chainCode(), a.attributesCbor()))),
            new RejectionCase(
                "bad signature",
                validAddress,
                List.of(
                    new WitnessSet.BootstrapWitness.Valid(
                        a.vkey(), badSignature, a.chainCode(), a.attributesCbor()))),
            new RejectionCase(
                "short address",
                Addresses.decodePaymentAddress(new byte[] {(byte) 0x82}),
                List.of(a)),
            new RejectionCase(
                "invalid address", Addresses.decodePaymentAddress(filled(29, 0x80)), List.of(a)),
            new RejectionCase(
                "CRC-bad address", Addresses.decodePaymentAddress(crcBad), List.of(a)),
            new RejectionCase(
                "redeem address type",
                Addresses.decodePaymentAddress(bootstrapAddress(a.addressRoot(), 2)),
                List.of(a)),
            new RejectionCase("wrong bootstrap network", validAddress, List.of(a), 0));

    // X16: a key-2 item that is not a bootstrap witness fails the block decode; the block never
    // reaches the validator (decodeRecordNamed "BootstrapWitness" (const 4), cardano-ledger
    // a8202cd7f3 Keys/Bootstrap.hs:109-113).
    assertThrows(
        RuntimeException.class,
        () ->
            body(
                spend,
                List.of(
                    new WitnessSet.BootstrapWitness.Malformed(new byte[] {(byte) 0x80}, "bad"))),
        "malformed witness");

    for (RejectionCase testCase : cases) {
      Map<Transaction.Input, UtxoEntry> live = bootstrapBase(testCase.address());
      BlockValidator validator = new BlockValidator(live, null, testCase.networkId(), true);
      validator.setBootstrapWitnessEnforce(true);

      assertThrows(
          ValidationException.class,
          () -> validator.check(10, body(spend, testCase.witnesses())),
          testCase.name());
      assertEquals(1, live.size(), testCase.name() + " must not mutate the live UTxO");
      assertTrue(live.containsKey(INPUT), testCase.name() + " must leave the input unspent");
    }
  }

  @Test
  void ownerGateAcceptsValidFollowedBootstrapSpend() {
    DecodedSpend spend = spend(INPUT, null);
    byte[] txId = spend.transaction().txId();
    WitnessSet.BootstrapWitness.Valid witness = witness(SEED_A, CHAIN_A, txId);
    Addresses.PaymentAddress address =
        Addresses.decodePaymentAddress(bootstrapAddress(witness.addressRoot()));
    Map<Transaction.Input, UtxoEntry> live = bootstrapBase(address);
    BlockValidator validator = new BlockValidator(live, null, 1, true);
    validator.setBootstrapWitnessEnforce(true);

    assertTrue(
        validator.check(10, body(spend, List.of(witness, witness))),
        "pre-PV12 ledger semantics collapse equal bootstrap roots");
    assertEquals(1, live.size(), "follow validation is read-only");
    assertTrue(live.containsKey(INPUT));
  }

  @Test
  void prePv12DuplicateBootstrapRootsKeepTheLaterWitnessForFollowedBlocks() {
    DecodedSpend spend = spend(INPUT, null);
    byte[] txId = spend.transaction().txId();
    WitnessSet.BootstrapWitness.Valid valid = witness(SEED_A, CHAIN_A, txId);
    byte[] badSignature = valid.signature();
    badSignature[0] ^= 1;
    WitnessSet.BootstrapWitness.Valid invalid =
        new WitnessSet.BootstrapWitness.Valid(
            valid.vkey(), badSignature, valid.chainCode(), valid.attributesCbor());
    Addresses.PaymentAddress address =
        Addresses.decodePaymentAddress(bootstrapAddress(valid.addressRoot()));

    Map<Transaction.Input, UtxoEntry> rejectingLive = bootstrapBase(address);
    BlockValidator rejecting = new BlockValidator(rejectingLive, null, 1, true);
    rejecting.setBootstrapWitnessEnforce(true);
    assertThrows(
        ValidationException.class,
        () -> rejecting.check(10, body(spend, List.of(valid, invalid))),
        "Data.Set.fromList retains the later equal-root witness");
    assertEquals(1, rejectingLive.size(), "rejection must not mutate the live UTxO");
    assertTrue(rejectingLive.containsKey(INPUT));

    BlockValidator accepting = new BlockValidator(bootstrapBase(address), null, 1, true);
    accepting.setBootstrapWitnessEnforce(true);
    assertTrue(
        accepting.check(10, body(spend, List.of(invalid, valid))),
        "a later valid equal-root witness replaces the earlier invalid one");
  }

  @Test
  void invalidFollowedTxStillAuthorizesItsRegularBootstrapInput() {
    DecodedSpend spend = spend(INPUT, COLLATERAL_INPUT);
    byte[] txId = spend.transaction().txId();
    WitnessSet.BootstrapWitness.Valid valid = witness(SEED_A, CHAIN_A, txId);
    byte[] badSignature = valid.signature();
    badSignature[0] ^= 1;
    WitnessSet.BootstrapWitness.Valid invalid =
        new WitnessSet.BootstrapWitness.Valid(
            valid.vkey(), badSignature, valid.chainCode(), valid.attributesCbor());
    Addresses.PaymentAddress bootstrap =
        Addresses.decodePaymentAddress(bootstrapAddress(valid.addressRoot()));

    for (List<WitnessSet.BootstrapWitness> rejected :
        List.of(
            List.<WitnessSet.BootstrapWitness>of(),
            List.<WitnessSet.BootstrapWitness>of(invalid))) {
      Map<Transaction.Input, UtxoEntry> live =
          regularBootstrapWithShelleyCollateral(bootstrap, valid.addressRoot());
      BlockValidator validator = new BlockValidator(live, null, 1, true);
      validator.setBootstrapWitnessEnforce(true);
      // The fixture's is_valid=false transaction carries no script, which the script-purpose plan
      // refuses on its own (E2); this test is about the bootstrap witness, so the plan is off.
      validator.setScriptPlanEnforce(false);
      assertThrows(
          ValidationException.class,
          () -> validator.check(10, body(spend, rejected, List.of(), false)));
      assertEquals(2, live.size(), "rejection must not mutate followed state");
      assertTrue(live.containsKey(INPUT));
      assertTrue(live.containsKey(COLLATERAL_INPUT));
    }

    Map<Transaction.Input, UtxoEntry> live =
        regularBootstrapWithShelleyCollateral(bootstrap, valid.addressRoot());
    ConwayBlockBody accepted = body(spend, List.of(valid), List.of(), false);
    BlockValidator validator = new BlockValidator(live, null, 1, true);
    validator.setBootstrapWitnessEnforce(true);
    validator.setScriptPlanEnforce(false); // as above
    assertTrue(validator.check(10, accepted));

    LedgerValidator transition = new LedgerValidator(live, null, 1);
    transition.setBootstrapWitnessEnforce(true);
    transition.applyBlockTransaction(accepted.transactions().get(0), 10);
    assertTrue(live.containsKey(INPUT), "a chain-invalid tx does not spend its regular input");
    assertFalse(live.containsKey(COLLATERAL_INPUT), "a chain-invalid tx consumes collateral");
  }

  @Test
  void bootstrapCollateralRequiresAuthorizationForValidAndInvalidTransactions() {
    DecodedSpend spend = spend(INPUT, COLLATERAL_INPUT);
    byte[] txId = spend.transaction().txId();
    WitnessSet.BootstrapWitness.Valid valid = witness(SEED_A, CHAIN_A, txId);
    byte[] badSignature = valid.signature();
    badSignature[0] ^= 1;
    WitnessSet.BootstrapWitness.Valid invalid =
        new WitnessSet.BootstrapWitness.Valid(
            valid.vkey(), badSignature, valid.chainCode(), valid.attributesCbor());
    Addresses.PaymentAddress bootstrap =
        Addresses.decodePaymentAddress(bootstrapAddress(valid.addressRoot()));
    byte[] regularVkey = Ed25519.derivePublicKey(SEED_B);
    WitnessSet.VkeyWitness regularWitness =
        new WitnessSet.VkeyWitness(regularVkey, Ed25519.sign(SEED_B, txId));

    for (boolean isValid : List.of(false, true)) {
      for (List<WitnessSet.BootstrapWitness> rejected :
          List.of(
              List.<WitnessSet.BootstrapWitness>of(),
              List.<WitnessSet.BootstrapWitness>of(invalid))) {
        Map<Transaction.Input, UtxoEntry> live =
            shelleyRegularWithBootstrapCollateral(regularVkey, bootstrap);
        BlockValidator validator = new BlockValidator(live, null, 1, true);
        validator.setBootstrapWitnessEnforce(true);
        // The is_valid=false half of this fixture carries no script, which the script-purpose
        // plan refuses on its own (E2); this test is about the bootstrap witness, so the plan is
        // off.
        validator.setScriptPlanEnforce(false);
        assertThrows(
            ValidationException.class,
            () -> validator.check(10, body(spend, rejected, List.of(regularWitness), isValid)));
        assertEquals(2, live.size(), "rejection must not mutate followed state");
      }

      BlockValidator accepting =
          new BlockValidator(
              shelleyRegularWithBootstrapCollateral(regularVkey, bootstrap), null, 1, true);
      accepting.setBootstrapWitnessEnforce(true);
      accepting.setScriptPlanEnforce(false); // as above
      assertTrue(
          accepting.check(10, body(spend, List.of(valid), List.of(regularWitness), isValid)));
    }

    Map<Transaction.Input, UtxoEntry> transitionState =
        shelleyRegularWithBootstrapCollateral(regularVkey, bootstrap);
    LedgerValidator transition = new LedgerValidator(transitionState, null, 1);
    transition.setBootstrapWitnessEnforce(true);
    transition.applyBlockTransaction(
        body(spend, List.of(valid), List.of(regularWitness), false).transactions().get(0), 10);
    assertTrue(transitionState.containsKey(INPUT));
    assertFalse(
        transitionState.containsKey(COLLATERAL_INPUT),
        "a validly authorized bootstrap collateral input is consumed when is_valid=false");
  }

  @Test
  void gateOffStillRequiresTheBootstrapWitnessOfAFollowedByronInput() {
    DecodedSpend spend = spend(INPUT, null);
    byte[] txId = spend.transaction().txId();
    WitnessSet.BootstrapWitness.Valid witness = witness(SEED_A, CHAIN_A, txId);
    Addresses.PaymentAddress address =
        Addresses.decodePaymentAddress(bootstrapAddress(witness.addressRoot()));
    BlockValidator rejecting = new BlockValidator(bootstrapBase(address), null, 1, true);

    assertThrows(
        ValidationException.class,
        () -> rejecting.check(10, body(spend, List.of())),
        "C2: the owner gate is default-off, and a Byron input still needs its bootstrap witness");

    BlockValidator accepting = new BlockValidator(bootstrapBase(address), null, 1, true);
    assertTrue(
        accepting.check(10, body(spend, List.of(witness))),
        "the witnessed spend is followed with the gate off");
  }

  /**
   * X16: a block whose key 2 holds an item that is not a bootstrap witness does not decode, with
   * the gate off too. The gate-off acceptance of an address whose authorization is unavailable is
   * unchanged.
   */
  @Test
  void malformedKey2RefusesTheBlockAndDefaultOffIgnoresUnavailableAddressAuthorizationOnFollow() {
    DecodedSpend spend = spend(INPUT, null);
    List<WitnessSet.BootstrapWitness> malformedWitness =
        List.of(new WitnessSet.BootstrapWitness.Malformed(new byte[] {0}, "bad"));
    assertThrows(RuntimeException.class, () -> body(spend, malformedWitness));

    Map<Transaction.Input, UtxoEntry> malformedLive =
        bootstrapBase(Addresses.decodePaymentAddress(new byte[] {(byte) 0x82}));
    BlockValidator malformed = new BlockValidator(malformedLive, null, 1, true);
    assertTrue(malformed.check(10, body(spend, List.of())));

    Map<Transaction.Input, UtxoEntry> legacyLive = new HashMap<>();
    legacyLive.put(INPUT, new UtxoEntry(1_000, null, MultiAsset.EMPTY));
    BlockValidator legacy = new BlockValidator(legacyLive, null, 1, true);
    assertTrue(legacy.check(10, body(spend, List.of())));
  }

  private static ConwayBlockBody body(
      DecodedSpend spend, List<WitnessSet.BootstrapWitness> bootstrapWitnesses) {
    return body(spend, bootstrapWitnesses, List.of(), true);
  }

  private static ConwayBlockBody body(
      DecodedSpend spend,
      List<WitnessSet.BootstrapWitness> bootstrapWitnesses,
      List<WitnessSet.VkeyWitness> vkeyWitnesses,
      boolean valid) {
    byte[] witnessBytes = encodeWitnessSet(vkeyWitnesses, bootstrapWitnesses);
    byte[] bodySegment =
        new CborWriter().writeArrayHeader(1).writeEncoded(spend.bodyBytes()).toByteArray();
    byte[] witnessSegment =
        new CborWriter().writeArrayHeader(1).writeEncoded(witnessBytes).toByteArray();
    byte[] auxiliarySegment = new CborWriter().writeMapHeader(0).toByteArray();
    CborWriter invalidSegment = new CborWriter().writeArrayHeader(valid ? 0 : 1);
    if (!valid) {
      invalidSegment.writeUInt(0);
    }
    ConwayBlockBody decoded =
        ConwayBlockBody.decode(
            List.of(bodySegment, witnessSegment, auxiliarySegment, invalidSegment.toByteArray()));
    ConwayBlockBody.BlockTransaction blockTransaction = decoded.transactions().get(0);
    if (!Arrays.equals(spend.bodyBytes(), blockTransaction.bodyBytes())
        || blockTransaction.valid() != valid) {
      throw new AssertionError("block decoder must preserve the exact body and validity tag");
    }
    return decoded;
  }

  private static byte[] encodeWitnessSet(
      List<WitnessSet.VkeyWitness> vkeyWitnesses,
      List<WitnessSet.BootstrapWitness> bootstrapWitnesses) {
    int fields = (vkeyWitnesses.isEmpty() ? 0 : 1) + (bootstrapWitnesses.isEmpty() ? 0 : 1);
    CborWriter writer = new CborWriter().writeMapHeader(fields);
    if (!vkeyWitnesses.isEmpty()) {
      writer.writeUInt(0).writeArrayHeader(vkeyWitnesses.size());
      for (WitnessSet.VkeyWitness witness : vkeyWitnesses) {
        writer.writeArrayHeader(2).writeBytes(witness.vkey()).writeBytes(witness.signature());
      }
    }
    if (!bootstrapWitnesses.isEmpty()) {
      writer.writeUInt(2).writeArrayHeader(bootstrapWitnesses.size());
      for (WitnessSet.BootstrapWitness witness : bootstrapWitnesses) {
        switch (witness) {
          case WitnessSet.BootstrapWitness.Valid valid ->
              writer
                  .writeArrayHeader(4)
                  .writeBytes(valid.vkey())
                  .writeBytes(valid.signature())
                  .writeBytes(valid.chainCode())
                  .writeBytes(valid.attributesCbor());
          case WitnessSet.BootstrapWitness.Malformed malformed ->
              writer.writeEncoded(malformed.raw());
        }
      }
    }
    return writer.toByteArray();
  }

  private static DecodedSpend spend(
      Transaction.Input regularInput, Transaction.Input collateralInput) {
    byte[] outputAddress = com.zw3rk.bean.testkit.TestAddresses.enterprise(0);
    outputAddress[0] = 0x61;
    CborWriter writer =
        new CborWriter()
            .writeMapHeader(collateralInput == null ? 3 : 4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(regularInput.txId())
            .writeUInt(regularInput.index())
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
    byte[] bodyBytes = writer.toByteArray();
    Transaction transaction = ConwayTx.decodeBody(bodyBytes);
    if (!Arrays.equals(ConwayTx.txId(bodyBytes), transaction.txId())) {
      throw new AssertionError("decoded transaction id must hash the exact body bytes");
    }
    return new DecodedSpend(transaction, bodyBytes);
  }

  private static Map<Transaction.Input, UtxoEntry> bootstrapBase(Addresses.PaymentAddress address) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(
        INPUT,
        new UtxoEntry(1_000, null, null, MultiAsset.EMPTY, null, null, null, null, 0, address));
    return base;
  }

  private static Map<Transaction.Input, UtxoEntry> regularBootstrapWithShelleyCollateral(
      Addresses.PaymentAddress bootstrap, byte[] collateralKeyHash) {
    Map<Transaction.Input, UtxoEntry> live = bootstrapBase(bootstrap);
    live.put(
        COLLATERAL_INPUT,
        new UtxoEntry(500, Credential.keyHash(collateralKeyHash), MultiAsset.EMPTY));
    return live;
  }

  private static Map<Transaction.Input, UtxoEntry> shelleyRegularWithBootstrapCollateral(
      byte[] regularVkey, Addresses.PaymentAddress bootstrap) {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(
        INPUT,
        new UtxoEntry(1_000, Credential.keyHash(Blake2b.hash224(regularVkey)), MultiAsset.EMPTY));
    live.put(
        COLLATERAL_INPUT,
        new UtxoEntry(500, null, null, MultiAsset.EMPTY, null, null, null, null, 0, bootstrap));
    return live;
  }

  private static WitnessSet.BootstrapWitness.Valid witness(
      byte[] seed, byte[] chainCode, byte[] txId) {
    byte[] vkey = Ed25519.derivePublicKey(seed);
    return new WitnessSet.BootstrapWitness.Valid(
        vkey, Ed25519.sign(seed, txId), chainCode, ATTRIBUTES);
  }

  private static byte[] bootstrapAddress(byte[] root) {
    return bootstrapAddress(root, 0);
  }

  private static byte[] bootstrapAddress(byte[] root, int addressType) {
    byte[] payload =
        new CborWriter()
            .writeArrayHeader(3)
            .writeBytes(root)
            .writeEncoded(ATTRIBUTES)
            .writeUInt(addressType)
            .toByteArray();
    CRC32 crc = new CRC32();
    crc.update(payload);
    return new CborWriter()
        .writeArrayHeader(2)
        .writeCborInCbor(payload)
        .writeUInt(crc.getValue())
        .toByteArray();
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private record RejectionCase(
      String name,
      Addresses.PaymentAddress address,
      List<WitnessSet.BootstrapWitness> witnesses,
      int networkId) {
    private RejectionCase(
        String name,
        Addresses.PaymentAddress address,
        List<WitnessSet.BootstrapWitness> witnesses) {
      this(name, address, witnesses, 1);
    }
  }

  private record DecodedSpend(Transaction transaction, byte[] bodyBytes) {}
}
