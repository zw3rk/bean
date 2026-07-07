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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Mempool;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * LF-7 (#186): a Conway-era stake/pool-registration tx submitted (locally, over N2C) onto bean's
 * relaxed leios/Dijkstra mempool must be <b>retained</b> in-process: accepted, re-wrapped to the
 * native Dijkstra 3-element shape, visible to a snapshot read, tagged local-origin (so it
 * diffuses), and kept across a re-validation on the next block/tick. This pins the in-run half of
 * the RCA — the relaxed mempool does <em>not</em> silently drop the accepted reg tx — so the
 * observed "accept-then-vanish" is not an in-run retention bug (it was the ~114s producer restart
 * wiping the in-memory mempool, plus the diffusion gate; the latter fixed in {@code
 * Regression_186_leios_local_tx_diffuses_when_relaxed}).
 *
 * <p>The vectors are minimal standalone Conway txs ({@code build-raw}: 1 dummy input, 1 output,
 * empty witness set, {@code is_valid=true}) — a 4-element array {@code [body, wits, is_valid,
 * aux]}.
 */
final class Regression_186_leios_mempool_retention {

  private static final byte[] CONWAY_TX_4EL =
      HexFormat.of()
          .parseHex(
              "84a300d9010281825820000000000000000000000000000000000000000000000000000000000000"
                  + "000000018182581d601faeec190a498f3f9fe91511c9e76b12c07d7d4f25184d536304397"
                  + "91a000f42400200a0f5f6");

  @Test
  void localConwayRegTxOnDijkstraTipIsRetainedReshapedAndLocalOrigin() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.setDijkstraTip(() -> true); // the live tip is Dijkstra (magic-164 leios steady state)

    Mempool.Result result = mempool.admit(CONWAY_TX_4EL, /* localOrigin= */ true);

    assertInstanceOf(Mempool.Accepted.class, result, "the reg tx is accepted");
    assertEquals(1, mempool.size(), "it is RETAINED in the mempool (not silently dropped)");

    List<Mempool.Tx> held = mempool.snapshot();
    assertEquals(1, held.size(), "a snapshot read (what LocalTxMonitor uses) sees it");
    byte[] stored = held.get(0).standaloneCbor().orElseThrow();
    assertEquals(
        (byte) 0x83,
        stored[0],
        "stored in the native Dijkstra 3-element shape (array(3) header 0x83), not Conway"
            + " 4-element");

    byte[] txId = held.get(0).transaction().txId();
    assertTrue(
        mempool.isLocalOrigin(txId),
        "tagged local-origin, so it diffuses even while relaxed (#186)");
  }

  @Test
  void revalidateKeepsTheRetainedLocalTxAndPreservesItsOrigin() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.setDijkstraTip(() -> true);
    mempool.admit(CONWAY_TX_4EL, true);
    byte[] txId = mempool.snapshot().get(0).transaction().txId();

    // A followed block/tick revalidates the mempool. In relaxed mode this rebuilds by re-admitting
    // survivors — it must NOT drop the retained tx, and must preserve its local-origin tag.
    mempool.revalidate();

    assertEquals(1, mempool.size(), "the retained tx survives revalidation");
    assertTrue(mempool.isLocalOrigin(txId), "its local-origin tag is preserved across the rebuild");
  }

  @Test
  void genuinelyInvalidTxIsStillRejected() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    mempool.setDijkstraTip(() -> true);

    // Not a transaction at all (a bare CBOR uint) — decoding fails, so it is rejected and never
    // stored. The fix must not weaken rejection of genuinely-invalid input.
    Mempool.Result result = mempool.admit(HexFormat.of().parseHex("00"), true);

    assertInstanceOf(Mempool.Rejected.class, result, "a malformed submission is rejected");
    assertEquals(0, mempool.size(), "nothing is retained");
    assertFalse(mempool.isLocalOrigin(new byte[32]), "no phantom local-origin entry");
  }
}
