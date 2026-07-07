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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.node.relay.MempoolTxProvider;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * LF-7 (#186): the production {@link MempoolTxProvider} ({@code requireFullValidation=true}) used
 * to withhold the <em>entire</em> mempool until full validation was wired. bean's from-genesis
 * leios producer runs a <b>relaxed</b> (witness-only) mempool as its steady state — it never loads
 * a snapshot — so that blanket guard silently withheld the operator's own pool-registration tx: it
 * was accepted and retained, yet never announced over N2N {@code TxSubmission2}, so no network SPO
 * could pull and forge it (the {@code [txsub] … mempool empty} log was a false "empty").
 *
 * <p>The fix diffuses <b>local-origin</b> (N2C-submitted) txs even while relaxed — relaxed mode's
 * documented purpose ("a local client can get its transactions accepted <em>and diffused</em>") —
 * while keeping <b>relayed</b> txs gated on full validation (the anti-spam intent, unchanged; see
 * {@code MempoolTxProviderTest#relaxedMempoolIsNotAnnouncedByDefault}, which adds a non-local tx).
 */
final class Regression_186_leios_local_tx_diffuses_when_relaxed {

  // Two minimal standalone Conway txs (distinct inputs → distinct txids), empty witness set.
  private static final byte[] TX_LOCAL =
      HexFormat.of()
          .parseHex(
              "84a300d9010281825820000000000000000000000000000000000000000000000000000000000000"
                  + "000000018182581d601faeec190a498f3f9fe91511c9e76b12c07d7d4f25184d536304397"
                  + "91a000f42400200a0f5f6");
  private static final byte[] TX_RELAYED =
      HexFormat.of()
          .parseHex(
              "84a300d9010281825820111111111111111111111111111111111111111111111111111111111111"
                  + "111100018182581d601faeec190a498f3f9fe91511c9e76b12c07d7d4f25184d536304397"
                  + "91a000f42400200a0f5f6");

  @Test
  void localOriginTxDiffusesFromARelaxedMempool() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    // The operator submits over N2C — a LOCAL-origin admission.
    assertTrue(mempool.admit(TX_LOCAL, /* localOrigin= */ true) instanceof Mempool.Accepted);

    MempoolTxProvider provider =
        new MempoolTxProvider(mempool); // production (requireFullValidation)
    List<TxProvider.Entry> offered = provider.entriesFrom(0, 10);

    assertEquals(1, offered.size(), "a local-origin tx diffuses even while the mempool is relaxed");
    assertArrayEquals(
        Mempool.Tx.decode(TX_LOCAL).transaction().txId(), offered.get(0).txId(), "the reg tx txid");
  }

  @Test
  void relayedTxIsStillWithheldFromARelaxedMempool() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    // A tx pulled from a peer over N2N — the default (relayed) admission.
    assertTrue(mempool.admit(TX_RELAYED) instanceof Mempool.Accepted);

    MempoolTxProvider provider = new MempoolTxProvider(mempool);

    assertTrue(
        provider.entriesFrom(0, 10).isEmpty(),
        "a relayed, merely-witness-checked tx is not re-diffused from a relaxed mempool"
            + " (anti-spam)");
    assertEquals(1, mempool.size(), "the diffusion gate does not mutate the mempool");
  }

  @Test
  void relaxedMempoolDiffusesOnlyTheLocalOriginTx() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.admit(TX_LOCAL, /* localOrigin= */ true);
    mempool.admit(TX_RELAYED); // relayed (default)

    MempoolTxProvider provider = new MempoolTxProvider(mempool);
    List<TxProvider.Entry> offered = provider.entriesFrom(0, 10);

    assertEquals(
        1, offered.size(), "exactly the local-origin tx is offered; the relayed one is held");
    assertArrayEquals(Mempool.Tx.decode(TX_LOCAL).transaction().txId(), offered.get(0).txId());
  }
}
