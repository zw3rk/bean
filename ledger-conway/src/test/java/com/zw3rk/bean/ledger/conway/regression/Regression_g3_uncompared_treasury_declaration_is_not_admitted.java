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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTxs;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * G3 (re-find of A14): {@code requireTreasuryValue} returned unjudged when no treasury view was
 * wired, when a block's slot had no epoch map, or when the view did not hold the epoch's treasury.
 * On the mempool and the forge re-check that admitted, and packed, a transaction whose {@code
 * current_treasury_value} nobody compared, and every stock node rejected the block with {@code
 * ConwayTreasuryValueMismatch}.
 *
 * <p>Upstream, cardano-ledger {@code a8202cd7f3} {@code eras/conway/impl/src/Cardano/Ledger/Conway/
 * Rules/Ledger.hs:377-380} runs {@code validateTreasuryValue} ({@code :458-470}) on the Phase2Valid
 * arm against {@code casTreasury} of the ticked state, which it always holds.
 *
 * <p>The fix: an admission validator (the mempool, the forge re-check) refuses a declaration it
 * cannot compare. A known treasury is compared on every path; chain data with the treasury unknown
 * stays unjudged, so a gap in bean's own record never refuses a followed block.
 */
final class Regression_g3_uncompared_treasury_declaration_is_not_admitted {

  private static final long TREASURY = 1_500_000_000_000_000L;
  private static final long EPOCH_LENGTH = 86_400;
  private static final long EPOCH = 500;
  private static final long SLOT = EPOCH * EPOCH_LENGTH + 17;

  // ── (−) the mempool ─────────────────────────────────────────────────────────────────────────

  /** (−) No treasury view wired: the declaration cannot be compared and is not admitted. */
  @Test
  void aMempoolWithoutATreasuryRefusesADeclaration() {
    Mempool mempool = mempool(null, 1);

    assertFalse(mempool.add(wrap(declaring(1, TREASURY - 1))), "a wrong declaration, unjudged");
    assertTrue(mempool.snapshot().isEmpty());
  }

  /** (−) A view that does not hold the treasury (the boundary window) cannot compare it either. */
  @Test
  void aMempoolWhoseViewHoldsNoTreasuryRefusesADeclaration() {
    Mempool mempool = mempool(epoch -> OptionalLong.empty(), 2);

    assertFalse(mempool.add(wrap(declaring(2, TREASURY))));
  }

  /** (−) With the treasury known, a mismatch is refused at admission. */
  @Test
  void aMempoolRefusesAMismatchAgainstTheKnownTreasury() {
    Mempool mempool = mempool(epoch -> OptionalLong.of(TREASURY), 3);

    assertFalse(mempool.add(wrap(declaring(3, TREASURY - 1))));
  }

  // ── (−) the forge re-check ──────────────────────────────────────────────────────────────────

  /** (−) Admitted against the known treasury, then the view no longer holds it: not signed. */
  @Test
  void theForgeReCheckDropsADeclarationItCannotCompare() {
    AtomicReference<OptionalLong> current = new AtomicReference<>(OptionalLong.of(TREASURY));
    Mempool mempool = mempool(epoch -> current.get(), 4);
    assertTrue(mempool.add(wrap(declaring(4, TREASURY))));
    List<Mempool.Tx> held = mempool.snapshot();

    current.set(OptionalLong.empty());

    assertEquals(
        List.of(),
        ids(Mempool.retainForgeable(held, held, null, mempool.forgeValidationState())),
        "the forge re-check must not sign an uncompared current_treasury_value");
  }

  /**
   * (−) Admitted against one treasury, the forge's treasury is another: the mismatch is dropped.
   */
  @Test
  void theForgeReCheckDropsAMismatchAgainstTheKnownTreasury() {
    AtomicReference<OptionalLong> current = new AtomicReference<>(OptionalLong.of(TREASURY));
    Mempool mempool = mempool(epoch -> current.get(), 5);
    assertTrue(mempool.add(wrap(declaring(5, TREASURY))));
    List<Mempool.Tx> held = mempool.snapshot();

    current.set(OptionalLong.of(TREASURY + 1));

    assertEquals(
        List.of(), ids(Mempool.retainForgeable(held, held, null, mempool.forgeValidationState())));
  }

  // ── (−) block validation ────────────────────────────────────────────────────────────────────

