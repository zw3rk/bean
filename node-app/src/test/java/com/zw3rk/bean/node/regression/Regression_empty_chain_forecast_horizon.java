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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.ForgeAdoptionLedger;
import com.zw3rk.bean.node.FromGenesisEpochNonce;
import com.zw3rk.bean.node.forge.BlockProducer;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Upstream parity for a late-armed producer on an empty chain: inside the ledger-view forecast
 * horizon bean forges with exactly the nonce upstream computes for the slot (the η₀ fixed point);
 * at or past the horizon bean refuses exactly where upstream refuses ({@code TraceNoLedgerView}),
 * with a distinct ledger reason and one log line per epoch.
 *
 * <p>Upstream rule at the pins (cardano-ledger@cd8b7fab, ouroboros-consensus@04a5353c): the forge
 * loop forecasts the ledger view first and exits the slot past {@code maxFor = addSlots swindow
 * (succWithOrigin tipSlot)}; on an empty chain the tip is {@code Origin} (successor slot 0) and
 * {@code swindow = ceil(3k/f)}, so slots {@code [0, N)} forge with the ticked η₀ and slots {@code
 * >= N} refuse. The tick itself is the single boolean-transition fixed point η₀.
 */
final class Regression_empty_chain_forecast_horizon {

  // Synthetic consensus params (same shape as FromGenesisEpochNonceTest): epoch 0 = [0,100),
  // epoch 1 = [100,200), …, horizon N = ceil(3k/f) = ceil(12) = 12, so epoch 0 straddles the
  // boundary (slots 0–11 forge, slots 12–99 refuse) — the live slot-2234 arming (k=3, f=0.05,
  // epoch_length=600, N=180, epoch 3) is the same shape at scale.
  private static final long EPOCH_LENGTH = 100;
  private static final long K = 2;
  private static final double F = 0.5;
  private static final long WINDOW = 16; // ceil(4k/f), the producer's randomness window
  private static final long HORIZON = 12; // ceil(3k/f), the forecast horizon

  // Narrow epochs so the horizon spans several: epochLength 10, N = 12 — slots 10–11 are epoch 1
  // yet still inside the horizon and must forge with η₀ (the cross-epoch fixed point).
  private static final long NARROW_EPOCH_LENGTH = 10;

  private static final byte[] ETA0 = filled(0xE0); // synthetic η₀ (non-neutral)

