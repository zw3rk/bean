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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.testkit.PinnedBootstrapWitnessFixture;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * External bootstrap-witness oracle from cardano-ledger at the repository's exact ledger pin.
 *
 * <p>The source was read with {@code git show 9edd1c664054803348e5f9edfa13529e4e844284:<path>}.
 * {@code Keys/Bootstrap.hs} pins the signed message and address-root preimage; {@code
 * eras/shelley/impl/golden/tx.cbor} supplies the cardano-base-produced address and key-2 wire
 * fields below. The pinned {@code Examples.hs} explicitly labels its transactions
 * serialization-only and mutates the final body after building its base witnesses, so this golden
 * is not used as a signature-valid transaction oracle.
 */
final class BootstrapWitnessGoldenTest {

  @Test
  void preservesThePinnedLedgerBootstrapWitnessWireAndAddressRoot() {
    byte[] body = PinnedBootstrapWitnessFixture.body();
    Transaction transaction = ConwayTx.decodeBody(body, true);
    WitnessSet witnesses = ConwayTx.decodeWitnessSet(PinnedBootstrapWitnessFixture.witnessSet());

    WitnessSet.BootstrapWitness.Valid witness =
        assertInstanceOf(
            WitnessSet.BootstrapWitness.Valid.class, witnesses.bootstrapWitnesses().get(0));
    Transaction.Output byronOutput =
        transaction.outputs().stream()
            .filter(output -> output.address().length > 0 && output.address()[0] == (byte) 0x82)
            .findFirst()
            .orElseThrow();
    Addresses.PaymentAddress.Bootstrap address =
        assertInstanceOf(
            Addresses.PaymentAddress.Bootstrap.class,
            Addresses.decodePaymentAddress(byronOutput.address()));

    assertEquals(
        PinnedBootstrapWitnessFixture.LEDGER_REVISION, "9edd1c664054803348e5f9edfa13529e4e844284");
    assertEquals(32, witness.vkey().length);
    assertEquals(64, witness.signature().length);
    assertEquals(32, witness.chainCode().length);
    assertEquals(0, address.networkId(), "the pinned address carries testnet network magic");
    assertTrue(
        witness.verifySignature(PinnedBootstrapWitnessFixture.signedBodyHash()),
        "the source-produced witness signs the reconstructed pre-mutation body hash");
    assertArrayEquals(
        HexFormat.of().parseHex("94cfe5f3f4fde2dd2159baf788e903c501960cbb3164cd2dd7d4aba43276678f"),
        Blake2b.hash256(body),
        "source-traced final golden body hash");
    assertArrayEquals(
        HexFormat.of().parseHex("a20157566120636f6d70726573736564206c656e6e612e706e67024100"),
        witness.attributesCbor(),
        "wire field 4 is a bstr containing the exact CBOR attributes map");
    assertArrayEquals(
        address.root(),
        witness.addressRoot(),
        "vkey + chain code + witness attributes reconstruct the spent Byron address root");
    assertArrayEquals(
        address.attributesCbor(),
        witness.attributesCbor(),
        "the golden witness preserves the exact address attributes bytes");
  }

  @Test
  void malformedAndShortAddressesHaveDiscriminatedResults() {
    Addresses.PaymentAddress.Malformed shortAddress =
        assertInstanceOf(
            Addresses.PaymentAddress.Malformed.class,
            Addresses.decodePaymentAddress(new byte[] {(byte) 0x82}));
    Addresses.PaymentAddress.Malformed malformedShelley =
        assertInstanceOf(
            Addresses.PaymentAddress.Malformed.class,
            Addresses.decodePaymentAddress(new byte[] {(byte) 0x00, 1, 2}));

    assertArrayEquals(new byte[] {(byte) 0x82}, shortAddress.raw());
    assertArrayEquals(new byte[] {(byte) 0x00, 1, 2}, malformedShelley.raw());
  }

  /**
   * X16: a key-2 item that is not the four-field bootstrap witness record fails the witness set
   * ({@code decodeRecordNamed "BootstrapWitness" (const 4)}, cardano-ledger {@code a8202cd7f3}
   * {@code Keys/Bootstrap.hs:109-113}). It used to be kept as {@code BootstrapWitness.Malformed}.
   */
  @Test
  void aMalformedKey2ItemFailsTheWitnessSet() {
    byte[] witnessSet =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(2)
            .writeArrayHeader(1)
            .writeUInt(0)
            .toByteArray();

    assertThrows(RuntimeException.class, () -> ConwayTx.decodeWitnessSet(witnessSet));
  }

