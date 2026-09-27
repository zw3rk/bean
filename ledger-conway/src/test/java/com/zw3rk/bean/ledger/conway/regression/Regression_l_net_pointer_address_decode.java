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
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * L-NET-POINTER: output addresses decode as upstream's {@code fromCborBothAddr} decodes them in
 * each era (cardano-ledger {@code a8202cd7f3}, {@code libs/cardano-ledger-core/src/Cardano/Ledger/
 * Address.hs}). bean accepted any pointer address (types 4/5) of 32 bytes or more, never checked
 * the unused header bits, and required exact lengths for base and enterprise addresses even before
 * Babbage, where upstream allows trailing bytes.
 *
 * <p>The mempool path enforces the upstream verdict. The block path rejects only what the older
 * check also rejects, and counts the tightening as {@link MonitoredRule#OUTPUT_ADDRESS}.
 */
final class Regression_l_net_pointer_address_decode {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] SEED = new byte[32];

  static {
    Arrays.fill(SEED, (byte) 0x12);
  }

  /** CIP-19 test vector {@code addr_test1gz2fxv2umyhttkxyxp8x0dlpdt3k6cwng5pxj3jhsydzer5pnz75xxcrzqf96k}. */
  private static final byte[] CIP19_POINTER_TESTNET =
      HEX.parseHex("409493315cd92eb5d8c4304e67b7e16ae36d61d34502694657811a2c8e8198bd431b03");

  private static byte[] varWord(long value) {
    ByteArrayOutputStream groups = new ByteArrayOutputStream();
    do {
      groups.write((int) (value & 0x7f));
      value >>>= 7;
    } while (value != 0);
    byte[] le = groups.toByteArray();
    byte[] out = new byte[le.length];
    for (int i = 0; i < le.length; i++) {
      out[i] = (byte) (le[le.length - 1 - i] | (i == le.length - 1 ? 0 : 0x80));
    }
    return out;
  }

  private static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] part : parts) {
      out.writeBytes(part);
    }
    return out.toByteArray();
  }

  private static byte[] pointer(byte[] slot, byte[] txIx, byte[] certIx) {
    byte[] prefix = new byte[29];
    prefix[0] = 0x40; // pointer, key payment, testnet
    Arrays.fill(prefix, 1, 29, (byte) 0xAA);
    return concat(prefix, slot, txIx, certIx);
  }

  private static byte[] pointer(long slot, long txIx, long certIx) {
    return pointer(varWord(slot), varWord(txIx), varWord(certIx));
  }

  private static byte[] enterprise(int header) {
    byte[] addr = new byte[29];
    addr[0] = (byte) header;
    Arrays.fill(addr, 1, 29, (byte) 0xAA);
    return addr;
  }

  private static byte[] base() {
    byte[] addr = new byte[57];
    Arrays.fill(addr, 1, 57, (byte) 0xBB);
    return addr;
  }

  private static byte[] plusOne(byte[] address) {
    return concat(address, new byte[] {0});
  }

  private static void accepted(byte[] address, int... majors) {
    for (int major : majors) {
      assertNull(Addresses.outputAddressViolation(address, major), "PV" + major);
    }
  }

  private static void refused(byte[] address, int... majors) {
    for (int major : majors) {
      assertNotNull(Addresses.outputAddressViolation(address, major), "PV" + major);
    }
  }

  // ---- the decode itself -------------------------------------------------------------------

  /** (+) The CIP-19 pointer vector and a well-formed pointer decode in every era. */
  @Test
  void wellFormedPointersDecodeEverywhere() {
    accepted(CIP19_POINTER_TESTNET, 2, 5, 7, 8, 9, 11, 12);
    accepted(pointer(0xFFFF_FFFFL, 0xFFFF, 0xFFFF), 2, 5, 7, 8, 9, 11, 12);
    // A redundant leading zero group is fine while the group count stays within bounds.
    accepted(pointer(varWord(5), new byte[] {(byte) 0x80, 0x01}, varWord(0)), 7, 9, 11);
  }

  /**
   * (+/−) Real mainnet pointer outputs, as created on chain (transaction bytes from Koios, verified
   * by their transaction ids). Mary and Alonzo accepted the three over-wide pointers
   * ({@code decodePtrLenient}); from PV9 upstream refuses them. The other one is a well-formed
   * Babbage pointer that every era accepts.
   */
  @Test
  void realMainnetPointerOutputsDecodeAsInTheirEra() {
    // tx 8205754272baa439…#0, epoch 264 (Mary): tx index 526450 does not fit 16 bits.
    byte[] txIx19 =
        HEX.parseHex("412813b99a80cfb3f1cf95653b169b17035963544837b7ce33d30710a8e710a09072c78ccf01");
    // tx 9a47e091709e4fe1…#0, epoch 258 (Mary): slot 16292793057 does not fit 32 bits.
    byte[] slot34 =
        HEX.parseHex("412813b99a80cfb4024374bd0f502959485aa56e0648564ff805f2e51bbcd9819561bddc6614");
    // tx cc8ad5a5ef2844cd…#0, epoch 306 (Alonzo): over-wide pointer fields.
    byte[] alonzo =
        HEX.parseHex("412813b99a80cfb3e78fe7f70c12eebb396eba6911987857163b96d63de54df75086fff9e36b");
    for (byte[] address : List.of(txIx19, slot34, alonzo)) {
      accepted(address, 4, 5, 7, 8);
      refused(address, 9, 11);
    }
    // tx ec11f77ab9b867a4…#0, epoch 403 (Babbage).
    accepted(
        HEX.parseHex("51c37b1b5dc0669f1d3c61a6fddb2e8fde96be87b881c60bce8e8d542f8198bd431b03"),
        4, 7, 9, 11);
  }

  /** (−/+) Bytes after a pointer: allowed before PV7, refused from PV7. */
  @Test
  void trailingBytesAfterAPointerAreRefusedFromBabbage() {
    byte[] trailing = plusOne(CIP19_POINTER_TESTNET);
    accepted(trailing, 2, 5, 6);
    refused(trailing, 7, 8, 9, 11, 12);
  }

  /** (−/+) Over-wide pointer fields: normalised before PV9, refused from PV9. */
  @Test
  void overWidePointerFieldsAreRefusedFromConway() {
    byte[] slot33 = pointer(1L << 32, 0, 0);
    byte[] txIx17 = pointer(0, 1 << 16, 0);
    byte[] certIx17 = pointer(0, 0, 1 << 16);
    // Six groups for the slot; five groups at most are allowed.
    byte[] sixGroups = pointer(new byte[] {(byte) 0x80, (byte) 0x80, (byte) 0x80, (byte) 0x80,
        (byte) 0x80, 0x01}, varWord(0), varWord(0));
    for (byte[] address : List.of(slot33, txIx17, certIx17, sixGroups)) {
      accepted(address, 2, 5, 7, 8);
      refused(address, 9, 10, 11, 12);
    }
  }

  /** (−) A pointer whose last group never ends is refused in every era. */
  @Test
  void truncatedPointerIsRefusedEverywhere() {
    byte[] address = pointer(varWord(5), varWord(0), new byte[] {(byte) 0x81});
    refused(address, 2, 5, 7, 9, 11);
  }

  /** (−) Header bits 1-3 are unused; upstream refuses them in every era. */
  @ParameterizedTest
  @ValueSource(ints = {0x62, 0x64, 0x68, 0x02, 0x42})
  void unusedHeaderBitsAreRefusedEverywhere(int header) {
    byte[] address = (header & 0x40) == 0 ? base() : enterprise(header);
    address[0] = (byte) header;
    if ((header & 0x60) == 0x40) {
      address = pointer(0, 0, 0);
      address[0] = (byte) header;
    }
    refused(address, 2, 5, 7, 9, 11);
  }

  /** (−/+) Base and enterprise addresses with trailing bytes: allowed before PV7 only. */
  @Test
  void trailingBytesAfterBaseOrEnterpriseAreAllowedBeforeBabbage() {
    for (byte[] address : List.of(plusOne(base()), plusOne(enterprise(0x60)))) {
      accepted(address, 2, 5, 6);
      refused(address, 7, 9, 11);
    }
    accepted(base(), 2, 7, 9, 11);
    accepted(enterprise(0x61), 2, 7, 9, 11);
    refused(new byte[] {0x60, 1, 2}, 2, 7, 11);
  }

  // ---- the validator paths -----------------------------------------------------------------

  private static final Transaction.Input INPUT = new Transaction.Input(filledArray(32, 1), 0);

  private static byte[] filledArray(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }

  private static Transaction tx(byte[] address) {
    return new Transaction(
        Blake2b.hash256(address),
        List.of(INPUT),
        List.of(new Transaction.Output(address, Transaction.Value.ada(1_000_000))),
        0,
        0,
        0,
        Certificates.NONE,
        new Transaction.Collateral(List.of(), null, 0));
  }

  private static WitnessSet witness(Transaction tx) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    return new WitnessSet(List.of(new WitnessSet.VkeyWitness(vkey, Ed25519.sign(SEED, tx.txId()))));
  }

  private static LedgerValidator validator(int major) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    byte[] keyHash = Blake2b.hash224(Ed25519.derivePublicKey(SEED));
    utxo.put(INPUT, new UtxoEntry(1_000_000, Credential.keyHash(keyHash), MultiAsset.EMPTY));
    LedgerValidator validator = new LedgerValidator(utxo, null, 0);
    validator.setProtocolMajor(major);
    return validator;
  }

  private static ConwayBlockBody.BlockTransaction blockTx(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filledArray(20, 0), witness(tx), filledArray(10, 0), null, true);
  }

  /** (−) Admission refuses a pointer with a 17-bit tx index at PV11 (bean used to admit it). */
  @Test
  void admissionRefusesAnOverWidePointer() {
    Transaction tx = tx(pointer(0, 1 << 16, 0));
    ValidationException rejected =
        assertThrows(ValidationException.class, () -> validator(11).applyTransaction(tx, witness(tx)));
    assertTrue(rejected.getMessage().contains("malformed output address"), rejected.getMessage());
  }

  /** (+) Admission still accepts the CIP-19 pointer vector. */
  @Test
  void admissionAcceptsAWellFormedPointer() {
    Transaction tx = tx(CIP19_POINTER_TESTNET);
    assertDoesNotThrow(() -> validator(11).applyTransaction(tx, witness(tx)));
  }

  /**
   * (+) On the block path the tightening is counted, not rejected, unless the rule's block enforce
   * is on.
   */
  @Test
  void blockPathCountsTheTighteningAndEnforcesOnlyWhenAskedTo() {
    Transaction tx = tx(pointer(0, 1 << 16, 0));
    LedgerValidator monitoring = validator(11);
    monitoring.setBlockEnforce(MonitoredRule.OUTPUT_ADDRESS, false);
    assertDoesNotThrow(() -> monitoring.applyBlockTransaction(blockTx(tx)));
    assertEquals(1, monitoring.monitoredDivergenceCount(MonitoredRule.OUTPUT_ADDRESS));

    LedgerValidator enforcing = validator(11);
    enforcing.setBlockEnforce(MonitoredRule.OUTPUT_ADDRESS, true);
    assertThrows(ValidationException.class, () -> enforcing.applyBlockTransaction(blockTx(tx)));
  }

  /** (−) An address the older shape check refuses is still rejected on the block path. */
  @Test
  void blockPathStillRejectsWhatBothChecksRefuse() {
    Transaction tx = tx(new byte[] {0x60, 1, 2});
    LedgerValidator validator = validator(11);
    assertThrows(ValidationException.class, () -> validator.applyBlockTransaction(blockTx(tx)));
    assertEquals(0, validator.monitoredDivergenceCount(MonitoredRule.OUTPUT_ADDRESS));
  }

  /**
   * (+) A pre-Babbage block may carry a base address with trailing bytes: upstream decodes it with
   * {@code fromCborBackwardsBothAddr}. bean used to reject it.
   */
  @Test
  void preBabbageBlockAcceptsTrailingBytesAfterABaseAddress() {
    Transaction tx = tx(plusOne(base()));
    LedgerValidator alonzo = validator(6);
    assertDoesNotThrow(() -> alonzo.applyBlockTransaction(blockTx(tx)));
    assertEquals(0, alonzo.monitoredDivergenceCount(MonitoredRule.OUTPUT_ADDRESS));
  }

  /** (+) A Babbage block may carry an over-wide pointer: upstream normalises it before PV9. */
  @Test
  void babbageBlockAcceptsAnOverWidePointer() {
    Transaction tx = tx(pointer(1L << 32, 0, 0));
    LedgerValidator babbage = validator(8);
    babbage.setBlockEnforce(MonitoredRule.OUTPUT_ADDRESS, true);
    assertDoesNotThrow(() -> babbage.applyBlockTransaction(blockTx(tx)));
  }
}
