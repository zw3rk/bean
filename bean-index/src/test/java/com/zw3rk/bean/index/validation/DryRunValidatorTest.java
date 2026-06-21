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
package com.zw3rk.bean.index.validation;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The quarantined dry-run phase-1 validity labeller (Workstream D;
 * lode/plan/bean-sentry-enrichment-design.md §D). Asserts that
 *
 * <ul>
 *   <li>a balanced tx over a funding UTxO is labelled {@link ValidationResult.Accept} at the tip;
 *   <li>a tx spending a missing input is labelled {@link ValidationResult.Reject} carrying the
 *       structured {@link ConwayApplyTxErr.BadInputsUtxo} (a reject is a <em>signal at this
 *       tip</em>, never "invalid everywhere");
 *   <li>malformed CBOR is a {@code Reject} whose reason names the decode failure (never a crash);
 *   <li><b>QUARANTINE</b>: a validation that internally spends/produces never mutates the base UTxO
 *       map handed to the constructor — the dry run cannot contaminate a real mempool.
 * </ul>
 */
final class DryRunValidatorTest {

  private static final String NETWORK = "preview";
  private static final LedgerPoint TIP = new LedgerPoint(123, filled(32, 0xAB));

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A standalone Conway tx {@code [body, wits, true, null]} spending {@code input} (worth {@code
   * inputCoin}) into a single script-locked output (header 0x10, no vkey witness needed), paying
   * {@code fee}. Mirrors {@code MempoolTest.standaloneTxWithFee}. Returns the full standalone CBOR.
   */
  private static byte[] standaloneTx(Transaction.Input input, long inputCoin, long fee) {
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input.txId())
            .writeUInt(input.index())
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(filled(29, 0x10))
            .writeUInt(1)
            .writeUInt(inputCoin - fee) // conservation: input == output + fee
            .writeUInt(2) // fee
            .writeUInt(fee)
            .toByteArray();
    byte[] rawWits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** The body-only CBOR of {@link #standaloneTx}, so a test can derive the expected tx id. */
  private static byte[] rawBody(Transaction.Input input, long inputCoin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(input.txId())
        .writeUInt(input.index())
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(filled(29, 0x10))
        .writeUInt(1)
        .writeUInt(inputCoin - fee)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  private static Map<Transaction.Input, UtxoEntry> utxoWith(Transaction.Input input, long coin) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, UtxoEntry.ofCoin(coin));
    return utxo;
  }

  @Test
  void acceptsABalancedTxOverAFundingUtxo() {
    Transaction.Input funded = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> base = utxoWith(funded, 1_000_000);
    byte[] txCbor = standaloneTx(funded, 1_000_000, 0);
    byte[] expectedId = ConwayTx.txId(rawBody(funded, 1_000_000, 0));

    // No pparams (null) — fee/size/min-UTxO rules are skipped, so a 0-fee balanced tx accepts.
    DryRunValidator validator = new DryRunValidator(base, null, -1, null);
    ValidationResult result = validator.validateDryRun(txCbor, TIP, NETWORK);

    ValidationResult.Accept accept =
        assertInstanceOf(ValidationResult.Accept.class, result, "balanced tx must accept at tip");
    assertArrayEquals(expectedId, accept.txId(), "accept carries the real Conway txid");
    assertEquals(TIP, accept.tip());
    assertEquals(NETWORK, accept.network());
  }

  @Test
  void rejectsAMissingInputWithStructuredBadInputs() {
    Transaction.Input missing = new Transaction.Input(filled(32, 0x09), 0);
    // The base UTxO does NOT fund the input the tx spends.
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    byte[] txCbor = standaloneTx(missing, 1_000_000, 0);

    DryRunValidator validator = new DryRunValidator(base, null, -1, null);
    ValidationResult result = validator.validateDryRun(txCbor, TIP, NETWORK);

    ValidationResult.Reject reject =
        assertInstanceOf(
            ValidationResult.Reject.class, result, "spending a missing input must reject at tip");
    assertTrue(
        reject.rejectReason().contains("input not found in UTxO"),
        "reject reason names the failure: " + reject.rejectReason());
    assertTrue(reject.structured().isPresent(), "the reject carries a structured ApplyTxErr");
    ConwayApplyTxErr.BadInputsUtxo bad =
        assertInstanceOf(
            ConwayApplyTxErr.BadInputsUtxo.class,
            reject.structured().get(),
            "a missing input is structured as BadInputsUtxo");
    assertEquals(1, bad.inputs().size());
    assertArrayEquals(missing.txId(), bad.inputs().get(0).txId());
    assertEquals(TIP, reject.tip());
    assertEquals(NETWORK, reject.network());
  }

  @Test
  void rejectsMalformedCborWithoutCrashing() {
    // Not a 4-element standalone-tx array — a bare CBOR integer. Decode must be caught and
    // labelled.
    byte[] garbage = new byte[] {(byte) 0x18, (byte) 0x2a}; // CBOR uint 42
    DryRunValidator validator = new DryRunValidator(new HashMap<>(), null, -1, null);
    ValidationResult result = validator.validateDryRun(garbage, TIP, NETWORK);

    ValidationResult.Reject reject =
        assertInstanceOf(
            ValidationResult.Reject.class, result, "malformed CBOR must be a reject, not a crash");
    assertTrue(
        reject.rejectReason().toLowerCase().contains("malformed"),
        "malformed-tx reject reason: " + reject.rejectReason());
    assertTrue(reject.structured().isEmpty(), "a decode failure has no structured ApplyTxErr");
  }

  @Test
  void quarantineDoesNotMutateTheBaseUtxo() {
    // A successful validation spends the funded input and produces a new output. Under quarantine
    // those writes must land on an ephemeral, non-shared view — the base map handed in must be
    // byte-for-byte unchanged afterwards, so a dry run can never contaminate a real mempool.
    Transaction.Input funded = new Transaction.Input(filled(32, 0x0A), 0);
    Map<Transaction.Input, UtxoEntry> base = utxoWith(funded, 1_000_000);
    Map<Transaction.Input, UtxoEntry> snapshotBefore = new HashMap<>(base);
    byte[] txCbor = standaloneTx(funded, 1_000_000, 0);

    DryRunValidator validator = new DryRunValidator(base, null, -1, null);
    ValidationResult result = validator.validateDryRun(txCbor, TIP, NETWORK);
    assertInstanceOf(ValidationResult.Accept.class, result, "precondition: the tx applies");

    assertEquals(snapshotBefore.size(), base.size(), "base UTxO size unchanged by the dry run");
    assertTrue(base.containsKey(funded), "the spent input is still present in the base");
    assertSame(snapshotBefore.get(funded), base.get(funded), "the base entry is the same object");
    assertTrue(
        base.keySet().equals(snapshotBefore.keySet()),
        "no produced output leaked into the base UTxO");
  }
}