  private static byte[] filled(int b) {
    byte[] a = new byte[32];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static FromGenesisEpochNonce engine() {
    return engine(EpochSchedule.fromGenesis(EPOCH_LENGTH));
  }

  private static FromGenesisEpochNonce engine(EpochSchedule epochs) {
    return new FromGenesisEpochNonce(ETA0, epochs, K, F, () -> -1L);
  }

  @Test
  void forecastHorizonIsCeil3kOverF() {
    assertEquals(HORIZON, engine().forecastHorizon(), "ceil(3·2/0.5) = 12");
    FromGenesisEpochNonce liveLike =
        new FromGenesisEpochNonce(
            ETA0, EpochSchedule.fromGenesis(600), 3, 0.05, () -> -1L);
    assertEquals(180, liveLike.forecastHorizon(), "live incident params: ceil(3·3/0.05) = 180");
  }

  @Test
  void emptyChainGateBoundaries() {
    FromGenesisEpochNonce e = engine();
    assertTrue(e.isEmptyChain(), "nothing folded, no holes: still the empty chain");
    assertFalse(e.isEmptyChainPastHorizon(HORIZON - 1), "slot N-1 is inside the horizon");
    assertTrue(e.isEmptyChainPastHorizon(HORIZON), "slot N is where upstream refuses");
    assertTrue(e.isEmptyChainPastHorizon(150), "a late-armed slot is past the horizon");
  }

  @Test
  void emptyChainServesEta0InsideHorizonEpoch0() {
    // Unchanged pre-existing behaviour: the fold's epoch IS 0, so forEpoch(0) serves η₀.
    FromGenesisEpochNonce e = engine();
    assertEquals(0, e.currentEpoch(), "empty chain: the fold sits at the genesis epoch");
    assertArrayEquals(ETA0, e.forEpoch(0), "epoch-0 η is η₀ on an empty chain");
  }

  @Test
  void insideHorizonLaterEpochForgesWithEta0() {
    // Narrow epochs: slots 10–11 are epoch 1 yet inside the horizon (N=12). Upstream ticks once
    // across the empty epoch and forges with η₀; bean must do the same (fails on master: null).
    EpochSchedule narrow = EpochSchedule.fromGenesis(NARROW_EPOCH_LENGTH);
    FromGenesisEpochNonce e = engine(narrow);
    assertEquals(1, narrow.epochOf(10), "slot 10 is epoch 1 on narrow epochs");
    assertArrayEquals(ETA0, e.forEpoch(1), "epoch-1 η on an empty chain is η₀");
    AtomicReference<byte[]> seenNonce = new AtomicReference<>(null);
    Optional<ForgeLoop.Forged> forged =
        producerAt(11, narrow, e, seenNonce).produce(Clock.systemUTC());
    assertTrue(forged.isPresent(), "slot 11 (epoch 1, inside horizon) must reach the forge");
    assertArrayEquals(ETA0, seenNonce.get(), "the forge is handed η₀");
  }

  @Test
  void horizonBoundaryIsExactThroughProduce() {
    // Fable nit: the exact boundary through the real path — slot N-1 forges with eta0, slot N
    // (the first slot upstream refuses) does not, with the distinct reason.
    FromGenesisEpochNonce e = engine();
    AtomicReference<byte[]> seenNonce = new AtomicReference<>(null);
    assertTrue(
        producerAt(HORIZON - 1, EpochSchedule.fromGenesis(EPOCH_LENGTH), e, seenNonce)
            .produce(Clock.systemUTC())
            .isPresent(),
        "slot N-1 is inside the horizon: must forge");
    assertArrayEquals(ETA0, seenNonce.get(), "slot N-1 forges with eta0");
    BlockProducer atHorizon =
        producerAt(
            HORIZON, EpochSchedule.fromGenesis(EPOCH_LENGTH), e, new AtomicReference<>(null));
    assertTrue(
        atHorizon.produce(Clock.systemUTC()).isEmpty(), "slot N is refused, like upstream");
    assertEquals(
        BlockProducer.OutcomeReason.EMPTY_CHAIN_PAST_HORIZON, atHorizon.lastOutcomeReason());
  }

  @Test
  void followSourceWiresGateAndThrottle() {
    // Fable nit: produce() reaches the refusal through these two interface methods, so exercise
    // the throttle through the same followSource() object the producer calls — not just the
    // engine directly. The per-slot refusal counts in pastHorizonRefusesWithDistinctReason prove
    // produce() invokes the gate; this proves the gate and the throttle are the ones wired in.
    FromGenesisEpochNonce e = engine();
    BlockProducer.FollowEpochNonce src = e.followSource();
    assertFalse(src.isEmptyChainPastHorizon(HORIZON - 1), "slot N-1 is inside the horizon");
    assertTrue(src.isEmptyChainPastHorizon(HORIZON), "slot N is past the horizon");
    assertTrue(src.logEmptyChainPastHorizonOncePerEpoch(150, 1), "first refusal in epoch 1 logs");
    assertFalse(
        src.logEmptyChainPastHorizonOncePerEpoch(151, 1), "second refusal in epoch 1 stays quiet");
  }

  @Test
  void threeProducerClusterArmsInsideHorizonOnAnEmptyChainAndForges() {
    // Three producers arm at slots 5 (epoch 0), 10 and 11 (epoch 1) on ONE empty chain's η source,
    // all inside the horizon. All three reach the forge with η₀, so the first block can be forged
    // and the chain bootstraps. (Fails on master: epochs 1+ read NO_ETA.)
    EpochSchedule narrow = EpochSchedule.fromGenesis(NARROW_EPOCH_LENGTH);
    FromGenesisEpochNonce eta = engine(narrow);
    long[] slots = {5L, 10L, 11L};
    for (long slot : slots) {
      AtomicReference<byte[]> seenNonce = new AtomicReference<>(null);
      Optional<ForgeLoop.Forged> forged =
          producerAt(slot, narrow, eta, seenNonce).produce(Clock.systemUTC());
      assertTrue(
          forged.isPresent(),
          "slot " + slot + ": an inside-horizon producer on an empty chain must reach the forge");
      assertArrayEquals(
          ETA0,
          seenNonce.get(),
          "slot " + slot + ": the forge is handed η₀, the network's nonce for an empty chain");
    }
  }

  @Test
  void pastHorizonRefusesWithDistinctReason() {
    // Slots 150/250/350 (epochs 1–3) are past the horizon (N=12): no forge, and the reason is the
    // distinct EMPTY_CHAIN_PAST_HORIZON — never a bare NO_ETA. (Fails on master: epoch-0 slots
    // past the horizon forge there, later epochs read NO_ETA.)
    FromGenesisEpochNonce e = engine();
    for (long slot : new long[] {150L, 250L, 350L}) {
      AtomicReference<byte[]> seenNonce = new AtomicReference<>(null);
      BlockProducer p = producerAt(slot, EpochSchedule.fromGenesis(EPOCH_LENGTH), e, seenNonce);
      Optional<ForgeLoop.Forged> forged = p.produce(Clock.systemUTC());
      assertTrue(forged.isEmpty(), "slot " + slot + ": past the horizon — must not forge");
      assertEquals(
          BlockProducer.OutcomeReason.EMPTY_CHAIN_PAST_HORIZON,
          p.lastOutcomeReason(),
          "slot " + slot + ": the ledger reason is distinct from NO_ETA");
      assertNull(seenNonce.get(), "slot " + slot + ": the forge is never reached");
    }
  }

  @Test
  void epoch0PastHorizonRefusesToo() {
    // Epoch granularity would over-forge: slots 12–99 are epoch 0 (forEpoch(0) is η₀) yet past
    // the horizon, so the per-slot gate — not the epoch nonce — must refuse them.
    FromGenesisEpochNonce e = engine();
    AtomicReference<byte[]> seenNonce = new AtomicReference<>(null);
    BlockProducer p =
        producerAt(90, EpochSchedule.fromGenesis(EPOCH_LENGTH), e, seenNonce);
    Optional<ForgeLoop.Forged> forged = p.produce(Clock.systemUTC());
    assertTrue(forged.isEmpty(), "slot 90 is epoch 0 but past the horizon — must not forge");
    assertEquals(
        BlockProducer.OutcomeReason.EMPTY_CHAIN_PAST_HORIZON, p.lastOutcomeReason());
  }

  @Test
  void pastHorizonLogsOncePerEpoch() {
    // The refusal logs ONE clear line per epoch, not per slot: the second slot in epoch 1 logs
    // nothing, the first slot of epoch 2 logs again. Asserted through the same method the
    // producer calls (its boolean return), plus the exact line wording.
    FromGenesisEpochNonce e = engine();
    assertEquals(
        "⚒️ cannot forge: empty chain past the forecast horizon (slot 2234 >= ceil(3k/f)=180"
            + " after system start); arm producers within 180 slots of system start",
        FromGenesisEpochNonce.emptyChainPastHorizonMessage(2234, 180),
        "the log line names the slot, the horizon, and the remedy");
    assertTrue(e.logEmptyChainPastHorizonOncePerEpoch(150, 1), "first refusal in epoch 1 logs");
    assertFalse(
        e.logEmptyChainPastHorizonOncePerEpoch(151, 1), "second refusal in epoch 1 stays quiet");
    assertTrue(e.logEmptyChainPastHorizonOncePerEpoch(250, 2), "epoch 2 logs once");
  }

  @Test
  void pastHorizonLedgerRowCarriesDistinctReason() {
    // The forge-adoption ledger row for a past-horizon skip carries empty_chain_past_horizon —
    // auditable separately from no_eta skips.
    List<String> rows = new ArrayList<>();
    ForgeAdoptionLedger ledger = new ForgeAdoptionLedger(rows::add);
    String pool = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef";
    ledger.onLedSlot(
        "devnet",
        150L,
        pool,
        BlockProducer.OutcomeReason.EMPTY_CHAIN_PAST_HORIZON,
        null,
        Optional.empty(),
        "2026-11-30T00:00:00Z");
    assertEquals(1, rows.size(), "an unknown-eligibility skip is recorded");
    assertTrue(
        rows.get(0).contains("empty_chain_past_horizon"),
        "the row carries the distinct reason: " + rows.get(0));
    assertFalse(
        rows.get(0).contains("no_eta"), "the row never reads as a bare no_eta skip");
    assertTrue(
        ForgeAdoptionLedger.recordsLedSlot(
            BlockProducer.OutcomeReason.EMPTY_CHAIN_PAST_HORIZON, null),
        "unknown-eligibility past-horizon skips stay in the denominator");
    assertTrue(
        ForgeAdoptionLedger.recordsLedSlot(
            BlockProducer.OutcomeReason.EMPTY_CHAIN_PAST_HORIZON, Boolean.TRUE),
        "scheduled-leader past-horizon skips stay in the denominator");
  }

  @Test
  void holeStillVetoesFutureEpochsInsideHorizon() {
    // NEGATIVE: a recorded hole means the true η may differ from the seed, so the fix stays
    // closed — a corrupt adopted block (undecodable body, recognised era word) records a hole even
    // though nothing folded, and future epochs stay vetoed exactly as today, even inside the
    // horizon.
    FromGenesisEpochNonce e = engine();
    e.applyBlock(
        new LedgerPoint(10, new byte[32]),
        new byte[] {(byte) 0x82, 0x07, (byte) 0xf6}); // recognised arm, undecodable ⇒ hole
    assertTrue(e.unfoldedBlocks() > 0, "the corrupt block is recorded as a hole");
    assertFalse(e.isEmptyChain(), "a hole leaves the empty-chain state");
    assertNull(e.forEpoch(1), "a hole vetoes epoch 1 even inside the horizon");
    AtomicReference<byte[]> seenNonce = new AtomicReference<>(null);
    BlockProducer p =
        producerAt(150, EpochSchedule.fromGenesis(EPOCH_LENGTH), e, seenNonce);
    assertTrue(p.produce(Clock.systemUTC()).isEmpty(), "slot 150 must not forge with a hole open");
    assertEquals(
        BlockProducer.OutcomeReason.NO_ETA,
        p.lastOutcomeReason(),
        "a hole still reads as a bare NO_ETA, not the past-horizon reason");
  }

  @Test
  void nextEpochNonceStaysGatedOnAnEmptyChain() {
    // NEGATIVE: the emitter's next-epoch gate (CON2-1) is untouched — nothing froze, so the
    // projected η stays null and no provisional schedule is latched.
    FromGenesisEpochNonce e = engine();
    assertNull(e.nextEpochNonce(), "no candidate froze on an empty chain ⇒ no projected η");
  }

  @Test
  void nonEmptyChainKeepsTodayBehaviour() {
    // A folded block disables the empty-chain state: epoch 1 stays unreached (null, NO_ETA) and
    // past-horizon slots refuse as plain unreached epochs — the horizon gate never fires.
    FromGenesisEpochNonce e = engine();
    e.applyBlock(new LedgerPoint(10, filled(0x99)), dijkstraBlock(10, null, vrf64(0x01)));
    assertFalse(e.isEmptyChain(), "one folded block leaves the empty-chain state");
    assertNull(e.forEpoch(1), "with a folded block, epoch 1 is unreached ⇒ null (unchanged)");
    AtomicReference<byte[]> seenNonce = new AtomicReference<>(null);
    BlockProducer p =
        producerAt(150, EpochSchedule.fromGenesis(EPOCH_LENGTH), e, seenNonce);
    assertTrue(p.produce(Clock.systemUTC()).isEmpty(), "slot 150 must not forge");
    assertEquals(
        BlockProducer.OutcomeReason.NO_ETA,
        p.lastOutcomeReason(),
        "a non-empty chain past the fold reads NO_ETA, not the past-horizon reason");
  }

  @Test
  void fullUnwindToGenesisReopensEta0AndGate() {
    // The gate is the pristine fold STATE, not a block count: folding a block and rolling the
    // reorg all the way back to genesis restores the η₀ seed and re-arms the horizon gate —
    // inside-horizon slots forge with η₀ again, past-horizon slots refuse distinctly.
    FromGenesisEpochNonce e = engine();
    e.applyBlock(new LedgerPoint(10, filled(0x99)), dijkstraBlock(10, null, vrf64(0x01)));
    assertEquals(0, e.unfoldedBlocks(), "the block folded, not a hole");
    assertNull(e.forEpoch(1), "with a folded block, epoch 1 is unreached ⇒ null (unchanged)");
    e.rollbackTo(LedgerPoint.ORIGIN); // unwind everything: back to the η₀ seed
    assertEquals(0, e.currentEpoch(), "a full unwind restores the genesis epoch");
    assertTrue(e.isEmptyChain(), "a full unwind restores the empty-chain state");
    assertArrayEquals(ETA0, e.forEpoch(0), "epoch 0 is η₀ again");
    assertArrayEquals(ETA0, e.forEpoch(1), "pristine again ⇒ η₀ for the late-armed epoch");
    AtomicReference<byte[]> seenNonce = new AtomicReference<>(null);
    BlockProducer inside =
        producerAt(5, EpochSchedule.fromGenesis(EPOCH_LENGTH), e, seenNonce);
    assertTrue(
        inside.produce(Clock.systemUTC()).isPresent(), "slot 5 forges again after the unwind");
    BlockProducer past =
        producerAt(150, EpochSchedule.fromGenesis(EPOCH_LENGTH), e, new AtomicReference<>(null));
    assertTrue(past.produce(Clock.systemUTC()).isEmpty(), "slot 150 still refuses");
    assertEquals(
        BlockProducer.OutcomeReason.EMPTY_CHAIN_PAST_HORIZON, past.lastOutcomeReason());
  }

  /** A 64-byte VRF output (OutputVRF is exactly 64 bytes from decoder version 12). */
  private static byte[] vrf64(int b) {
    byte[] a = new byte[64];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  /** A Dijkstra (arm-8) ranking block with a 10-field Praos header carrying the given fields. */
  private static byte[] dijkstraBlock(long slot, byte[] prevHashOrNull, byte[] vrfOutput) {
    CborWriter hb =
        new CborWriter()
            .writeArrayHeader(2) // header = [header_body, body_signature]
            .writeArrayHeader(10) // header_body: the 10 Praos fields
            .writeUInt(0) // 0 block_number
            .writeUInt(slot); // 1 slot
    if (prevHashOrNull == null) {
      hb.writeNull(); // 2 prev_hash (genesis successor)
    } else {
      hb.writeBytes(prevHashOrNull); // 2 prev_hash
    }
    hb.writeBytes(fill(32, 0xC0)) // 3 issuer_vkey
        .writeBytes(fill(32, 0x22)) // 4 vrf_vkey
        .writeArrayHeader(2)
        .writeBytes(vrfOutput) // 5 vrf_cert = [output(64), proof(80)]
        .writeBytes(fill(80, 0x44))
        .writeUInt(0) // 6 block_body_size
        .writeBytes(fill(32, 0x00)) // 7 block_body_hash
        .writeArrayHeader(4)
        .writeBytes(fill(32, 0x55)) // 8 operational_cert = [hot, seq, period, sigma]
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(fill(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0); // 9 protocol_version = [major, minor]
    byte[] header = hb.writeBytes(fill(448, 0x77)).toByteArray(); // body_signature (kes)
    byte[] emptyArr = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // Dijkstra cardanoBlock union arm
        .writeArrayHeader(7) // header + six body segments
        .writeEncoded(header)
        .writeEncoded(emptyArr) // 0 transaction_bodies
        .writeEncoded(emptyArr) // 1 transaction_witness_sets
        .writeEncoded(emptyMap) // 2 auxiliary_data_set
        .writeEncoded(emptyArr) // 3 invalid_transactions
        .writeNull() // 4 leios_cert
        .writeNull() // 5 peras_cert
        .toByteArray();
  }

  /**
   * A late-armed producer over a fixed wall-clock slot, forging with the from-genesis override.
   * The stub forge records the η it is handed and reports a forge, so the test proves the slot
   * reaches the forge with η₀ (the forged block's VRF is then computed over the network's η, as
   * the {@code GenesisLeadershipForgeIT} leadership math covers).
   */
  private static BlockProducer producerAt(
      long slot, EpochSchedule epochs, FromGenesisEpochNonce eta, AtomicReference<byte[]> seenNonce) {
    BlockProducer.ForgeFn recordingForge =
        (wallClock, epochNonce, sigma, f) -> {
          seenNonce.set(epochNonce); // the forge was reached: capture the η it VRFs over
          byte[] hash = new byte[32];
          java.util.Arrays.fill(hash, (byte) slot);
          return Optional.of(
              new ForgeLoop.Forged(
                  0L, slot, hash, hash, hash, hash, new byte[64], new byte[0], 0L, 0));
        };
    PraosNonces seedNonces =
        new PraosNonces(Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL);
    return new BlockProducer(
        recordingForge,
        wallClock -> slot, // fixed slot source: the producer arms late
        epochs,
        WINDOW,
        Ratio.fromDouble(F),
        seedNonces,
        /* seedEpoch */ 0L,
        /* sigmaForEpoch */ epoch -> Ratio.of(1, 1), // sole producer holds all stake
        eta.followSource());
  }
}
