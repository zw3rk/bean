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
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>An EB-closure entry may arrive in either admissible wire shape; the prune collector must read
 * both.</b>
 *
 * <p>A closure entry is a Dijkstra {@code transaction_mempool}: either the standalone {@code
 * transaction} array (what a peer diffuses into {@code EbTxStore}) or a bare {@code
 * transaction_body} map (our own EB forge). {@code UtxoBlockDiff#applyEndorserTx} and {@code
 * LedgerStateTracker#applyTxBody} both branch on the shape. {@link
 * MempoolPruneBlockSink#closureEntryInputs} did not: it called {@code ConwayTx.decodeBody} straight
 * on the entry, so every standalone entry threw {@code expected major type 5 but found major type
 * 4}. The collector's catch then declined the whole set, killing the incremental prune fast path on
 * every certified EB — silently, because the full pass still ran and kept the mempool correct.
 *
 * <p>Observed live on magic-164 on 2026-09-11 (bundle {@code 6a0f4c3ac}): one dump per certified
 * closure, ~1/min, with {@code -Dcardano.bean.ledger.bodyDumpOnFailure} armed. {@link
 * #standaloneEntry} is one of those exact wire transactions.
 */
final class Regression_leios_prune_closure_entry_standalone_tx {

  /**
   * A real magic-164 flood transaction, verbatim from the 2026-09-11T07:22:24.484Z decode-failure
   * dump: {@code [transaction_body, transaction_witness_set, auxiliary_data/nil]} — the 3-element
   * Dijkstra standalone form, which carries no top-level {@code is_valid}.
   */
  private static byte[] standaloneEntry() {
    return HexFormat.of()
        .parseHex(
            "83a300d9010281825820c24737677caf307b9771ff1b7bbb3e5355427f9d1c4cf7c72be9cc4733c5b3"
                + "2a02018182581d60ee43965ca7686881c92d9b2ea91d9fee7fdd152e0b96643482f06dbf1b0000"
                + "000253fca1c0021a000f4240a100d90102818258202a75e67eb41a0fd8752d245b112e112eb034"
                + "745dfc9360024801beee7d6074105840a2cab8ca9671e706a495a41cbc8f2511743ab27da16fbc"
                + "96fc66efef531140f5b28fa108626c348ed38876123f1cd2f8a143a05cf4c2f2c32132baedbe42"
                + "9a0af6");
  }

  @Test
  @DisplayName("(-) the standalone array form used to throw at decodeBody — now it reads")
  void standaloneClosureEntryIsReadable() {
    byte[] entry = standaloneEntry();

    // The pre-fix call, pinned: handing a standalone transaction to the BODY decoder is the exact
    // throw the collector caught, and the reason it declined on every certified EB.
    assertThrows(
        RuntimeException.class,
        () -> ConwayTx.decodeBody(entry),
        "precondition: a standalone transaction is not a transaction_body map");

    List<Transaction.Input> inputs = MempoolPruneBlockSink.closureEntryInputs(entry);

    assertEquals(1, inputs.size(), "the entry spends exactly one input");
    assertEquals(
        "c24737677caf307b9771ff1b7bbb3e5355427f9d1c4cf7c72be9cc4733c5b32a",
        HexFormat.of().formatHex(inputs.get(0).txId()),
        "and the collector must report THAT input — a miss is a skipped revalidation");
    assertEquals(2, inputs.get(0).index());
  }

  @Test
  @DisplayName("(+) the bare transaction_body map (our own EB forge) still reads unchanged")
  void bareBodyClosureEntryStillReads() {
    // Strip the standalone wrapper down to its body: the shape our own EB forge stores.
    byte[] body = ConwayTx.decodeTransaction(standaloneEntry()).rawBody();

    assertEquals(
        MempoolPruneBlockSink.closureEntryInputs(standaloneEntry()),
        MempoolPruneBlockSink.closureEntryInputs(body),
        "both admissible shapes must yield the same spent-input set");
  }
}
