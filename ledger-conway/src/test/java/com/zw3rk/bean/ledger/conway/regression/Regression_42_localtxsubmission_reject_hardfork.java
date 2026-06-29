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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression for issue #42(B): a LocalTxSubmission reject must be a {@code HardForkApplyTxErr} (a
 * CBOR array), not a CBOR text string. bean historically encoded the reject reason via {@code
 * writeText}, so the very first byte was a text major type — and cardano-cli, which decodes the
 * reason as a {@code HardForkApplyTxErr}, died with {@code DeserialiseFailure … "expected list
 * len"}. Every rejection broke the client.
 *
 * <p>This pins the producing half: a transaction spending an input absent from the UTxO must throw
 * a {@link ValidationException} carrying a structured {@link ConwayApplyTxErr.BadInputsUtxo} (which
 * the N2C server then encodes), and that structured error must encode to a CBOR <b>array</b>. It
 * also pins that a failure with <em>no</em> modelled structured form (empty input set) carries no
 * structured error — so it is never mislabelled as {@code BadInputsUTxO}.
 */
final class Regression_42_localtxsubmission_reject_hardfork {

  private static byte[] filled(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static int majorType(byte[] cbor) {
    return (cbor[0] & 0xFF) >> 5;
  }

  @Test
  void missingInputSurfacesStructuredBadInputsUtxoThatEncodesAsAnArrayNotText() {
    Transaction.Input missing = new Transaction.Input(filled(0x09), 0);
    Transaction tx = new Transaction(filled(0xAA), List.of(missing), List.of(), 0);
    LedgerValidator validator = new LedgerValidator(new HashMap<>());

    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () -> validator.applyTransaction(tx, new WitnessSet(List.of())));

    assertTrue(ex.getMessage().contains("input not found"), "message: " + ex.getMessage());
    var structured = ex.structuredError();
    assertTrue(structured.isPresent(), "missing-input failure must carry a structured error");
    var bad = assertInstanceOf(ConwayApplyTxErr.BadInputsUtxo.class, structured.get());
    assertEquals(List.of(missing), bad.inputs(), "the missing input is reported");

    byte[] cbor = HardForkApplyTxErrCodec.encode(structured.get());
    assertEquals(
        4, majorType(cbor), "reject reason must be a CBOR array (major 4), never text (3)");
  }

  @Test
  void multipleMissingInputsAreAllCollectedIntoBadInputsUtxo() {
    Transaction.Input miss1 = new Transaction.Input(filled(0x01), 0);
    Transaction.Input miss2 = new Transaction.Input(filled(0x02), 3);
    Transaction tx = new Transaction(filled(0xBB), List.of(miss1, miss2), List.of(), 0);
    LedgerValidator validator = new LedgerValidator(new HashMap<>());

    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () -> validator.applyTransaction(tx, new WitnessSet(List.of())));
    var bad =
        assertInstanceOf(ConwayApplyTxErr.BadInputsUtxo.class, ex.structuredError().orElseThrow());
    assertTrue(
        bad.inputs().containsAll(List.of(miss1, miss2)) && bad.inputs().size() == 2,
        "all missing inputs reported (the ledger BadInputsUTxO is a Set, not just the first)");
  }

  @Test
  void underpaidFeeSurfacesStructuredFeeTooSmallThatEncodesAsAnArray() {
    // pp(minFeeA=44, minFeeB=155381); size 142 => minFee = 142*44 + 155381 = 161_629.
    ProtocolParams pp = new ProtocolParams(44, 155_381);
    Transaction.Input spent = new Transaction.Input(filled(0x01), 0);
    Transaction underpaid = new Transaction(filled(0xF0), List.of(spent), List.of(), 1_000);
    Map<Transaction.Input, UtxoEntry> utxo = Map.of(spent, UtxoEntry.ofCoin(1_000));

    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () -> new LedgerValidator(utxo, pp).requireFeeAndSize(underpaid, 142));

    var fee =
        assertInstanceOf(ConwayApplyTxErr.FeeTooSmall.class, ex.structuredError().orElseThrow());
    assertEquals(161_629, fee.minFee(), "expected minimum fee");
    assertEquals(1_000, fee.suppliedFee(), "the supplied (too-small) fee");
    byte[] cbor = HardForkApplyTxErrCodec.encode(fee);
    assertEquals(4, majorType(cbor), "FeeTooSmall reject is a CBOR array, never text");
  }

  @Test
  void emptyInputSetSurfacesInputSetEmpty_notMislabelledAsBadInputs() {
    // TX-13 InputSetEmptyUTxO is a DISTINCT ledger failure from BadInputsUTxO. Gap #102 enumerated
    // its structured form (ConwayUtxoPredFailure.InputSetEmptyUTxO, UTXO Sum 4); the empty-input
    // failure must surface THAT — never BadInputsUTxO, which would misrepresent the reason to the
    // client. (Before #102 this failure carried no structured form and fell back to text; the
    // anti-mislabelling guarantee is now stronger — it is positively the right structured type.)
    Transaction tx = new Transaction(filled(0xCC), List.of(), List.of(), 0);
    LedgerValidator validator = new LedgerValidator(new HashMap<>());

    ValidationException ex =
        assertThrows(
            ValidationException.class,
            () -> validator.applyTransaction(tx, new WitnessSet(List.of())));
    var structured = ex.structuredError().orElseThrow();
    assertInstanceOf(
        ConwayApplyTxErr.InputSetEmpty.class,
        structured,
        "empty-input failure must surface InputSetEmpty");
    assertTrue(
        !(structured instanceof ConwayApplyTxErr.BadInputsUtxo),
        "InputSetEmptyUTxO must NOT be mislabelled as BadInputsUTxO");
  }
}
