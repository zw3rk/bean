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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Defect N27 — the bytes the EB forge publishes for LeiosFetch are the <b>standalone
 * transaction</b> each reference names, not the transaction's bare {@code transaction_body} map.
 *
 * <p><b>The rule.</b> A top-level Dijkstra transaction on the wire is the record {@code [body,
 * witness_set, auxiliary_data / nil]}, or the legacy {@code [body, witness_set, true,
 * auxiliary_data / nil]}; nothing else decodes as one:
 *
 * <ul>
 *   <li>cardano-ledger {@code a8202cd7f3}, {@code
 *       eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:144-160} ({@code decodeDijkstraTopTx},
 *       a {@code decodeRecordNamed "DijkstraTx"} of 3 or 4 elements) and {@code :384-398} ({@code
 *       toCBORForMempoolSubmission}, the 3-element record a node serializes). The tag {@code
 *       cardano-ledger-conway-1.22.1.0} reads the same record ({@code Tx.hs:121-151}, {@code
 *       decodeListLen} of 4 or 3) and writes the same one ({@code Tx.hs:336-350}). A CBOR map is
 *       refused by both.
 *   <li>The Leios layer (ouroboros-consensus {@code 7db3f7c0}) builds an EB from exactly those
 *       bytes: {@code forgeLeiosEb} ({@code
 *       ouroboros-consensus/src/ouroboros-consensus/LeiosDemoTypes.hs:1011-1038}) takes {@code
 *       bytes = serialize' tx}, references them as {@code (Blake2b-256 bytes, length bytes)} and
 *       serves {@code bytes} as the closure entry; {@code hashLeiosTx} ({@code :985-987}) hashes
 *       the served bytes. A receiver holds what it fetched to both numbers ({@code
 *       LeiosDemoLogic.hs:1218-1248}: {@code checkJobSize} refuses a byte-size mismatch, {@code
 *       ingestJob} a hash mismatch), then decodes every closure entry as a transaction and gives up
 *       on the whole closure at the first one that does not ({@code resolveLeiosClosure}, {@code
 *       ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Leios.hs:127-140},
 *       {@code LeiosClosureTxUndecodable}).
 * </ul>
 *
 * <p><b>What was wrong.</b> {@code LeiosProducerNotifier.forgeFrom} published {@code tx.rawBody()}
 * for each packed transaction under a reference whose size was the standalone envelope length. The
 * served bytes were a map of the wrong length, so a peer could neither decode them as a transaction
 * nor match them to the advertised size, while this node's own fold still applied them.
 */
final class Regression_n27_forged_eb_closure_serves_standalone_transactions {

  private static final long SLOT = 100L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A testnet enterprise key address: header {@code 0x60} and a 28-byte payment key hash. */
  private static byte[] enterpriseAddr(int fill) {
    byte[] a = filled(29, fill);
    a[0] = 0x60;
    return a;
  }

  /** {@code {0: address, 1: coin}}. */
  private static byte[] txOut(int addrFill, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(enterpriseAddr(addrFill))
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** {@code {0: [[inputId, 0]], 1: [out], 2: 0}} — spends one input, creates one output. */
  private static byte[] body(byte[] inputId, byte[] out) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputId)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(out)
        .writeUInt(2)
        .writeUInt(0)
        .toByteArray();
  }

  /** The legacy 4-element submission {@code [body, {}, true, nil]}. */
  private static byte[] standalone(byte[] body) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** A full-validation mempool holding one transaction per body, each spending its own input. */
  private static Mempool mempoolOf(byte[][] inputIds, byte[][] bodies) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] in : inputIds) {
      tip.put(new Transaction.Input(in, 0), UtxoEntry.ofCoin(5000));
    }
    Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
    for (byte[] b : bodies) {
      assertTrue(mempool.add(Mempool.Tx.decode(standalone(b))), "the transaction is held");
    }
    return mempool;
  }

  private static final byte[][] INPUTS = {filled(32, 0x0A), filled(32, 0x0B)};
  private static final byte[][] OUTPUTS = {txOut(0x21, 5000), txOut(0x22, 5000)};
  private static final byte[][] BODIES = {body(INPUTS[0], OUTPUTS[0]), body(INPUTS[1], OUTPUTS[1])};

  /**
   * The forged closure, as LeiosFetch serves it: every entry is the standalone transaction of the
   * mempool entry at that position, decodes as {@code decodeDijkstraTopTx} would have it ({@code
   * Dijkstra/Tx.hs:144-160}), and is exactly what its reference names — {@code (Blake2b-256 bytes,
   * length bytes)} ({@code forgeLeiosEb}, {@code LeiosDemoTypes.hs:1011-1038}).
   */
  @Test
  void everyServedClosureEntryIsTheStandaloneTransactionItsReferenceNames() {
    Mempool mempool = mempoolOf(INPUTS, BODIES);
    LeiosProducerStore store = new LeiosProducerStore();
    LeiosProducerNotifier notifier = new LeiosProducerNotifier(mempool, store, 1 << 20);

    EndorserBlock eb = notifier.onForgeTick(SLOT).orElseThrow();
    List<byte[]> served = store.block(eb.id()).orElseThrow().txs();
    List<Mempool.Tx> held = mempool.snapshot();

    assertEquals(2, eb.referenceCount(), "both held transactions are referenced");
    assertEquals(2, served.size(), "one closure entry per reference");
    for (int i = 0; i < served.size(); i++) {
      byte[] entry = served.get(i);
      EndorserBlock.TxRef ref = eb.references().get(i);
      Mempool.Tx tx = held.get(i);
      String at = "closure entry " + i;
      assertAll(
          () ->
              assertArrayEquals(
                  tx.standaloneCbor().orElseThrow(),
                  entry,
                  at + " is the held standalone transaction, byte for byte (not its body map)"),
          () ->
              assertArrayEquals(
                  tx.transaction().txId(),
                  Blake2b.hash256(
                      assertDoesNotThrow(
                              () -> DijkstraTx.decodeTransaction(entry),
                              at + " decodes as a standalone Dijkstra transaction")
                          .rawBody()),
                  at + " carries the body of the transaction at the same mempool position"),
          () ->
              assertEquals(
                  ref.txSize(), entry.length, at + " has the length its reference advertises"),
          () ->
              assertArrayEquals(
                  ref.txHash(),
                  Blake2b.hash256(entry),
                  at + " hashes to its reference (hashLeiosTx is over the served bytes)"));
    }
  }

  /**
   * The valid neighbour: what the forge already had right stays right. The reference still accounts
   * the standalone size against the {@code S_EB-tx} budget, the reservation still keys on the
   * transaction id (the hash of the body), so the ranking-block packer keeps excluding the packed
   * transactions, and folding the served closure spends each transaction's input and creates its
   * output under that same transaction id — the effect {@code applyLeiosClosure} ({@code
   * Shelley/Ledger/Leios.hs:160-181}) has on a peer.
   */
  @Test
  void theReferenceSizeTheReservationAndTheFoldAreUnchanged() {
    Mempool mempool = mempoolOf(INPUTS, BODIES);
    LeiosProducerStore store = new LeiosProducerStore();
    LeiosProducerNotifier notifier = new LeiosProducerNotifier(mempool, store, 1 << 20);
    List<Mempool.Tx> held = mempool.snapshot();

    EndorserBlock eb = notifier.onForgeTick(SLOT).orElseThrow();
    List<byte[]> served = store.block(eb.id()).orElseThrow().txs();

    assertEquals(2, eb.referenceCount(), "both held transactions are referenced, in order");
    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(new ConwayBlockBody(List.of()), served);
    assertEquals(4, diff.size(), "two spends and two creates, nothing else");
    for (int i = 0; i < held.size(); i++) {
      byte[] txId = Blake2b.hash256(BODIES[i]);
      assertArrayEquals(txId, held.get(i).transaction().txId(), "mempool order is the fixture's");
      assertEquals(
          held.get(i).size(),
          eb.references().get(i).txSize(),
          "the reference size is the standalone transaction size the byte budget counts");
      assertTrue(
          notifier.isTransactionReserved(txId, SLOT),
          "the packed transaction is reserved under its transaction id");
      assertSame(
          UtxoLookup.TOMBSTONE,
          diff.get(new UtxoKey(INPUTS[i], 0)),
          "the fold of the served closure spends the transaction's input");
      UtxoLookup created = diff.get(new UtxoKey(txId, 0));
      assertInstanceOf(
          UtxoLookup.Present.class, created, "and creates its output under the transaction id");
      assertArrayEquals(OUTPUTS[i], ((UtxoLookup.Present) created).value(), "verbatim TxOut");
    }
  }
}