  @Test
  void explicitEmptyKey2RemainsDistinctFromAbsentAndTheDecodedListIsImmutable() {
    // Decoded at protocol version 8: from 9 a present empty key 2 does not decode (J2), and below
    // it the empty field is legal and kept as present.
    WitnessSet explicitEmpty =
        ConwayTx.decodeWitnessSet(
            new CborWriter().writeMapHeader(1).writeUInt(2).writeArrayHeader(0).toByteArray(), 8);
    WitnessSet absent = ConwayTx.decodeWitnessSet(new CborWriter().writeMapHeader(0).toByteArray());

    assertTrue(explicitEmpty.bootstrapWitnessesPresent());
    assertTrue(explicitEmpty.bootstrapWitnesses().isEmpty());
    assertFalse(absent.bootstrapWitnessesPresent());
    assertThrows(
        UnsupportedOperationException.class,
        () ->
            explicitEmpty
                .bootstrapWitnesses()
                .add(new WitnessSet.BootstrapWitness.Malformed(new byte[] {0}, "mutation")));

    WitnessSet.BootstrapWitness.Valid pinned =
        assertInstanceOf(
            WitnessSet.BootstrapWitness.Valid.class,
            ConwayTx.decodeWitnessSet(PinnedBootstrapWitnessFixture.witnessSet())
                .bootstrapWitnesses()
                .get(0));
    List<WitnessSet.BootstrapWitness> source = new ArrayList<>();
    source.add(pinned);
    WitnessSet constructed =
        new WitnessSet(
            List.of(), source, List.of(), List.of(), List.of(), List.of(), List.of(), List.of());
    source.clear();
    assertEquals(1, constructed.bootstrapWitnesses().size());
  }

  @Test
  void pinnedByronOutputKeepsAuthorizationFieldsThroughProductionUtxoPaths() {
    byte[] body = PinnedBootstrapWitnessFixture.body();
    UtxoEntry decoded = ConwayTx.decodeTxOutEntry(ConwayTx.rawOutputs(body).get(3));
    Addresses.PaymentAddress.Bootstrap decodedAddress =
        assertInstanceOf(Addresses.PaymentAddress.Bootstrap.class, decoded.paymentAddress());

    Transaction.Output pinnedOutput = ConwayTx.decodeBody(body, true).outputs().get(3);
    Addresses.PaymentAddress.Bootstrap expected =
        assertInstanceOf(
            Addresses.PaymentAddress.Bootstrap.class,
            Addresses.decodePaymentAddress(pinnedOutput.address()));
    assertArrayEquals(expected.root(), decodedAddress.root());
    assertArrayEquals(expected.attributesCbor(), decodedAddress.attributesCbor());

    byte[] producedId = Blake2b.hash256(new byte[] {0x42});
    Transaction.Input fundingInput = new Transaction.Input(Blake2b.hash256(new byte[] {0x41}), 0);
    Transaction producing =
        new Transaction(
            producedId,
            List.of(fundingInput),
            List.of(new Transaction.Output(pinnedOutput.address(), Transaction.Value.ada(0))),
            0);
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(fundingInput, new UtxoEntry(0, null, MultiAsset.EMPTY));
    new LedgerValidator(live).applyTransaction(producing, new WitnessSet(List.of()));
    UtxoEntry produced = live.get(new Transaction.Input(producedId, 0));
    Addresses.PaymentAddress.Bootstrap producedAddress =
        assertInstanceOf(Addresses.PaymentAddress.Bootstrap.class, produced.paymentAddress());
    assertArrayEquals(expected.root(), producedAddress.root());
    assertArrayEquals(expected.attributesCbor(), producedAddress.attributesCbor());
  }

  @Test
  void authoritativeBootstrapBytesAreDefensivelyExposed() {
    WitnessSet.BootstrapWitness.Valid witness =
        assertInstanceOf(
            WitnessSet.BootstrapWitness.Valid.class,
            ConwayTx.decodeWitnessSet(PinnedBootstrapWitnessFixture.witnessSet())
                .bootstrapWitnesses()
                .get(0));
    Transaction transaction = ConwayTx.decodeBody(PinnedBootstrapWitnessFixture.body(), true);
    Addresses.PaymentAddress.Bootstrap address =
        assertInstanceOf(
            Addresses.PaymentAddress.Bootstrap.class,
            Addresses.decodePaymentAddress(transaction.outputs().get(3).address()));
    byte[] expectedVkey = witness.vkey();
    byte[] expectedSignature = witness.signature();
    byte[] expectedChainCode = witness.chainCode();
    byte[] expectedWitnessAttributes = witness.attributesCbor();
    byte[] expectedRoot = address.root();
    byte[] expectedAddressAttributes = address.attributesCbor();

    witness.vkey()[0] ^= 1;
    witness.signature()[0] ^= 1;
    witness.chainCode()[0] ^= 1;
    witness.attributesCbor()[0] ^= 1;
    address.root()[0] ^= 1;
    address.attributesCbor()[0] ^= 1;

    assertArrayEquals(expectedVkey, witness.vkey());
    assertArrayEquals(expectedSignature, witness.signature());
    assertArrayEquals(expectedChainCode, witness.chainCode());
    assertArrayEquals(expectedWitnessAttributes, witness.attributesCbor());
    assertArrayEquals(expectedRoot, address.root());
    assertArrayEquals(expectedAddressAttributes, address.attributesCbor());
  }
}
