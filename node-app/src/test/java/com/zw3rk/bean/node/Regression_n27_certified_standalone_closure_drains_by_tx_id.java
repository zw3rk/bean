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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.node.leios.LeiosProducerNotifier;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Function;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Defect N27, the mempool side — <b>the certified-EB drain names a closure entry by its transaction
 * id, whichever of the two wire shapes the entry has.</b>
 *
 * <p><b>The rule.</b> A transaction id is the hash of the transaction <em>body</em>, never of the
 * whole transaction: cardano-ledger {@code a8202cd7f3}, {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Core.hs:663-667} ({@code txIdTx tx = txIdTxBody (tx
 * ^. bodyTxL)}, {@code txIdTxBody = TxId . hashAnnotated}); the tag {@code
 * cardano-ledger-conway-1.22.1.0} has the same two definitions at {@code Core.hs:623-627}. An EB
 * closure entry is the serialized transaction {@code [body, witness_set, auxiliary_data / nil]}
 * ({@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Tx.hs:144-160}), and the hash an EB
 * reference carries is over those whole bytes (ouroboros-consensus {@code 7db3f7c0}, {@code
 * LeiosDemoTypes.hs:985-987} {@code hashLeiosTx}) — a different number from the id of the
 * transaction the entry holds. The closure's transactions are confirmed when the CertRB is applied
 * ({@code
 * ouroboros-consensus-cardano/src/shelley/Ouroboros/Consensus/Shelley/Ledger/Leios.hs:160-181}
 * {@code applyLeiosClosure}).
 *
 * <p><b>What was wrong.</b> {@code MempoolPruneBlockSink.addCertifiedEbTxIds} hashed the whole
 * closure entry and handed that to the mempool as a confirmed transaction id. That is the id only
 * when the entry is a bare {@code transaction_body} map. For a standalone entry it names nothing
 * the mempool holds, so the confirmed transaction was not drained by id and no re-admit record was
 * kept for it: a relaxed mempool kept holding it, and a full-validation mempool lost it for good
 * when the CertRB was rolled back. It was so for every peer's closure. Once this node's own forge
 * serves standalone entries (N27) it is so for its own overflow transactions too.
 *
 * <p>Sibling: {@code Regression_leios_prune_closure_entry_standalone_tx} pins the same two shapes
 * for the spent-input collector; {@link #standaloneEntry} is the wire transaction it uses.
 */
final class Regression_n27_certified_standalone_closure_drains_by_tx_id {

  private static final long ANNOUNCE_SLOT = 100L;
  private static final long CERT_SLOT = 111L;

  /**
   * A real magic-164 flood transaction, verbatim from the 2026-09-11T07:22:24.484Z decode-failure
   * dump: the 3-element Dijkstra standalone form, as a peer's EB closure carries it.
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

  /**
   * An announcing ranking block, its certifying child, and a sink wired as production wires it: the
   * closure of the EB the announcer names resolves under (announce slot, EB hash).
   */
  private record Chain(
      MempoolPruneBlockSink sink,
      SyntheticLeiosBlocks.Built announcer,
      SyntheticLeiosBlocks.Built certRb) {

    static Chain of(Mempool mempool, byte[] ebHash, List<byte[]> closure) {
      SyntheticLeiosBlocks.Built announcer =
          SyntheticLeiosBlocks.v2Block(
              1,
              ANNOUNCE_SLOT,
              new byte[32],
              SyntheticLeiosBlocks.announcement(ebHash, 4096),
              false,
              null,
              List.of());
      SyntheticLeiosBlocks.Built certRb =
          SyntheticLeiosBlocks.v2Block(
              2,
              CERT_SLOT,
              announcer.headerHash(),
              null,
              true,
              SyntheticLeiosBlocks.wellFormedCertificate(),
              List.of());
      EbFoldingBlockSink.ClosureResolver resolver =
          (slot, hash) ->
              slot == ANNOUNCE_SLOT && Arrays.equals(hash, ebHash)
                  ? Optional.of(closure)
                  : Optional.empty();
      Function<byte[], Optional<EbFoldingBlockSink.Announced>> parentAnnouncement =
          prevHash ->
              Arrays.equals(prevHash, announcer.headerHash())
                  ? Optional.of(new EbFoldingBlockSink.Announced(ANNOUNCE_SLOT, ebHash))
                  : Optional.empty();
      return new Chain(
          new MempoolPruneBlockSink(mempool, resolver, parentAnnouncement), announcer, certRb);
    }

    LedgerPoint announcePoint() {
      return new LedgerPoint(ANNOUNCE_SLOT, announcer.headerHash());
    }

    LedgerPoint certPoint() {
      return new LedgerPoint(CERT_SLOT, certRb.headerHash());
    }

    void adoptAnnouncer() {
      sink.applyBlock(announcePoint(), announcer.block());
    }

    void adoptCertRb() {
      sink.applyBlock(certPoint(), certRb.block());
    }
  }

  // ---- (-) a peer's standalone entry: the drain by transaction id -------------------------------

  /**
   * A relaxed mempool cannot drop a transaction because its inputs were spent, so the drain by id
   * is the only way a certified transaction leaves it. The id is the hash of the entry's body
   * ({@code Core.hs:663-667}), not of the entry.
   */
  @Test
  @DisplayName("(-) a certified standalone closure entry is drained under its transaction id")
  void aCertifiedStandaloneClosureEntryIsDrainedUnderItsTransactionId() {
    byte[] entry = standaloneEntry();
    byte[] txId = ConwayTx.txId(ConwayTx.decodeTransaction(entry).rawBody());
    assertFalse(
        Arrays.equals(txId, ConwayTx.txId(entry)),
        "precondition: the hash of a standalone entry is not its transaction id");

    Mempool mempool = Mempool.witnessesValid(10_000_000);
    mempool.admit(entry);
    assertTrue(mempool.hasTx(txId), "the transaction is held, under its transaction id");

    Chain chain = Chain.of(mempool, new byte[32], List.of(entry));
    chain.adoptAnnouncer();
    assertTrue(mempool.hasTx(txId), "an announced, uncertified EB confirms nothing");

    chain.adoptCertRb();
    assertFalse(
        mempool.hasTx(txId),
        "the CertRB confirms the closure: its transaction leaves the mempool by transaction id");

    chain.sink().rollbackTo(chain.announcePoint());
    assertTrue(
        mempool.hasTx(txId),
        "and it was drained with a re-admit record: rolling the CertRB back returns it");
  }

  // ---- (-) this node's own forged closure: the re-admit record ----------------------------------

  private static final byte[] INPUT = filled(32, 0x0A);

  /**
   * A full-validation mempool holding one overflow transaction, the EB this node forges from it,
   * and the closure the forge serves for that EB (a standalone entry, N27).
   */
  private record OwnEb(
      Map<Transaction.Input, UtxoEntry> tip, Mempool mempool, byte[] txId, Chain chain) {

    static OwnEb forge() {
      Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
      tip.put(new Transaction.Input(INPUT, 0), UtxoEntry.ofCoin(5000));
      Mempool mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
      byte[] body = body(INPUT, txOut(0x21, 5000));
      assertTrue(mempool.add(Mempool.Tx.decode(standalone(body))), "the transaction is held");

      LeiosProducerStore store = new LeiosProducerStore();
      LeiosProducerNotifier notifier = new LeiosProducerNotifier(mempool, store, 1 << 20);
      EndorserBlock eb = notifier.onForgeTick(ANNOUNCE_SLOT).orElseThrow();
      List<byte[]> closure = store.block(eb.id()).orElseThrow().txs();
      assertEquals(1, closure.size(), "the forged EB serves its one transaction");
      assertArrayEquals(
          mempool.snapshot().get(0).standaloneCbor().orElseThrow(),
          closure.get(0),
          "precondition: the forge serves the standalone transaction, not its body map");
      return new OwnEb(tip, mempool, ConwayTx.txId(body), Chain.of(mempool, eb.id(), closure));
    }

    /** What the UTxO sink, which runs before the prune sink, does when the CertRB is applied. */
    void foldSpendsTheInput() {
      tip.remove(new Transaction.Input(INPUT, 0));
    }

    /** What the UTxO sink does when the CertRB is rolled back. */
    void rollbackRestoresTheInput() {
      tip.put(new Transaction.Input(INPUT, 0), UtxoEntry.ofCoin(5000));
    }
  }

  /**
   * The transactions of a certified EB are confirmed by the CertRB ({@code applyLeiosClosure},
   * {@code Shelley/Ledger/Leios.hs:160-181}); when that block is rolled back they are unconfirmed
   * again and must be forgeable again. The mempool can return only what it drained by id.
   */
  @Test
  @DisplayName("(-) an own overflow transaction returns when its CertRB is rolled back")
  void anOwnOverflowTransactionReturnsWhenItsCertRbIsRolledBack() {
    OwnEb own = OwnEb.forge();
    Chain chain = own.chain();

    chain.adoptAnnouncer();
    assertTrue(own.mempool().hasTx(own.txId()), "announced, not certified: still held");

    own.foldSpendsTheInput();
    chain.adoptCertRb();
    assertFalse(own.mempool().hasTx(own.txId()), "certified: no longer held");

    own.rollbackRestoresTheInput();
    chain.sink().rollbackTo(chain.announcePoint());
    assertTrue(
        own.mempool().hasTx(own.txId()),
        "the CertRB is gone and the input is unspent again: the transaction must be held again");
  }

  // ---- (+) the valid neighbours
  // ------------------------------------------------------------------

  /** A rollback that keeps the CertRB keeps its confirmations: nothing is forged twice. */
  @Test
  @DisplayName("(+) a rollback that keeps the CertRB does not return its closure's transactions")
  void aRollbackThatKeepsTheCertRbDoesNotReturnItsTransactions() {
    OwnEb own = OwnEb.forge();
    Chain chain = own.chain();

    chain.adoptAnnouncer();
    own.foldSpendsTheInput();
    chain.adoptCertRb();
    assertFalse(own.mempool().hasTx(own.txId()), "certified: no longer held");

    chain.sink().rollbackTo(chain.certPoint());
    assertFalse(
        own.mempool().hasTx(own.txId()),
        "the CertRB is still on the chain: its transaction stays confirmed");
  }

  /**
   * The other admissible shape, a bare {@code transaction_body} map (the #129 vectors), is its own
   * body: the hash of the entry is the transaction id, as before.
   */
  @Test
  @DisplayName("(+) a bare body-map closure entry still drains under its transaction id")
  void aBareBodyMapClosureEntryStillDrainsUnderItsTransactionId() {
    byte[] entry = standaloneEntry();
    byte[] rawBody = ConwayTx.decodeTransaction(entry).rawBody();
    byte[] txId = ConwayTx.txId(rawBody);

    Mempool mempool = Mempool.witnessesValid(10_000_000);
    mempool.admit(entry);
    assertTrue(mempool.hasTx(txId), "the transaction is held");

    Chain chain = Chain.of(mempool, new byte[32], List.of(rawBody));
    chain.adoptAnnouncer();
    chain.adoptCertRb();
    assertFalse(mempool.hasTx(txId), "drained at the CertRB");

    chain.sink().rollbackTo(chain.announcePoint());
    assertTrue(mempool.hasTx(txId), "and returned when the CertRB is rolled back");
  }

  // ---- wire builders (as Regression_n27_forged_eb_closure_serves_standalone_transactions) -------

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** {@code {0: address, 1: coin}} to a testnet enterprise key address. */
  private static byte[] txOut(int addrFill, long coin) {
    byte[] addr = filled(29, addrFill);
    addr[0] = 0x60;
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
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
}
