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
package com.zw3rk.bean.ledger.dijkstra.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTransaction;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * A-HIGH-10 — a <b>repeated</b> Dijkstra-owned {@code transaction_body} key must be rejected, never
 * last-wins.
 *
 * <p>The node's {@code transaction_body} is a {@code SparseKeyed} map: a key it has already consumed
 * is not overwritten, it is a decode failure (cardano-ledger {@code Coders.hs}). Every
 * Conway-<em>shared</em> key already inherits that in bean, because the shared remainder
 * round-trips through {@code ConwayTx.decodeBody}, whose loop uses {@code
 * ConwayCbor.forEachMapEntryNoDuplicateKeys}. The five Dijkstra-owned keys (14 {@code guards}, 23
 * {@code sub_transactions}, 24 {@code required_top_level_guards}, 25 {@code direct_deposits}, 26
 * {@code account_balance_intervals}) were decoded by a {@code switch} that simply reassigned its
 * {@code Optional}, so the <em>first</em> occurrence was silently dropped:
 *
 * <ul>
 *   <li>{@code {…,14:guardsA,14:guardsB}} dropped guardsA's witness obligations (its required
 *       signatures / guarding scripts were never demanded) while the txid still covered the
 *       <em>original</em> bytes — bean validated and accepted a transaction the network rejects as
 *       malformed;
 *   <li>{@code {…,23:subsA,23:subsB}} dropped subsA's sub-transactions from validation entirely (no
 *       per-level UTXO/UTXOW, no contribution to the aggregate balance).
 * </ul>
 *
 * <p><b>Teeth:</b> remove the duplicate-key guard from {@code DijkstraTx.decodeBody} and both
 * negatives below stop failing.
 */
final class Regression_dijkstra_body_duplicate_key_rejected {

  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] ADDRESS = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x00);

  // ---- (-) a duplicated key 14 (guards) is rejected --------------------------

  @Test
  void duplicateGuardsKeyIsRejected() {
    byte[] guardsA = keyHashGuards(filled(28, 0xA1));
    byte[] guardsB = keyHashGuards(filled(28, 0xB2));
    byte[] body = bodyWithRepeatedKey(14, guardsA, guardsB);

    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> DijkstraTx.decodeBody(body));
    assertTrue(
        e.getMessage().contains("14"),
        "the rejection must name the repeated key, was: " + e.getMessage());

    // ... and through the whole transaction decode, which is the path the node-app applier takes.
    byte[] tx = tx3(body, vkeyWitnessSet(vkey(), Blake2b.hash256(body)));
    assertThrows(IllegalStateException.class, () -> DijkstraTx.decodeTransaction(tx));
  }

  // ---- (-) a duplicated key 23 (sub_transactions) is rejected ----------------

  @Test
  void duplicateSubTransactionsKeyIsRejected() {
    byte[] subsA = subTransactionSet(subTransaction(subBody(filled(32, 0xC1), ADDRESS, 400_000)));
    byte[] subsB = subTransactionSet(subTransaction(subBody(filled(32, 0xD2), ADDRESS, 400_000)));
    byte[] body = bodyWithRepeatedKey(23, subsA, subsB);

    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> DijkstraTx.decodeBody(body));
    assertTrue(
        e.getMessage().contains("23"),
        "the rejection must name the repeated key, was: " + e.getMessage());
  }

  // ---- (+) a single occurrence of each key still decodes ---------------------

  @Test
  void singleOccurrenceOfEachDijkstraKeyStillDecodes() {
    byte[] guards = keyHashGuards(filled(28, 0xA1));
    byte[] subs = subTransactionSet(subTransaction(subBody(filled(32, 0xC1), ADDRESS, 400_000)));
    byte[] body =
        new CborWriter()
            .writeMapHeader(5)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0xA1))
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(txOut(ADDRESS, 1_000_000))
            .writeUInt(2)
            .writeUInt(170_000)
            .writeUInt(14)
            .writeEncoded(guards)
            .writeUInt(23)
            .writeEncoded(subs)
            .toByteArray();

    DijkstraTransaction decoded = DijkstraTx.decodeBody(body);
    assertTrue(decoded.guards().isPresent(), "the single key 14 must be preserved");
    assertEquals(
        1,
        decoded.subTransactionsDecoded().orElseThrow().size(),
        "the single key 23 must decode to its one sub-transaction");
    assertEquals(
        1,
        decoded.guardsDecoded().orElseThrow().keyHashes().size(),
        "the single guards value must decode to its one key-hash credential");
  }

  // ---- fixtures --------------------------------------------------------------

  /** A body {0: inputs, 1: outputs, 2: fee, k: a, k: b} — the same key twice, in wire order. */
  private static byte[] bodyWithRepeatedKey(int key, byte[] first, byte[] second) {
    return new CborWriter()
        .writeMapHeader(5)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0xA1))
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(txOut(ADDRESS, 1_000_000))
        .writeUInt(2)
        .writeUInt(170_000)
        .writeUInt(key)
        .writeEncoded(first)
        .writeUInt(key)
        .writeEncoded(second)
        .toByteArray();
  }

  /** guards = nonempty_set&lt;addr_keyhash&gt; with the one given key-hash. */
  private static byte[] keyHashGuards(byte[] keyHash) {
    return new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(keyHash).toByteArray();
  }

  /** sub_transactions = nonempty_oset&lt;sub_transaction&gt;. */
  private static byte[] subTransactionSet(byte[]... subTxs) {
    CborWriter w = new CborWriter().writeTag(258).writeArrayHeader(subTxs.length);
    for (byte[] subTx : subTxs) {
      w.writeEncoded(subTx);
    }
    return w.toByteArray();
  }

  private static byte[] subTransaction(byte[] subBody) {
    return tx3(subBody, vkeyWitnessSet(vkey(), Blake2b.hash256(subBody)));
  }

  /** {@code sub_transaction_body} {0: inputs, 1: outputs} — no fee at this level. */
  private static byte[] subBody(byte[] input, byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(input)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(txOut(address, coin))
        .toByteArray();
  }

  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] tx3(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  private static byte[] vkey() {
    return Ed25519.derivePublicKey(SEED);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
