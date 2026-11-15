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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;

/** ADR-04 bootstrap authorization on the local-submission/mempool acceptance path. */
final class BootstrapWitnessMempoolTest {

  private static final byte[] ATTRIBUTES = {(byte) 0xa0}; // empty map: Byron mainnet
  private static final byte[] SEED_A = filled(32, 0x11);
  private static final byte[] SEED_B = filled(32, 0x22);
  private static final byte[] CHAIN_A = filled(32, 0x33);
  private static final byte[] CHAIN_B = filled(32, 0x44);
  private static final Transaction.Input INPUT =
      new Transaction.Input(Blake2b.hash256(new byte[] {0x55}), 0);
  private static final Transaction.Input COLLATERAL_INPUT =
      new Transaction.Input(Blake2b.hash256(new byte[] {0x56}), 1);

  @Test
  void ownerGateRejectsEveryMalformedOrUnauthorizedBootstrapSpendWithoutChangingState() {
    DecodedSpend spend = validSpend();
    byte[] txId = spend.transaction().txId();
    WitnessSet.BootstrapWitness.Valid a = witness(SEED_A, CHAIN_A, ATTRIBUTES, txId);
    WitnessSet.BootstrapWitness.Valid b = witness(SEED_B, CHAIN_B, ATTRIBUTES, txId);
    byte[] badSignature = a.signature().clone();
    badSignature[0] ^= 1;
    WitnessSet.BootstrapWitness.Valid swapped =
        new WitnessSet.BootstrapWitness.Valid(
            a.vkey(), b.signature(), a.chainCode(), a.attributesCbor());
    WitnessSet.BootstrapWitness.Valid invalidSignature =
        new WitnessSet.BootstrapWitness.Valid(
            a.vkey(), badSignature, a.chainCode(), a.attributesCbor());
    Addresses.PaymentAddress validAddress =
        Addresses.decodePaymentAddress(bootstrapAddress(a.addressRoot(), ATTRIBUTES));
    byte[] crcBad = bootstrapAddress(a.addressRoot(), ATTRIBUTES);
    crcBad[crcBad.length - 1] ^= 1;

    List<RejectionCase> cases =
        List.of(
            new RejectionCase("absent witness", validAddress, List.of()),
            new RejectionCase("wrong witness", validAddress, List.of(b)),
            new RejectionCase("swapped signature", validAddress, List.of(swapped)),
            new RejectionCase(
                "malformed witness",
                validAddress,
                List.of(
                    new WitnessSet.BootstrapWitness.Malformed(new byte[] {(byte) 0x80}, "bad"))),
            new RejectionCase("bad signature", validAddress, List.of(invalidSignature)),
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
                Addresses.decodePaymentAddress(bootstrapAddress(a.addressRoot(), ATTRIBUTES, 2)),
                List.of(a)),
            new RejectionCase("wrong bootstrap network", validAddress, List.of(a), 0));

