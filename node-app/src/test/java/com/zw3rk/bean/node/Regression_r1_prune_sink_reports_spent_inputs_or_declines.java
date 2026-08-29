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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>R1 caller contract: the spent-input set handed to the no-op detector must be complete, or
 * absent.</b>
 *
 * <p>{@code Mempool.pruneConfirmed(ids, blockSpentInputs, slot)} may skip the O(mempool) rescan when
 * the adopted block touched nothing held. It decides that from {@code blockSpentInputs} alone, so an
 * input the sink fails to report is an input the detector never checks — and the pass it then skips
 * is exactly the pass that would have dropped a held double-spend. The failure is silent: the
 * mempool goes on serving and forging a transaction whose input is already gone.
 *
 * <p>So the collector is fail-CLOSED: report the complete union, or report {@code null} and take the
 * full pass. Both halves are pinned here against real fixture blocks.
 */
final class Regression_r1_prune_sink_reports_spent_inputs_or_declines {

  private static byte[] fixture(String resource) throws IOException {
    try (InputStream in =
        Regression_r1_prune_sink_reports_spent_inputs_or_declines.class.getResourceAsStream(
            resource)) {
      return Objects.requireNonNull(in, "missing fixture " + resource).readAllBytes();
    }
  }

  @Test
  @DisplayName("(+) a parsed block reports EXACTLY the inputs its transactions spent")
  void aParsedBlockReportsItsCompleteSpentInputSet() throws IOException {
    byte[] rawBlock = fixture("/block/preview-conway-block-txs.cbor");
    BlockView view = BlockView.decode(rawBlock);
    ConwayBlockBody body = ConwayBlockBody.decode(view.bodySegments());
    Assumptions.assumeTrue(!body.transactions().isEmpty(), "fixture carries no txs");

    List<Transaction.Input> expected = new ArrayList<>();
    for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
      if (!bt.valid()) {
        Assumptions.abort("fixture carries an is_valid=false tx; that case declines by design");
      }
      expected.addAll(bt.tx().inputs());
    }
    Assumptions.assumeTrue(!expected.isEmpty(), "fixture spends nothing");

    List<Transaction.Input> reported = MempoolPruneBlockSink.blockSpentInputsOrNull(rawBlock);

    assertNotNull(reported, "a fully parsed block's spends are knowable and must be reported");
    assertTrue(
        reported.containsAll(expected),
        "the reported set must contain EVERY input the block spent — a miss is a silently skipped"
            + " revalidation, which is how a held double-spend survives");
    assertEquals(
        expected.size(), reported.size(), "and must not invent inputs the block did not spend");
  }

  @Test
  @DisplayName("(-) a block whose spends cannot be enumerated reports null, not a partial set")
  void anUnparsedBlockDeclinesRatherThanUnderReporting() throws IOException {
    // A non-parsed era yields no tx ids today (blockTxIds returns empty), but the UTxO fold may
    // still have moved the base. Reporting an empty set would tell the detector "this block spent
    // nothing", licensing a skipped pass over a ledger that did change. It must decline instead.
    byte[] alonzo = fixture("/block/preview-alonzo-block-txs.cbor");
    assertTrue(
        MempoolPruneBlockSink.blockTxIds(alonzo).isEmpty(),
        "precondition: a non-parsed era contributes no ids");

    assertNull(
        MempoolPruneBlockSink.blockSpentInputsOrNull(alonzo),
        "an unaccountable block must report null (full pass), never an empty or partial set");
  }

  @Test
  @DisplayName("(-) undecodable bytes decline rather than throwing into the follow loop")
  void undecodableBytesDecline() {
    assertNull(
        MempoolPruneBlockSink.blockSpentInputsOrNull(new byte[] {0x01, 0x02, 0x03}),
        "garbage must decline, not propagate — this runs on the follow path");
  }
}