  /** (−) A followed block's mismatch against the known treasury is refused (enforced default). */
  @Test
  void theBlockPathRefusesAMismatchAgainstTheKnownTreasury() {
    LedgerValidator validator = chainValidator(6, epoch -> OptionalLong.of(TREASURY));

    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> validator.applyBlockTransaction(block(declaring(6, TREASURY - 1)), SLOT));
    assertEquals(
        new ConwayApplyTxErr.TreasuryValueMismatch(TREASURY, TREASURY - 1),
        refused.structuredError().orElseThrow());
  }

  // ── (+) the valid neighbours ────────────────────────────────────────────────────────────────

  /**
   * (+) The ledger's treasury is admitted and survives the forge re-check; so is no declaration.
   */
  @Test
  void theLedgersTreasuryIsAdmittedAndForged() {
    Mempool mempool = mempool(epoch -> OptionalLong.of(TREASURY), 7, 8);
    Mempool.Tx exact = wrap(declaring(7, TREASURY));
    Mempool.Tx none = wrap(declaring(8, -1));

    assertTrue(mempool.add(exact));
    assertTrue(mempool.add(none));
    List<Mempool.Tx> held = mempool.snapshot();
    assertEquals(
        ids(held), ids(Mempool.retainForgeable(held, held, null, mempool.forgeValidationState())));
  }

  /** (+) A transaction that declares nothing is admitted without any treasury view. */
  @Test
  void anUndeclaredTreasuryNeedsNoView() {
    assertTrue(mempool(null, 9).add(wrap(declaring(9, -1))));
  }

  /** (+) The block path applies the ledger's treasury. */
  @Test
  void theBlockPathAppliesTheLedgersTreasury() {
    LedgerValidator validator = chainValidator(10, epoch -> OptionalLong.of(TREASURY));

    assertDoesNotThrow(() -> validator.applyBlockTransaction(block(declaring(10, TREASURY)), SLOT));
  }

  /**
   * (+) Chain data is not refused on a gap in bean's own record: a followed block whose treasury
   * the view does not hold is left unjudged, as before.
   */
  @Test
  void theBlockPathLeavesAnUnknownTreasuryUnjudged() {
    LedgerValidator validator = chainValidator(11, epoch -> OptionalLong.empty());

    assertDoesNotThrow(
        () -> validator.applyBlockTransaction(block(declaring(11, TREASURY - 1)), SLOT));
  }

  // ── builders ────────────────────────────────────────────────────────────────────────────────

  private static Mempool mempool(LedgerValidator.TreasuryView treasury, int... tags) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (int tag : tags) {
      tip.put(input(tag), UtxoEntry.ofCoin(1_000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    mempool.setProtocolMajor(10);
    if (treasury != null) {
      mempool.setTreasury(treasury);
    }
    return mempool;
  }

  /** A chain-data validator (not armed for the admission rules) with the epoch map wired. */
  private static LedgerValidator chainValidator(int tag, LedgerValidator.TreasuryView treasury) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    tip.put(input(tag), UtxoEntry.ofCoin(1_000));
    LedgerValidator validator = new LedgerValidator(tip);
    validator.setEpochOfSlot(slot -> slot / EPOCH_LENGTH);
    validator.setTreasury(treasury);
    return validator;
  }

  private static ConwayBlockBody.BlockTransaction block(Transaction tx) {
    return new ConwayBlockBody.BlockTransaction(
        tx, filled(20, 0), new WitnessSet(List.of()), filled(10, 0), null, true);
  }

  /** The transaction spending {@code input(tag)}, declaring {@code treasury} (-1: none). */
  private static Transaction declaring(int tag, long treasury) {
    return new Transaction(
        filled(32, 0x40 + tag),
        List.of(input(tag)),
        List.of(new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(1_000))),
        0,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        -1,
        treasury,
        List.of(),
        List.of());
  }

  /** HC29: held as decoded from its bytes, with a vkey witness for every key its body requires. */
  private static Mempool.Tx wrap(Transaction tx) {
    return MempoolTxs.signedOf(tx);
  }

  private static List<String> ids(List<Mempool.Tx> txs) {
    return txs.stream().map(tx -> HexFormat.of().formatHex(tx.transaction().txId())).toList();
  }

  private static Transaction.Input input(int tag) {
    return new Transaction.Input(filled(32, tag), 0);
  }

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