    for (RejectionCase testCase : cases) {
      Map<Transaction.Input, UtxoEntry> base = bootstrapBase(testCase.address());
      Mempool mempool = new Mempool(base, new ProtocolParams(0, 0), testCase.networkId(), 1 << 20);
      mempool.setBootstrapWitnessEnforce(true);

      assertFalse(
          mempool.add(tx(spend, testCase.witnesses())), testCase.name() + " must be rejected");
      assertEquals(0, mempool.size(), testCase.name() + " must not enter the mempool");
      assertEquals(1, base.size(), testCase.name() + " must not mutate the parent UTxO");
      assertTrue(base.containsKey(INPUT), testCase.name() + " must leave the input unspent");
    }
  }

  @Test
  void ownerGateAcceptsValidBootstrapAndOrdinaryShelleyScriptSpends() {
    DecodedSpend spend = validSpend();
    byte[] txId = spend.transaction().txId();
    WitnessSet.BootstrapWitness.Valid witness = witness(SEED_A, CHAIN_A, ATTRIBUTES, txId);
    Addresses.PaymentAddress address =
        Addresses.decodePaymentAddress(bootstrapAddress(witness.addressRoot(), ATTRIBUTES));
    Mempool bootstrap = new Mempool(bootstrapBase(address), null, 1, 1 << 20);
    bootstrap.setBootstrapWitnessEnforce(true);

    assertTrue(
        bootstrap.add(tx(spend, List.of(witness, witness))),
        "pre-PV12 ledger semantics collapse equal bootstrap roots");
    assertEquals(1, bootstrap.size());

    byte[] vkey = Ed25519.derivePublicKey(SEED_B);
    Credential key = Credential.keyHash(Blake2b.hash224(vkey));
    Map<Transaction.Input, UtxoEntry> keyBase = new HashMap<>();
    keyBase.put(INPUT, new UtxoEntry(1_000, key, MultiAsset.EMPTY));
    Mempool shelleyKey = new Mempool(keyBase, null, 1, 1 << 20);
    shelleyKey.setBootstrapWitnessEnforce(true);

    assertTrue(
        shelleyKey.add(
            tx(
                spend,
                List.of(),
                List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED_B, txId))),
                List.of())));

    byte[] rawScript = {(byte) 0x82, 0x01, (byte) 0x80}; // script_all []
    NativeScript nativeScript = new NativeScript.All(List.of());
    byte[] scriptHash = NativeScript.hashOf(rawScript);
    Credential script = Credential.scriptHash(scriptHash);
    Map<Transaction.Input, UtxoEntry> shelleyBase = new HashMap<>();
    shelleyBase.put(INPUT, new UtxoEntry(1_000, script, MultiAsset.EMPTY));
    Mempool shelley = new Mempool(shelleyBase, null, 1, 1 << 20);
    shelley.setBootstrapWitnessEnforce(true);

    assertTrue(
        shelley.add(
            tx(
                spend,
                List.of(),
                List.of(),
                List.of(new WitnessSet.NativeScriptWitness(scriptHash, nativeScript, rawScript)))));
    assertEquals(1, shelley.size());
  }

  @Test
  void prePv12DuplicateBootstrapRootsKeepTheLaterWitness() {
    DecodedSpend spend = validSpend();
    byte[] txId = spend.transaction().txId();
    WitnessSet.BootstrapWitness.Valid valid = witness(SEED_A, CHAIN_A, ATTRIBUTES, txId);
    byte[] badSignature = valid.signature();
    badSignature[0] ^= 1;
    WitnessSet.BootstrapWitness.Valid invalid =
        new WitnessSet.BootstrapWitness.Valid(
            valid.vkey(), badSignature, valid.chainCode(), valid.attributesCbor());
    Addresses.PaymentAddress address =
        Addresses.decodePaymentAddress(bootstrapAddress(valid.addressRoot(), ATTRIBUTES));

    Map<Transaction.Input, UtxoEntry> rejectingBase = bootstrapBase(address);
    Mempool rejecting = new Mempool(rejectingBase, null, 1, 1 << 20);
    rejecting.setBootstrapWitnessEnforce(true);
    assertFalse(
        rejecting.add(tx(spend, List.of(valid, invalid))),
        "Data.Set.fromList retains the later equal-root witness");
    assertEquals(1, rejectingBase.size(), "rejection must not mutate the parent UTxO");
    assertTrue(rejectingBase.containsKey(INPUT));

    Mempool accepting = new Mempool(bootstrapBase(address), null, 1, 1 << 20);
    accepting.setBootstrapWitnessEnforce(true);
    assertTrue(
        accepting.add(tx(spend, List.of(invalid, valid))),
        "a later valid equal-root witness replaces the earlier invalid one");
  }

  @Test
  void explicitEmptyKey2IsOnlyRejectedWhenTheOwnerGateIsOn() {
    DecodedSpend spend = validSpend();
    byte[] rawScript = {(byte) 0x82, 0x01, (byte) 0x80}; // script_all []
    byte[] scriptHash = NativeScript.hashOf(rawScript);
    WitnessSet explicitEmpty = nativeWitnessSet(rawScript, true);
    WitnessSet absent = nativeWitnessSet(rawScript, false);

    Mempool off = new Mempool(scriptBase(scriptHash), null, 1, 1 << 20);
    assertTrue(off.add(MempoolTxs.ofParts(spend.transaction(), spend.bodyBytes(), explicitEmpty)));

    Mempool enabledEmpty = new Mempool(scriptBase(scriptHash), null, 1, 1 << 20);
    enabledEmpty.setBootstrapWitnessEnforce(true);
    assertFalse(
        enabledEmpty.add(
            MempoolTxs.ofParts(spend.transaction(), spend.bodyBytes(), explicitEmpty)));

    Mempool enabledAbsent = new Mempool(scriptBase(scriptHash), null, 1, 1 << 20);
    enabledAbsent.setBootstrapWitnessEnforce(true);
    assertTrue(
        enabledAbsent.add(MempoolTxs.ofParts(spend.transaction(), spend.bodyBytes(), absent)));
  }

  /**
   * X16: a key-2 item that is not a bootstrap witness fails the witness set ({@code
   * decodeRecordNamed "BootstrapWitness" (const 4)}, cardano-ledger {@code a8202cd7f3} {@code
   * Keys/Bootstrap.hs:109-113}), so the decoder no longer yields a {@code Malformed} item. The
   * gate-off posture of the mempool toward a witness set that holds one, built here by hand, and
   * toward an address whose authorization is unavailable is unchanged.
   */
  @Test
  void defaultOffIgnoresMalformedKey2AndUnavailableAddressAuthorization() {
    DecodedSpend spend = validSpend();
    assertThrows(
        RuntimeException.class,
        () ->
            ConwayTx.decodeWitnessSet(
                new CborWriter()
                    .writeMapHeader(1)
                    .writeUInt(2)
                    .writeArrayHeader(1)
                    .writeUInt(0)
                    .toByteArray()));
    WitnessSet malformedWitnesses =
        new WitnessSet(
            List.of(),
            List.of(new WitnessSet.BootstrapWitness.Malformed(new byte[] {0}, "bad")),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of());
    Addresses.PaymentAddress malformedAddress =
        Addresses.decodePaymentAddress(new byte[] {(byte) 0x82});

    Map<Transaction.Input, UtxoEntry> malformedBase = bootstrapBase(malformedAddress);
    Mempool malformed = new Mempool(malformedBase, null, 1, 1 << 20);
    assertTrue(
        malformed.add(
            MempoolTxs.ofParts(spend.transaction(), spend.bodyBytes(), malformedWitnesses)),
        "gate OFF preserves acceptance even when key 2 and the address are malformed");

    Map<Transaction.Input, UtxoEntry> legacyBase = new HashMap<>();
    legacyBase.put(INPUT, new UtxoEntry(1_000, null, MultiAsset.EMPTY));
    Mempool legacy = new Mempool(legacyBase, null, 1, 1 << 20);
    assertTrue(
        legacy.add(MempoolTxs.ofParts(spend.transaction(), spend.bodyBytes(), malformedWitnesses)),
        "gate OFF preserves acceptance for a legacy null-address UTxO entry");
  }

  @Test
  void bootstrapRootAuthorizesNeededKeysButNotNativeScriptSignatures() {
    DecodedSpend spend = validSpend();
    WitnessSet.BootstrapWitness.Valid witness =
        witness(SEED_A, CHAIN_A, ATTRIBUTES, spend.transaction().txId());

    Map<Transaction.Input, UtxoEntry> keyBase = new HashMap<>();
    keyBase.put(
        INPUT, new UtxoEntry(1_000, Credential.keyHash(witness.addressRoot()), MultiAsset.EMPTY));
    Mempool keySpend = new Mempool(keyBase, null, 1, 1 << 20);
    keySpend.setBootstrapWitnessEnforce(true);
    assertTrue(
        keySpend.add(tx(spend, List.of(witness))),
        "pinned UTXOW includes bootstrap roots in needed key-hash authorization");

    byte[] rawScript =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(witness.addressRoot())
            .toByteArray();
    NativeScript nativeScript = new NativeScript.Signature(witness.addressRoot());
    byte[] scriptHash = NativeScript.hashOf(rawScript);
    Map<Transaction.Input, UtxoEntry> scriptBase = new HashMap<>();
    scriptBase.put(
        INPUT, new UtxoEntry(1_000, Credential.scriptHash(scriptHash), MultiAsset.EMPTY));
    Mempool scriptSpend = new Mempool(scriptBase, null, 1, 1 << 20);
    scriptSpend.setBootstrapWitnessEnforce(true);
    assertFalse(
        scriptSpend.add(
            tx(
                spend,
                List.of(witness),
                List.of(),
                List.of(new WitnessSet.NativeScriptWitness(scriptHash, nativeScript, rawScript)))),
        "bootstrap roots do not enter native-script signer evaluation");
  }

  @Test
  void bootstrapCollateralRequiresMissingBadAndValidAuthorizationAtAdmission() {
    DecodedSpend spend = spend(COLLATERAL_INPUT);
    byte[] txId = spend.transaction().txId();
    WitnessSet.BootstrapWitness.Valid valid = witness(SEED_A, CHAIN_A, ATTRIBUTES, txId);
    byte[] badSignature = valid.signature();
    badSignature[0] ^= 1;
    WitnessSet.BootstrapWitness.Valid invalid =
        new WitnessSet.BootstrapWitness.Valid(
            valid.vkey(), badSignature, valid.chainCode(), valid.attributesCbor());
    Addresses.PaymentAddress bootstrap =
        Addresses.decodePaymentAddress(bootstrapAddress(valid.addressRoot(), ATTRIBUTES));
    byte[] regularVkey = Ed25519.derivePublicKey(SEED_B);
    WitnessSet.VkeyWitness regularWitness =
        new WitnessSet.VkeyWitness(regularVkey, Ed25519.sign(SEED_B, txId));

    for (List<WitnessSet.BootstrapWitness> rejected :
        List.of(
            List.<WitnessSet.BootstrapWitness>of(),
            List.<WitnessSet.BootstrapWitness>of(invalid))) {
      Map<Transaction.Input, UtxoEntry> base =
          shelleyRegularWithBootstrapCollateral(regularVkey, bootstrap);
      Mempool mempool = new Mempool(base, null, 1, 1 << 20);
      mempool.setBootstrapWitnessEnforce(true);
      assertFalse(mempool.add(tx(spend, rejected, List.of(regularWitness), List.of())));
      assertEquals(2, base.size(), "rejection must not mutate the parent UTxO");
    }

    Mempool accepted =
        new Mempool(
            shelleyRegularWithBootstrapCollateral(regularVkey, bootstrap), null, 1, 1 << 20);
    accepted.setBootstrapWitnessEnforce(true);
    assertTrue(accepted.add(tx(spend, List.of(valid), List.of(regularWitness), List.of())));
  }

  @Test
  void prePv12AcceptsAndHashesTheExactNon32ByteChainCode() {
    DecodedSpend spend = validSpend();
    byte[] chainCode = filled(17, 0x5A);
    WitnessSet.BootstrapWitness.Valid produced =
        witness(SEED_A, chainCode, ATTRIBUTES, spend.transaction().txId());
    byte[] wire =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(2)
            .writeArrayHeader(1)
            .writeArrayHeader(4)
            .writeBytes(produced.vkey())
            .writeBytes(produced.signature())
            .writeBytes(chainCode)
            .writeBytes(ATTRIBUTES)
            .toByteArray();
    WitnessSet decoded = ConwayTx.decodeWitnessSet(wire);
    WitnessSet.BootstrapWitness.Valid retained =
        org.junit.jupiter.api.Assertions.assertInstanceOf(
            WitnessSet.BootstrapWitness.Valid.class, decoded.bootstrapWitnesses().get(0));
    assertTrue(retained.verifySignature(spend.transaction().txId()));
    assertTrue(Arrays.equals(produced.addressRoot(), retained.addressRoot()));
    Addresses.PaymentAddress address =
        Addresses.decodePaymentAddress(bootstrapAddress(retained.addressRoot(), ATTRIBUTES));

    Mempool off = new Mempool(bootstrapBase(address), null, 1, 1 << 20);
    assertTrue(off.add(MempoolTxs.ofParts(spend.transaction(), spend.bodyBytes(), decoded)));

    Mempool on = new Mempool(bootstrapBase(address), null, 1, 1 << 20);
    on.setBootstrapWitnessEnforce(true);
    assertTrue(
        on.add(MempoolTxs.ofParts(spend.transaction(), spend.bodyBytes(), decoded)),
        "pre-PV12 ChainCode decoding hashes the exact bytes without a length restriction");
  }

  @Test
  void gateOffStillRequiresTheBootstrapWitnessOfAByronInput() {
    DecodedSpend spend = validSpend();
    byte[] txId = spend.transaction().txId();
    WitnessSet.BootstrapWitness.Valid witness = witness(SEED_A, CHAIN_A, ATTRIBUTES, txId);
    Addresses.PaymentAddress address =
        Addresses.decodePaymentAddress(bootstrapAddress(witness.addressRoot(), ATTRIBUTES));
    Mempool mempool = new Mempool(bootstrapBase(address), null, 1, 1 << 20);

    assertFalse(
        mempool.add(tx(spend, List.of())),
        "C2: the owner gate is default-off, and a Byron input still needs its bootstrap witness");
    assertTrue(
        mempool.add(tx(spend, List.of(witness))),
        "the witnessed spend is admitted with the gate off");
  }

  /** Byron testnet attributes: {2: protocol magic 1097911063}, which reads as network id 0. */
  private static final byte[] TESTNET_ATTRIBUTES =
      java.util.HexFormat.of().parseHex("a102451a4170cb17");

  @Test
  void hc39OwnerGateSpendsAByronInputOfAnotherNetwork() {
    // HC39 (-): upstream judges no spent input's network (validateWrongNetwork is outputs-only,
    // cardano-ledger a8202cd7f3 Shelley/Rules/Utxo.hs:478-492); a Byron input is authorized by its
    // root alone. The gate refused this testnet-attributed input on a mainnet (id 1) mempool.
    DecodedSpend spend = validSpend();
    WitnessSet.BootstrapWitness.Valid witness =
        witness(SEED_A, CHAIN_A, TESTNET_ATTRIBUTES, spend.transaction().txId());
    Addresses.PaymentAddress address =
        Addresses.decodePaymentAddress(bootstrapAddress(witness.addressRoot(), TESTNET_ATTRIBUTES));
    assertEquals(0, ((Addresses.PaymentAddress.Bootstrap) address).networkId());
    // Real parameters: a null set builds a validator without a network, which skips the arm.
    Mempool mempool = new Mempool(bootstrapBase(address), new ProtocolParams(0, 0), 1, 1 << 20);
    mempool.setBootstrapWitnessEnforce(true);
    assertTrue(mempool.add(tx(spend, List.of(witness))), "a cross-network Byron input spends");
  }

  @Test
  void hc40RequiredSignerAnsweredByABootstrapWitnessIsWitnessed() {
    // HC40 (-): keyHashWitnessesTxWits unions every bootstrap witness's key hash (cardano-ledger
    // a8202cd7f3 Core.hs:542-548), so a required signer equal to a bootstrap witness's root is
    // witnessed. With the gate off bean matched required signers against vkey hashes only.
    byte[] probe = validSpend().transaction().txId(); // any id: only the root is read here
    byte[] rootB = witness(SEED_B, CHAIN_B, ATTRIBUTES, probe).addressRoot();
    DecodedSpend spend = spendRequiring(rootB);
    byte[] txId = spend.transaction().txId();
    WitnessSet.BootstrapWitness.Valid a = witness(SEED_A, CHAIN_A, ATTRIBUTES, txId);
    WitnessSet.BootstrapWitness.Valid b = witness(SEED_B, CHAIN_B, ATTRIBUTES, txId);
    Addresses.PaymentAddress address =
        Addresses.decodePaymentAddress(bootstrapAddress(a.addressRoot(), ATTRIBUTES));
    Mempool mempool = new Mempool(bootstrapBase(address), null, 1, 1 << 20);
    assertTrue(mempool.add(tx(spend, List.of(a, b))), "the bootstrap witness answers the signer");
  }

  @Test
  void hc40RequiredSignerNeedsAVerifyingBootstrapWitness() {
    // HC40 (+) controls: without the witness, or with one whose signature does not verify, the
    // required signer is still missing.
    byte[] probe = validSpend().transaction().txId();
    byte[] rootB = witness(SEED_B, CHAIN_B, ATTRIBUTES, probe).addressRoot();
    DecodedSpend spend = spendRequiring(rootB);
    byte[] txId = spend.transaction().txId();
    WitnessSet.BootstrapWitness.Valid a = witness(SEED_A, CHAIN_A, ATTRIBUTES, txId);
    WitnessSet.BootstrapWitness.Valid forged = witness(SEED_B, CHAIN_B, ATTRIBUTES, probe);
    Addresses.PaymentAddress address =
        Addresses.decodePaymentAddress(bootstrapAddress(a.addressRoot(), ATTRIBUTES));
    Mempool absent = new Mempool(bootstrapBase(address), null, 1, 1 << 20);
    assertFalse(absent.add(tx(spend, List.of(a))), "no witness answers the required signer");
    Mempool bad = new Mempool(bootstrapBase(address), null, 1, 1 << 20);
    assertFalse(bad.add(tx(spend, List.of(a, forged))), "a forged bootstrap witness answers none");
  }

  /** {@link #validSpend} plus required_signers (key 14) = {@code [signer]}. */
  private static DecodedSpend spendRequiring(byte[] signer) {
    byte[] outputAddress = filled(29, 0);
    outputAddress[0] = 0x61; // enterprise key address, mainnet
    byte[] body =
        new CborWriter()
            .writeMapHeader(4)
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
            .writeUInt(14)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeBytes(signer)
            .toByteArray();
    return new DecodedSpend(ConwayTx.decodeBody(body), body);
  }

  private static Mempool.Tx tx(
      DecodedSpend spend, List<WitnessSet.BootstrapWitness> bootstrapWitnesses) {
    return tx(spend, bootstrapWitnesses, List.of(), List.of());
  }

  private static Mempool.Tx tx(
      DecodedSpend spend,
      List<WitnessSet.BootstrapWitness> bootstrapWitnesses,
      List<WitnessSet.VkeyWitness> vkeyWitnesses,
      List<WitnessSet.NativeScriptWitness> nativeScripts) {
    WitnessSet witnesses =
        new WitnessSet(
            vkeyWitnesses,
            bootstrapWitnesses,
            nativeScripts,
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of());
    return MempoolTxs.ofParts(spend.transaction(), spend.bodyBytes(), witnesses);
  }

  /** Build, hash, and decode the exact transaction body used by every signature in this suite. */
  private static DecodedSpend validSpend() {
    return spend(null);
  }

  private static DecodedSpend spend(Transaction.Input collateralInput) {
    byte[] outputAddress = com.zw3rk.bean.testkit.TestAddresses.enterprise(0);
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

  private static WitnessSet nativeWitnessSet(byte[] rawScript, boolean explicitEmptyBootstrap) {
    CborWriter writer =
        new CborWriter()
            .writeMapHeader(explicitEmptyBootstrap ? 2 : 1)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(rawScript);
    if (explicitEmptyBootstrap) {
      writer.writeUInt(2).writeArrayHeader(0);
    }
    // Decoded at protocol version 8: from 9 a present empty key 2 does not decode (J2), and below
    // it the empty field is legal and kept as present.
    return ConwayTx.decodeWitnessSet(writer.toByteArray(), 8);
  }

  private static Map<Transaction.Input, UtxoEntry> scriptBase(byte[] scriptHash) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(INPUT, new UtxoEntry(1_000, Credential.scriptHash(scriptHash), MultiAsset.EMPTY));
    return base;
  }

  private static Map<Transaction.Input, UtxoEntry> shelleyRegularWithBootstrapCollateral(
      byte[] regularVkey, Addresses.PaymentAddress bootstrap) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(
        INPUT,
        new UtxoEntry(1_000, Credential.keyHash(Blake2b.hash224(regularVkey)), MultiAsset.EMPTY));
    base.put(
        COLLATERAL_INPUT,
        new UtxoEntry(500, null, null, MultiAsset.EMPTY, null, null, null, null, 0, bootstrap));
    return base;
  }

  private static Map<Transaction.Input, UtxoEntry> bootstrapBase(Addresses.PaymentAddress address) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(
        INPUT,
        new UtxoEntry(1_000, null, null, MultiAsset.EMPTY, null, null, null, null, 0, address));
    return base;
  }

  private static WitnessSet.BootstrapWitness.Valid witness(
      byte[] seed, byte[] chainCode, byte[] attributes, byte[] txId) {
    byte[] vkey = Ed25519.derivePublicKey(seed);
    return new WitnessSet.BootstrapWitness.Valid(
        vkey, Ed25519.sign(seed, txId), chainCode, attributes);
  }

  private static byte[] bootstrapAddress(byte[] root, byte[] attributes) {
    return bootstrapAddress(root, attributes, 0);
  }

  private static byte[] bootstrapAddress(byte[] root, byte[] attributes, int addressType) {
    byte[] payload =
        new CborWriter()
            .writeArrayHeader(3)
            .writeBytes(root)
            .writeEncoded(attributes)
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
