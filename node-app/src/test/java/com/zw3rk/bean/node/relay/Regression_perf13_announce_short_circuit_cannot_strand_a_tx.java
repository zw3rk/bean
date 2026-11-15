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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.TxObserver;
import java.util.Arrays;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * <b>The version short-circuit could withhold a transaction from a peer FOREVER.</b>
 *
 * <p>{@code Mempool.store()} bumps the change version and signals every waiting peer loop
 * <em>before</em> {@code admit}'s {@code finally} republishes the lock-free snapshot. A loop woken
 * in that window reads the NEW version together with the OLD snapshot: it finds nothing to announce
 * — correctly, the tx is not in the view it can see — and then records the new version as "fully
 * served". Because a drain never bumps the change version (only an accept does), a quiet node never
 * moves that counter again, and the short-circuit returns empty for that peer forever.
 *
 * <p>That is the LF-7 / #186 failure mode exactly: a transaction accepted, retained, and never
 * diffused. It silently dropped a pool-registration transaction on magic-164 once already. Before
 * the short-circuit existed the same race cost at most one polling interval; with it, the loss is
 * permanent.
 *
 * <p>The fix is to publish the snapshot, its indexing generation and its version as ONE immutable
 * object, so a reader can never pair a version with a view that predates it.
 *
 * <p>The {@link TxObserver} seam makes the race deterministic: the observer is notified from inside
 * the admit path, after {@code store()} and before the republish — precisely the window.
 */
final class Regression_perf13_announce_short_circuit_cannot_strand_a_tx {

  @Test
  @DisplayName("(-) a peer round that lands mid-admit must not mark the new version fully served")
  void aRoundInsideTheAdmitWindowCannotStrandTheTx() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    MempoolTxProvider provider = MempoolTxProvider.unsafeAllowRelaxed(mempool);

    // Seed and announce, so the provider is in the steady state where the short-circuit engages.
    // admit(bytes) is the path a local N2C submission takes, and the only one that notifies the
    // observer — which is what makes the window reachable deterministically.
    assertTrue(mempool.admit(standaloneTx(input(1))) instanceof Mempool.Accepted, "seeded");
    assertEquals(1, provider.entriesFrom(0, 10).size());
    assertTrue(provider.entriesFrom(0, 10).isEmpty(), "short-circuit armed");

    // Fire an announce round from INSIDE admit — after store() bumped the version, before the
    // snapshot carrying the tx is published. This is the window a signalAll'd peer loop lands in.
    mempool.observe(
        observation -> {
          provider.entriesFrom(0, 10);
        });

    assertTrue(
        mempool.admit(standaloneTx(input(2))) instanceof Mempool.Accepted, "second tx admitted");

    // The tx is held. It MUST still be announceable.
    assertEquals(2, mempool.size(), "the mempool holds both");
    assertEquals(
        1,
        provider.entriesFrom(0, 10).size(),
        "the tx admitted during that window was never announced — on a quiet node (a drain does"
            + " not bump the change version) this peer would never be told about it at all");
  }

  @Test
  @DisplayName("(-) RequestTxIds(req=0) must announce nothing — more ids than asked is a protocol violation")
  void aZeroQuotaRoundAnnouncesNothing() {
    Mempool mempool = Mempool.witnessesValid(1 << 26);
    MempoolTxProvider provider = MempoolTxProvider.unsafeAllowRelaxed(mempool);
    for (int i = 0; i < 5; i++) {
      assertTrue(mempool.add(Mempool.Tx.decode(standaloneTx(input(i)))));
    }
    assertTrue(
        provider.entriesFrom(0, 0).isEmpty(),
        "an ack-only round asked for zero txids and must be given zero; answering with one is the"
            + " 'more txids than requested' violation peers disconnect for");
    // ...and the quota-0 round must not have consumed anything either.
    assertEquals(5, provider.entriesFrom(0, 100).size(), "all five still announceable");
  }

  private static byte[] input(int i) {
    byte[] id = new byte[32];
    id[0] = (byte) i;
    id[1] = (byte) (i >> 8);
    return id;
  }

  private static byte[] standaloneTx(byte[] inputId) {
    byte[] body =
        new CborWriter().writeMapHeader(3).writeUInt(0).writeArrayHeader(1).writeArrayHeader(2)
            .writeBytes(inputId).writeUInt(0).writeUInt(1).writeArrayHeader(1).writeMapHeader(2)
            .writeUInt(0).writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10)).writeUInt(1).writeUInt(1_000_000)
            .writeUInt(2).writeUInt(0).toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter().writeArrayHeader(4).writeEncoded(body).writeEncoded(wits)
        .writeBool(true).writeNull().toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
