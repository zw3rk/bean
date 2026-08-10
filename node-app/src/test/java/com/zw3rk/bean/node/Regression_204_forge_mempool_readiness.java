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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Regression for #204 — the forge may only build on a tip the mempool has been reconciled with.
 *
 * <p><b>The race.</b> {@code NodeFollower.persistFollowedBlock} links a followed block into the
 * chain store <em>first</em> ({@code chainDb.addBlock}) and applies the ledger sinks
 * afterwards ({@code ledger.applyBlock}). Between those two statements the chain tip is the new
 * block while the UTxO, reward-account and mempool state all still describe its parent. A forge tick
 * landing there selects the new tip and builds its body from a held set reconciled only against the
 * parent — inputs the new block spent look unspent, withdrawals it invalidated look like complete
 * drains — and the append onto that tip <em>succeeds</em>, because the chain store already holds it.
 * The result is a signed block the network rejects.
 *
 * <p>A second, narrower window sits inside the sink fan-out: the UTxO sink has applied but the
 * mempool prune, which runs last, has not. Both windows close at the same instant, so one readiness
 * point — published only once prune/revalidate completes — covers both.
 *
 * <p>These tests drive the two interleavings deterministically through {@link
 * ProducerWiring#composeMempoolReadiness}, which is where the tip actually being extended is known.
 */
final class Regression_204_forge_mempool_readiness {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static StoredBlock block(long blockNo, long slot, int hashByte) {
    return new StoredBlock(blockNo, slot, filled(32, hashByte), new byte[0], new byte[0]);
  }

  private static LedgerPoint pointOf(StoredBlock b) {
    return new LedgerPoint(b.slotNo(), b.hash());
  }

  private static byte[] fixture(String path) throws IOException {
    try (InputStream in = Regression_204_forge_mempool_readiness.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("missing fixture: " + path);
      }
      return in.readAllBytes();
    }
  }

  private static byte[] bareConwayBlock(byte[] wrapped) {
    byte[] union = BlockView.unwrapFetchedBlock(wrapped);
    CborReader reader = new CborReader(MemorySegment.ofArray(union));
    reader.readArrayHeader();
    assertEquals(BlockView.CONWAY_BLOCK, reader.readUInt(), "fixture must be Conway");
    return reader.readRawItem().toArray(ValueLayout.JAVA_BYTE);
  }

  /** An armed (full-validation) mempool over a one-entry tip UTxO. */
  private static Mempool armed() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    base.put(new Transaction.Input(filled(32, 0x01), 0), UtxoEntry.ofCoin(10_000_000L));
    Mempool mempool = new Mempool(base, new ProtocolParams(0, 0), 0, 1 << 20);
    assertTrue(mempool.isFullValidationEnabled(), "armed at construction");
    return mempool;
  }

  /** The gate under test, with no inner gate wired (the ordinary no-veto production shape). */
  private static ForgeLoop.ForgeableGate gate(Mempool mempool) {
    return ProducerWiring.composeMempoolReadiness(null, mempool);
  }

  // -----------------------------------------------------------------------------------------
  // Interleaving 1: chainDb.addBlock has linked the block, ledger.applyBlock has NOT run.
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName("(−) a tip linked into the chain store but not yet applied to the sinks is not forgeable")
  void tipLinkedButSinksNotYetAppliedSkipsTheSlot() {
    Mempool mempool = armed();
    StoredBlock parent = block(100, 1_000, 0xAA);
    StoredBlock justLinked = block(101, 1_001, 0xBB);

    // Steady state: everything reconciled at the parent, and the parent is forgeable.
    mempool.publishRevalidatedAt(pointOf(parent));
    assertTrue(
        gate(mempool).decide(1_050, Optional.of(parent)).forge(), "the reconciled tip is forgeable");

    // NodeFollower.persistFollowedBlock has run chainDb.addBlock(justLinked) but not yet
    // ledger.applyBlock — so the forge would select justLinked while the mempool still describes
    // parent. THIS is the interleaving that forges an invalid block.
    assertFalse(
        gate(mempool).decide(1_051, Optional.of(justLinked)).forge(),
        "building on a tip the mempool has not seen produces a block the network rejects");
  }

  // -----------------------------------------------------------------------------------------
  // Interleaving 2: the UTxO sink has applied, the mempool prune (last in the composite) has not.
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName("(−) a tip applied to the UTxO sink but not yet pruned from the mempool is not forgeable")
  void tipAppliedToUtxoButNotYetPrunedSkipsTheSlot() {
    Mempool mempool = armed();
    StoredBlock parent = block(200, 2_000, 0xC1);
    StoredBlock applying = block(201, 2_001, 0xC2);
    mempool.publishRevalidatedAt(pointOf(parent));

    // Mid-fan-out: NodeBootstrap.composeFollowSink runs the UTxO sink and the ledger-state tracker
    // before MempoolPruneBlockSink, so the mempool's readiness point still names the parent even
    // though the block is partly applied. The gate must not forge here either.
    assertFalse(
        gate(mempool).decide(2_050, Optional.of(applying)).forge(),
        "a half-applied block leaves the held set describing the parent");

    // Once the prune sink finishes it publishes, and the same tip becomes forgeable.
    mempool.publishRevalidatedAt(pointOf(applying));
    assertTrue(
        gate(mempool).decide(2_051, Optional.of(applying)).forge(),
        "reconciliation complete — the forge is released");
  }

  // -----------------------------------------------------------------------------------------
  // Identity: a point is a (slot, hash) pair, and the hash half carries the weight.
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName("(−) an equal-slot, different-hash tip is a different block and is not forgeable")
  void equalSlotDifferentHashIsNotAMatch() {
    Mempool mempool = armed();
    StoredBlock ours = block(300, 3_000, 0xD1);
    StoredBlock competing = block(300, 3_000, 0xD2); // same slot, competing fork
    mempool.publishRevalidatedAt(pointOf(ours));

    assertFalse(
        gate(mempool).decide(3_050, Optional.of(competing)).forge(),
        "reconciling against the losing block of a slot battle says nothing about the winner");
    assertTrue(gate(mempool).decide(3_050, Optional.of(ours)).forge(), "…but our own block matches");
  }

  // -----------------------------------------------------------------------------------------
  // Startup and genesis: fail-closed on unknown, live on a genuinely empty chain.
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName("(−) an armed mempool that has never been reconciled forges nothing")
  void unreconciledMempoolFailsClosed() {
    Mempool mempool = armed(); // nothing published: the state reflects no known point
    assertFalse(
        gate(mempool).decide(4_000, Optional.of(block(400, 4_000, 0xE1))).forge(),
        "unknown reconciliation state must fail closed, not forge on hope");
  }

  @Test
  @DisplayName("(+) an empty chain is a known point, so a genesis producer still forges")
  void genesisOriginIsReadyNotUnknown() {
    Mempool mempool = armed();
    mempool.publishRevalidatedAt(Mempool.ORIGIN);
    assertTrue(
        gate(mempool).decide(0, Optional.empty()).forge(),
        "ORIGIN is an explicit 'reconciled with the empty chain' — distinct from null/unknown");
    // And it is not a wildcard: once a real block exists, ORIGIN no longer matches it.
    assertFalse(
        gate(mempool).decide(1, Optional.of(block(1, 1, 0xE2))).forge(),
        "ORIGIN must not stand in for an arbitrary tip");
  }

  // -----------------------------------------------------------------------------------------
  // Composition: the wrapper must not change the decisions it wraps.
  // -----------------------------------------------------------------------------------------

  @Test
  @DisplayName("a null inner gate means 'forge on the tip read', not a NullPointerException")
  void nullInnerGateIsTreatedAsAlwaysForgeable() {
    Mempool mempool = armed();
    StoredBlock tip = block(500, 5_000, 0xF1);
    mempool.publishRevalidatedAt(pointOf(tip));
    ForgeLoop.Verdict verdict = gate(mempool).decide(5_000, Optional.of(tip));
    assertTrue(verdict.forge(), "no inner gate wired ⇒ forgeable");
    assertEquals(Optional.of(tip), verdict.tip(), "and it forges on the tip that was read");
  }

  @Test
  @DisplayName("an inner SKIP is preserved even when the mempool is perfectly reconciled")
  void innerSkipIsNeverOverturned() {
    Mempool mempool = armed();
    StoredBlock tip = block(600, 6_000, 0xF2);
    mempool.publishRevalidatedAt(pointOf(tip));
    ForgeLoop.ForgeableGate skipping = (slot, t) -> ForgeLoop.Verdict.skip();
    assertFalse(
        ProducerWiring.composeMempoolReadiness(skipping, mempool)
            .decide(6_000, Optional.of(tip))
            .forge(),
        "readiness only ever subtracts forgeability; it never grants it");
  }

  /**
   * The known liveness cost, pinned so it stays a decision rather than a surprise.
   *
   * <p>After bean forges, {@code ForgeLoop} advances the chain store but {@code
   * ProducerWiring.onForged} only drains the confirmed transactions — it does not apply the block
   * through the UTxO/reward/prune sinks, so {@code revalidatedAt} still names the parent and this
   * gate skips the next led slot until the follow loop heals onto bean's own block.
   *
   * <p>This is the safe direction (the derived state really does describe the parent), but it is a
   * real cost. Closing it requires local self-adoption; publishing the forged point from {@code
   * onForged} would assert a reconciliation that never happened.
   */
  @Test
  @DisplayName("(−) after a SELF-forge the next led slot is skipped until the block reaches the sinks")
  void selfForgedTipIsNotReadyUntilItReachesTheSinks() {
    Mempool mempool = armed();
    StoredBlock parent = block(800, 8_000, 0xE1);
    StoredBlock ourFreshBlock = block(801, 8_001, 0xE2);

    // State right after a self-forge: the mempool was last reconciled at the PARENT (onForged does
    // not publish), while the chain store — and so the next gate verdict — already carries ours.
    mempool.publishRevalidatedAt(pointOf(parent));

    assertFalse(
        gate(mempool).decide(8_002, Optional.of(ourFreshBlock)).forge(),
        "bean's own just-forged block has not been applied to the derived-state sinks, so the"
            + " next led slot is skipped — a known liveness cost of the exact-tip gate, not a bug"
            + " to be papered over by publishing the forged point");

    // And it recovers exactly when the block actually reaches the sinks (the reorg heal).
    mempool.publishRevalidatedAt(pointOf(ourFreshBlock));
    assertTrue(
        gate(mempool).decide(8_003, Optional.of(ourFreshBlock)).forge(),
        "once the self-forged block is applied, forging resumes");
  }

  @Test
  @DisplayName("(+) local self-adoption advances the exact-tip readiness before the next led slot")
  void selfForgedBlockIsAppliedThroughTheSharedAdoptionSink() {
    Mempool mempool = armed();
    StoredBlock parent = block(900, 9_000, 0xA1);
    byte[] hash = filled(32, 0xA2);
    byte[] rawBlock = new byte[] {(byte) 0x82, 0x01, 0x02};
    ForgeLoop.Forged forged =
        new ForgeLoop.Forged(
            901, 9_001, hash, new byte[] {1}, rawBlock, new byte[] {2}, parent.hash());
    mempool.publishRevalidatedAt(pointOf(parent));
    AtomicInteger applies = new AtomicInteger();
    BlockSink sharedAdoptionSink =
        new BlockSink() {
          @Override
          public void applyBlock(LedgerPoint point, byte[] raw) {
            assertEquals(new LedgerPoint(9_001, hash), point, "the forged point is exact");
            assertTrue(Arrays.equals(rawBlock, raw), "the sink receives the forged block bytes");
            applies.incrementAndGet();
            mempool.publishRevalidatedAt(point);
          }

          @Override
          public void rollbackTo(LedgerPoint point) {}
        };

    ProducerWiring.selfAdoptForged(sharedAdoptionSink, forged);

    assertEquals(1, applies.get(), "the same adoption sink is invoked exactly once");
    assertTrue(
        gate(mempool).decide(9_002, Optional.of(block(901, 9_001, 0xA2))).forge(),
        "the next led slot is live immediately after local self-adoption");
  }

  @Test
  @DisplayName("(+) Conway self-adoption uses the exact era-wrapped block and restores liveness")
  void conwaySelfAdoptionFeedsTheProductionCompositeShape() throws IOException {
    Mempool mempool = armed();
    byte[] wrapped = BlockView.unwrapFetchedBlock(fixture("/block/preview-conway-block-txs.cbor"));
    byte[] bare = bareConwayBlock(wrapped);
    byte[] hash = filled(32, 0xB2);
    LedgerPoint parent = new LedgerPoint(9_999, filled(32, 0xB1));
    LedgerPoint forgedPoint = new LedgerPoint(10_000, hash);
    mempool.publishRevalidatedAt(parent);
    ForgeLoop.Forged forged =
        new ForgeLoop.Forged(
            1_000,
            forgedPoint.slot(),
            hash,
            new byte[] {1},
            bare,
            wrapped,
            new byte[] {2},
            parent.hash(),
            0L,
            0);
    BlockSink productionShape =
        new CompositeBlockSink(
            List.of(new LedgerStateTracker(), new MempoolPruneBlockSink(mempool)));

    assertDoesNotThrow(
        () -> ProducerWiring.selfAdoptForged(productionShape, forged),
        "the real production decoder requires [era, era_block], never bare conway_block");
    assertEquals(forgedPoint, mempool.revalidatedAt(), "the real prune sink publishes readiness");
    assertTrue(
        gate(mempool).decide(10_001, Optional.of(block(1_000, 10_000, 0xB2))).forge(),
        "the next led slot is live after the complete production-shaped fan-out");
  }

  @Test
  @DisplayName("an unarmed (relaxed) mempool is not gated — it has no derived state to be stale")
  void relaxedMempoolIsNotSubjectToTheReadinessGate() {
    Mempool relaxed = Mempool.witnessesValid(1 << 20);
    assertFalse(relaxed.isFullValidationEnabled(), "relaxed by construction");
    assertTrue(
        gate(relaxed).decide(7_000, Optional.of(block(700, 7_000, 0xF3))).forge(),
        "a relaxed mempool forges empty bodies anyway (forgeableMempoolSnapshot), so gating it"
            + " would only cost slots");
  }
}
