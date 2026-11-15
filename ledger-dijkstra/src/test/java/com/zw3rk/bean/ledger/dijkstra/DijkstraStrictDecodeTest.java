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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Strictness of the Dijkstra decoders where the wire grammar is narrower than what bean accepted —
 * the Low-severity residue of the 2026-08-17 pre-publication catalogue:
 *
 * <ul>
 *   <li><b>(a)</b> the witness-set typing must distinguish a genuine Dijkstra <em>novelty</em> from
 *       a genuinely <em>malformed</em> witness set, instead of reporting every Conway decode
 *       failure as "a Dijkstra novelty" with an empty typed witness set; and {@link
 *       DijkstraWitnessSet#recognise} must not truncate a huge key/tag into a Dijkstra tag;
 *   <li><b>(b)</b> {@code nonempty_oset<sub_transaction>} is an <em>ordered set</em> — a repeated
 *       element is rejected upstream, as is a repeated {@code reward_account} map key in {@code
 *       direct_deposits};
 *   <li><b>(c)</b> the min-fee / max-size base is {@code toCBORForSizeComputation} — the fixed
 *       3-element {@code [body, wits, aux/null]} form — so the 3-element and the 4-element mempool
 *       shapes of one transaction are charged the <em>same</em> size.
 * </ul>
 */
final class DijkstraStrictDecodeTest {

  private static final byte[] ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);

  // ---- (a) novelty vs malformation -------------------------------------------

  @Test
  void malformedWitnessSetIsRejectedRatherThanReportedAsADijkstraNovelty() {
    // An unknown witness_set key is malformed (the node's witness_set is SparseKeyed: `unknown
    // witness_set key` is a decode failure). Reporting it as "a Dijkstra novelty" with an empty
    // typed witness set produced a misleading "unsupported witness-set construct" deferral reason
    // and hid a real decode error behind a feature-deferral message.
    byte[] rawBody =
        DijkstraTestWire.conwayShapedBody(
            DijkstraTestWire.filled(32, 0xAB), 0, ADDRESS, 1_000_000, 170_000);
    byte[] rawWits =
        new CborWriter().writeMapHeader(1).writeUInt(99).writeArrayHeader(0).toByteArray();
    byte[] tx = DijkstraTestWire.tx3(rawBody, rawWits);

    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> DijkstraTx.decodeTransaction(tx));
    assertTrue(
        e.getMessage().contains("witness_set key"),
        "the real decode error must survive, was: " + e.getMessage());
  }

  @Test
  void aGuardArmNowDecodesToATypedWitnessSet() {
    // (+) T14: a script_require_guard native arm (tag 6) is typed at decoder version 12, with the
    // verbatim bytes preserved and the raw scan still recognising the arm.
    byte[] rawBody =
        DijkstraTestWire.conwayShapedBody(
            DijkstraTestWire.filled(32, 0xAB), 0, ADDRESS, 1_000_000, 170_000);
    byte[] rawWits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(1) // native_scripts
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(6) // script_require_guard
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeBytes(DijkstraTestWire.filled(28, 0xAA))
            .toByteArray();
    byte[] tx = DijkstraTestWire.tx3(rawBody, rawWits);

    DijkstraTx.DecodedTransaction decoded = DijkstraTx.decodeTransaction(tx);
    assertTrue(decoded.witnessSet().isPresent(), "the guard arm is typed (T14), not rejected");
    assertEquals(
        DijkstraWitnessSet.Novelty.SCRIPT_REQUIRE_GUARD,
        DijkstraWitnessSet.recognise(decoded.rawWitnessSet()));
  }

  @Test
  void recogniseDoesNotTruncateAHugeNativeScriptTagIntoTheGuardArm() {
    // (int) readUInt() truncated the tag, so 2^32+6 was misclassified as script_require_guard (6).
    byte[] rawWits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(1) // native_scripts
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(4_294_967_302L) // 2^32 + 6
            .writeBytes(DijkstraTestWire.filled(28, 0xAA))
            .toByteArray();
    assertEquals(
        DijkstraWitnessSet.Novelty.NONE,
        DijkstraWitnessSet.recognise(rawWits),
        "a huge native-script tag is not the Dijkstra guard arm");
  }

  @Test
  void recogniseDoesNotTruncateAHugeRedeemerTagIntoTheGuardingRedeemer() {
    byte[] rawWits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(5) // redeemers (Conway map form)
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(4_294_967_302L) // 2^32 + 6
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(0)
            .toByteArray();
    assertEquals(
        DijkstraWitnessSet.Novelty.NONE,
        DijkstraWitnessSet.recognise(rawWits),
        "a huge redeemer tag is not the Dijkstra guarding redeemer");
  }

  @Test
  void recogniseStillFindsTheGenuineGuardingRedeemer() {
    byte[] rawWits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(5)
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(6) // guarding
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(0)
            .toByteArray();
    assertEquals(
        DijkstraWitnessSet.Novelty.GUARDING_REDEEMER, DijkstraWitnessSet.recognise(rawWits));
  }

  // ---- (b) ordered-set / map-key distinctness --------------------------------

  @Test
  void duplicateSubTransactionElementIsRejected() {
    byte[] subBody =
        DijkstraTestWire.subTransactionBody(DijkstraTestWire.filled(32, 0xB2), 0, ADDRESS, 500_000);
    byte[] sub = DijkstraTestWire.tx3(subBody, vkeyWitnessSet(subBody));
    byte[] oset =
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(2)
            .writeEncoded(sub)
            .writeEncoded(sub) // the SAME sub_transaction twice
            .toByteArray();

    com.zw3rk.bean.cbor.CborException e =
        assertThrows(
            com.zw3rk.bean.cbor.CborException.class,
            () -> SubTransaction.decodeOrderedSet(oset));
    assertTrue(
        e.getMessage().contains("duplicate"),
        "an oset must reject a repeated element, was: " + e.getMessage());
  }

  @Test
  void distinctSubTransactionElementsAreAccepted() {
    byte[] firstBody =
        DijkstraTestWire.subTransactionBody(DijkstraTestWire.filled(32, 0xB2), 0, ADDRESS, 500_000);
    byte[] secondBody =
        DijkstraTestWire.subTransactionBody(DijkstraTestWire.filled(32, 0xC3), 0, ADDRESS, 500_000);
    byte[] oset =
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(2)
            .writeEncoded(DijkstraTestWire.tx3(firstBody, vkeyWitnessSet(firstBody)))
            .writeEncoded(DijkstraTestWire.tx3(secondBody, vkeyWitnessSet(secondBody)))
            .toByteArray();

    List<SubTransaction> subs = SubTransaction.decodeOrderedSet(oset);
    assertEquals(2, subs.size(), "two distinct sub-transactions decode in wire order");
  }

  @Test
  void duplicateDirectDepositRewardAccountIsRejected() {
    byte[] account = rewardAccount();
    byte[] deposits =
        new CborWriter()
            .writeMapHeader(2)
            .writeBytes(account)
            .writeUInt(1_000_000)
            .writeBytes(account) // the SAME reward_account key twice
            .writeUInt(2_000_000)
            .toByteArray();

    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> DirectDeposits.decode(deposits));
    assertTrue(
        e.getMessage().contains("duplicate"), "a map key must not repeat, was: " + e.getMessage());
  }

  @Test
  void distinctDirectDepositRewardAccountsAreAccepted() {
    byte[] first = rewardAccount();
    byte[] second = rewardAccount();
    second[28] = 0x01; // a different credential
    byte[] deposits =
        new CborWriter()
            .writeMapHeader(2)
            .writeBytes(first)
            .writeUInt(1_000_000)
            .writeBytes(second)
            .writeUInt(2_000_000)
            .toByteArray();
    assertEquals(2, DirectDeposits.decode(deposits).entries().size());
  }

  // ---- (c) the min-fee / max-size base --------------------------------------

  @Test
  void bothMempoolArityFormsAreChargedTheSameSizeBase() {
    // The ledger charges min-fee and maxTxSize against toCBORForSizeComputation (Alonzo Tx.hs) —
    // `encodeListLen 3 <> body <> wits <> encodeNullStrictMaybe aux` — which EXCLUDES the
    // deprecated
    // is_valid flag (see ConwayBlockBody.BlockTransaction#size()). So the 4-element mempool form of
    // a
    // transaction must be charged exactly the 3-element size, one byte less than its own wire
    // length.
    byte[] inputTxId = DijkstraTestWire.filled(32, 0xAB);
    byte[] rawBody = DijkstraTestWire.conwayShapedBody(inputTxId, 0, ADDRESS, 1_000_000, 0);
    byte[] rawWits = vkeyWitnessSet(rawBody);
    int sizeBase =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(rawBody)
            .writeEncoded(rawWits)
            .writeNull()
            .toByteArray()
            .length;

    byte[] three = DijkstraTestWire.tx3(rawBody, rawWits);
    byte[] four =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(rawBody)
            .writeEncoded(rawWits)
            .writeBool(true) // the deprecated is_valid
            .writeNull()
            .toByteArray();
    assertEquals(sizeBase, three.length, "the native 3-element form IS the size base");
    assertEquals(sizeBase + 1, four.length, "the mempool form carries one extra is_valid byte");

    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(inputTxId, 0), new UtxoEntry(1_000_000, payCred(), MultiAsset.EMPTY));
    DijkstraLedgerValidator atLimit =
        new DijkstraLedgerValidator(
            input -> Optional.ofNullable(utxo.get(input)),
            new ProtocolParams(0, 0, 0, 0, sizeBase));
    assertDoesNotThrow(
        () -> atLimit.validate(DijkstraTx.decodeTransaction(three)),
        "the 3-element form is exactly at maxTxSize");
    assertDoesNotThrow(
        () -> atLimit.validate(DijkstraTx.decodeTransaction(four)),
        "the 4-element mempool form must be charged the SAME size (is_valid is not in the base)");

    DijkstraLedgerValidator belowLimit =
        new DijkstraLedgerValidator(
            input -> Optional.ofNullable(utxo.get(input)),
            new ProtocolParams(0, 0, 0, 0, sizeBase - 1));
    assertThrows(
        RuntimeException.class,
        () -> belowLimit.validate(DijkstraTx.decodeTransaction(three)),
        "one byte under the base, both forms are over maxTxSize");
    assertThrows(
        RuntimeException.class, () -> belowLimit.validate(DijkstraTx.decodeTransaction(four)));
  }

  // ---- fixtures --------------------------------------------------------------

  private static byte[] vkeyWitnessSet(byte[] rawBody) {
    return DijkstraTestWire.vkeyWitnessSet(DijkstraTestWire.vkey(), Blake2b.hash256(rawBody));
  }

  private static Credential payCred() {
    return DijkstraTestWire.payCred();
  }

  /** {@code 0xE0 || 28-byte stake key hash} — a testnet key-hash reward account. */
  private static byte[] rewardAccount() {
    byte[] a = new byte[29];
    Arrays.fill(a, (byte) 0x77);
    a[0] = (byte) 0xE0;
    return a;
  }
}
