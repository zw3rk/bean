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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.leios.LeiosProducerNotifier;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Regression (WP10) — the "forge packs NOTHING from an armed mempool" live report of 2026-07-15
 * (leios block 51815, slot 1222390, forged empty with 10 admitted chained txs).
 *
 * <p>The investigation (see the WP10 report) proved the forge pipeline itself is <b>sound</b>: the
 * live empty forge happened because the operator's chained batch double-spent a funding input that
 * a <em>previous</em> batch — diffused by bean over N2N and forged by another SPO — had already
 * spent canonically (magic-164 block 51762 carried tx {@code 5fe260f4…}, spending {@code
 * d766a031…#0} at 03:08Z; the fresh batch rooted at the same input was admitted at ~03:15Z against
 * bean's still-catching-up UTxO view, then correctly cascade-dropped by {@code
 * revalidateIncremental} — {@code "input spent on-chain"} — when the follow adopted that block).
 * The mempool was then genuinely empty at the forge tick, so the empty block and the nil EB
 * announcement were the CORRECT outputs.
 *
 * <p>These tests pin the two halves as executable facts:
 *
 * <ol>
 *   <li>{@link #armedChainedTxsPackIntoBodyAndOverflowForgesEb()} — the exact accused pipeline
 *       (armed from-genesis mempool → N2C-admitted chained Conway-wire txs stored in Dijkstra
 *       shape → the producer's packing seams → the v2 non-segwit body framing → the EB overflow
 *       forge) DOES pack the body and DOES forge the EB from the disjoint overflow. If this ever
 *       fails, the WP10 accusation has become real.
 *   <li>{@link #competingOnChainSpendCascadesTheWholeChainOutAndTheEmptyForgeIsCorrect()} — the
 *       live event's actual mechanism: one competing on-chain spend of the root input truthfully
 *       cascades the whole chained batch out of the mempool, after which an empty forge is the
 *       correct behaviour, not a packer defect.
 * </ol>
 */
final class Regression_wp10_armed_chained_txs_forge_pipeline {

  /** The forge slot of the live report (leios block 51815). */
  private static final long FORGE_SLOT = 1_222_390L;

  /** Per-hop fee — covers the genesis min-fee (44/byte + 155,381) for a ~7.4 KB tx. */
  private static final long FEE = 600_000;

  /** Filler outputs per tx (~33 B each) sizing each tx to ~7.4 KB, like the live 7,510 B batch. */
  private static final int PAD_OUTPUTS = 218;

  private static ShelleyGenesis genesis() throws IOException {
    Path fixture =
        Path.of("src/test/resources/genesis/preview-shelley-genesis.json").toAbsolutePath();
    return ShelleyGenesis.parse(Files.readString(fixture));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  /** A testnet enterprise key address (header 0x60) for the given payment vkey. */
  private static byte[] keyAddress(byte[] vkey) {
    byte[] keyHash = Blake2b.hash224(vkey);
    byte[] addr = new byte[29];
    addr[0] = 0x60; // type 6 (payment key hash, no stake part), network 0 (testnet)
    System.arraycopy(keyHash, 0, addr, 1, 28);
    return addr;
  }

  /**
   * One hop of the operator's chained self-payment batch, as the N2C wire carries it: a Conway
   * 4-element standalone {@code [body, wits, true, null]} (what {@code cardano-cli build-raw}
   * emits — the live log's {@code inWireArity=4}), spending {@code (prevTxId, 0)} and paying
   * output #0 back to the same key address, padded with 1-lovelace outputs so the batch overflows
   * one block body. Signed for real: the vkey witness verifies over the txid, so full phase-1
   * admission (UTXOW included) passes exactly as it did live.
   */
  private static byte[] chainedTx(
      byte[] secret, byte[] addr, byte[] prevTxId, long inputCoin, long fee) {
    long remainder = inputCoin - fee - PAD_OUTPUTS; // value conservation with 1-lovelace pads
    CborWriter body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(prevTxId)
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1 + PAD_OUTPUTS)
            .writeArrayHeader(2)
            .writeBytes(addr)
            .writeUInt(remainder);
    for (int i = 0; i < PAD_OUTPUTS; i++) {
      body.writeArrayHeader(2).writeBytes(addr).writeUInt(1);
    }
    byte[] rawBody = body.writeUInt(2).writeUInt(fee).toByteArray();
    byte[] txId = Blake2b.hash256(rawBody);
    byte[] wits =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(Ed25519.derivePublicKey(secret))
            .writeBytes(Ed25519.sign(secret, txId))
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(rawBody)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** The mempool + live-view shape of the live leios producer, with the chained batch admitted. */
  private record Fixture(
      Mempool mempool, Map<Transaction.Input, UtxoEntry> liveUtxo, Transaction.Input fundingInput) {}

  private static Fixture armedWithChainedBatch(int txCount) throws IOException {
    byte[] secret = filled(32, 0x07);
    byte[] addr = keyAddress(Ed25519.derivePublicKey(secret));
    byte[] fundingTxId = filled(32, 0x0A);
    Transaction.Input fundingInput = new Transaction.Input(fundingTxId, 0);

    Map<Transaction.Input, UtxoEntry> liveUtxo = new HashMap<>();
    long fundingCoin = 200_000_000;
    // The funding entry is key-locked by OUR key so the UTXOW witness rule engages for real.
    liveUtxo.put(
        fundingInput,
        new UtxoEntry(
            fundingCoin,
            Credential.keyHash(Blake2b.hash224(Ed25519.derivePublicKey(secret))),
            com.zw3rk.bean.ledger.conway.MultiAsset.EMPTY));

    Mempool mempool = Mempool.witnessesValid(1 << 22);
    // magic-164 is a Dijkstra chain: the live node stores the native 3-element shape at admission.
    mempool.setDijkstraTip(() -> true);
    assertTrue(
        FullNodeMain.armFromGenesisMempool(mempool, liveUtxo, genesis(), 0),
        "the from-genesis arming (WP6) must engage");
    assertTrue(mempool.isFullValidationEnabled());

    byte[] prevTxId = fundingTxId;
    long coin = fundingCoin;
    for (int i = 0; i < txCount; i++) {
      byte[] txCbor = chainedTx(secret, addr, prevTxId, coin, FEE);
      Mempool.Result result = mempool.admit(txCbor, /* localOrigin= */ true); // the N2C path
      assertInstanceOf(
          Mempool.Accepted.class, result, "chained tx " + i + " must be admitted: " + result);
      prevTxId = ((Mempool.Accepted) result).txId();
      coin = coin - FEE - PAD_OUTPUTS; // next hop spends output #0 (the remainder)
    }
    assertEquals(txCount, mempool.size(), "all chained txs are held");
    return new Fixture(mempool, liveUtxo, fundingInput);
  }

  /**
   * The accused pipeline, end to end on the REAL seams: armed mempool + N2C-admitted chained txs +
   * a Dijkstra v2 forge tick's packing ⇒ the body MUST contain txs AND the overflow MUST forge an
   * EB. This is the executable refutation of the WP10 hypothesis — the pipeline packs.
   */
  private static byte[] assembleW42(BlockPacker.Packed<Mempool.Tx> packed) {
    List<byte[]> whole = new java.util.ArrayList<>();
    for (RawTx tx : packed.rawTxs()) {
      whole.add(
          NonSegregatedBlockBody.blockTransaction(
              tx.body(), tx.witnessSet(), tx.auxiliaryData(), tx.valid()));
    }
    return NonSegregatedBlockBody.assembleW36(whole, Optional.empty(), Optional.empty());
  }

  @org.junit.jupiter.api.AfterEach
  void resetLeiosPrototype() {
    com.zw3rk.bean.ledger.conway.LeiosPrototype.resetForTesting();
  }

  @org.junit.jupiter.api.Test
  void armedChainedTxsPackIntoBodyAndOverflowForgesEb() throws IOException {
    Fixture fx = armedWithChainedBatch(10);
    Mempool mempool = fx.mempool();
    var warned = new java.util.concurrent.atomic.AtomicBoolean();

    // 1. The forge-tick snapshot: armed ⇒ the full held set, no relaxed-mempool fail-closed.
    List<Mempool.Tx> snapshot = ProducerWiring.forgeableMempoolSnapshot(mempool, warned);
    assertEquals(10, snapshot.size(), "the armed mempool snapshot feeds the packer");
    assertFalse(warned.get(), "no relaxed-mempool warning on an armed mempool");

    // 2. The WP6 genesis-fallback packing limits (the snapshot-less leios producer path:
    //    servedPParams == null ⇒ the shelley-genesis scalars, NOT the empty-block fail-closed).
    BlockPacker.Limits limits = ProducerWiring.blockPackingLimits(null, genesis().protocolParams(), warned);
    assertEquals(65_536, limits.maxBlockBodySize(), "genesis maxBlockBodySize drives rbCap");

    // 3. The v2 (Dijkstra, protocol major 12) pack — the exact pendingTxs computation.
    long extra = ProducerWiring.extraBodyBytesForForge(12, null, FORGE_SLOT);
    // The format the forge actually writes for a W42 Dijkstra major (the production selector).
    com.zw3rk.bean.ledger.conway.LeiosPrototype.arm(
        com.zw3rk.bean.ledger.conway.LeiosPrototype.W42);
    BlockPacker.BodyFormat format = ProducerWiring.bodyFormatForForge(12);
    assertEquals(BlockPacker.BodyFormat.NON_SEGREGATED_W42, format);
    BlockPacker.Packed<Mempool.Tx> packed =
        ProducerWiring.packMempoolSnapshotForForge(snapshot, limits, extra, format);
    assertFalse(packed.rawTxs().isEmpty(), "WP10 accusation: the body MUST contain txs");
    assertEquals(packed.selected().size(), packed.rawTxs().size());
    assertEquals(0, packed.droppedForExUnits(), "plain payments carry no exUnits");
    assertEquals(
        10 - packed.selected().size(),
        packed.droppedForSize(),
        "every non-selected tx was a size drop, not a silent null-RawTx skip");

    // 3b. Assembled the way ForgeLoop does under W42, the body fits maxBlockBodySize — at the
    //     real cap and at a cap pinned to the exact assembled size (no slack for a mis-sized
    //     packer: SEGWIT sizing would pack a body the W42 encoding pushes over the cap).
    byte[] assembled = assembleW42(packed);
    assertTrue(
        assembled.length <= limits.maxBlockBodySize(),
        "W42 body " + assembled.length + " exceeds maxBlockBodySize " + limits.maxBlockBodySize());
    BlockPacker.Limits tight = new BlockPacker.Limits(assembled.length);
    BlockPacker.Packed<Mempool.Tx> tightPacked =
        ProducerWiring.packMempoolSnapshotForForge(snapshot, tight, extra, format);
    assertEquals(
        packed.selected().size(),
        tightPacked.selected().size(),
        "a cap equal to the exact W42 size must still admit the same txs (no over-estimate)");
    BlockPacker.Limits oneShort = new BlockPacker.Limits(assembled.length - 1L);
    BlockPacker.Packed<Mempool.Tx> shortPacked =
        ProducerWiring.packMempoolSnapshotForForge(snapshot, oneShort, extra, format);
    assertTrue(
        assembleW42(shortPacked).length <= oneShort.maxBlockBodySize(),
        "the packer must budget the bytes the W42 forge writes (no under-estimate)");
    assertEquals(
        packed.selected().size() - 1,
        shortPacked.selected().size(),
        "one byte under the exact W42 size must drop exactly one tx");

    // 4. Every packed tx re-frames into the respin non-segwit [body, wits, aux/null] element —
    //    the v2 ForgeLoop body build cannot drop it.
    for (RawTx tx : packed.rawTxs()) {
      assertNotNull(
          NonSegregatedBlockBody.transaction(tx.body(), tx.witnessSet(), tx.auxiliaryData()));
    }

    // 5. The EB share is the DISJOINT overflow (research pin NodeKernel.hs:885-931) — with a
    //    ~74 KB batch over a 65,536 B body cap it MUST be non-empty.
    List<Mempool.Tx> overflow = ProducerWiring.ebOverflowShare(snapshot, packed.selected());
    assertFalse(overflow.isEmpty(), "WP10 acceptance: the overflow MUST exist to forge an EB");
    assertEquals(10, packed.selected().size() + overflow.size(), "body + overflow partition");

    // 6. The overflow forges the announced EB (the announceOverflow → forgeFrom path).
    LeiosProducerNotifier notifier =
        new LeiosProducerNotifier(mempool, new LeiosProducerStore(), 12_000_000);
    Optional<EndorserBlock> eb = notifier.forgeFrom(FORGE_SLOT, overflow);
    assertTrue(eb.isPresent(), "WP10 acceptance: the overflow MUST forge an EB");
    assertEquals(overflow.size(), eb.get().referenceCount(), "the EB references the overflow txs");

    // 7. Announcement construction is non-destructive: every tx remains available until
    //    certification, while the live reservation prevents the same overflow from being packed
    //    into a second EB. Aborting the uncommitted announcement releases it for a later attempt.
    assertEquals(10, mempool.size(), "announcement reservation must not drain the mempool");
    assertTrue(
        notifier.forgeFrom(FORGE_SLOT + 1, overflow).isEmpty(),
        "reserved overflow must not be packed into a duplicate EB");
    notifier.abort(eb.orElseThrow().id());
    assertTrue(
        notifier.forgeFrom(FORGE_SLOT + 2, overflow).isPresent(),
        "aborting the announcement must restore forge liveness");
  }

  /**
   * The live event's ACTUAL mechanism (the WP10 root cause): a competing spend of the chain's root
   * input lands on-chain (magic-164 block 51762 — the previous batch's tx, diffused by bean and
   * forged by another SPO), the follow-path revalidate truthfully cascades ALL held descendants
   * out ({@code "input spent on-chain"}), and the next forge tick correctly packs nothing —
   * an empty block with a nil EB announcement is CORRECT behaviour, not a packer defect.
   */
  @org.junit.jupiter.api.Test
  void competingOnChainSpendCascadesTheWholeChainOutAndTheEmptyForgeIsCorrect()
      throws IOException {
    Fixture fx = armedWithChainedBatch(10);
    Mempool mempool = fx.mempool();

    // The adopted block spends the funding input: the live UTxO view (the validation base) loses
    // the entry, exactly what folding canonical block 51762 did to the live view.
    fx.liveUtxo().remove(fx.fundingInput());
    mempool.revalidate(); // what MempoolPruneBlockSink runs on every adopted block

    assertEquals(
        0,
        mempool.size(),
        "the whole chained batch cascades out — tx1's input is spent on-chain, every descendant"
            + " loses its ancestor output");

    // The next forge tick has genuinely nothing to pack: the empty body + nil announcement the
    // live node produced at slot 1222390 is the CORRECT output of this state.
    var warned = new java.util.concurrent.atomic.AtomicBoolean();
    List<Mempool.Tx> snapshot = ProducerWiring.forgeableMempoolSnapshot(mempool, warned);
    assertTrue(snapshot.isEmpty(), "nothing forgeable remains");
    assertFalse(warned.get(), "and NOT because the mempool was relaxed");
    List<Mempool.Tx> overflow = ProducerWiring.ebOverflowShare(snapshot, List.of());
    assertTrue(overflow.isEmpty(), "no overflow ⇒ nil EB announcement (eb=None) is correct");
  }
}
