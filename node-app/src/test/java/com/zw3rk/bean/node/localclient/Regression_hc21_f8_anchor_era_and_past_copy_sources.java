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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoView;
import com.zw3rk.bean.ledger.conway.ConwayProtocolParams;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler.AcquireOutcome;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * HC21 F8 (HARDEN review 2026-11-21), two edges of a past-point session's sources:
 *
 * <ul>
 *   <li><b>F8.5, the era at a boundary.</b> A window point whose header the chain store does not
 *       hold (the snapshot's own block on a boot without it) took the era of the nearest newer
 *       window block. At an era boundary that is the next era. It now takes the era of the protocol
 *       version in force at the point (its epoch's parameters), and falls back to the newer block
 *       only without them.
 *   <li><b>F8.7, the header envelope.</b> {@link ChainNodeQueryState#atPoint} handed the past copy
 *       the live enacted-major and max-header-size sources (the tip's values). No query reads them,
 *       but a past copy must not carry the tip's: it binds neither.
 * </ul>
 */
final class Regression_hc21_f8_anchor_era_and_past_copy_sources {

  private static final int K = 4;

  /**
   * (−) The anchor (slot 9, the snapshot's block, no header on disk) is in the last Babbage epoch;
   * every window block after it is Conway. ImmutableTip's session is Babbage.
   */
  @Test
  void anAnchorWithoutAHeaderTakesTheEraOfItsOwnProtocolVersion() {
    List<LedgerPoint> chain = new ArrayList<>();
    LedgerStateTracker tracker =
        new LedgerStateTracker(new LedgerState(), EpochSchedule.forNetwork("preview"), 0, 0, 0, 16);
    tracker.ledgerState().seedJournalAnchor(point(9));
    ChainReader reader = reader(chain);
    SnapshotNodeQueryState live = new SnapshotNodeQueryState(pparams(8), null, reader, true);
    live.enact(pparams(8)); // the snapshot's served array: Babbage, major 8
    live.bindPulserProposals(e -> Optional.empty(), slot -> slot < 20 ? 0 : 1);
    live.enactInEpoch(1, pparams(9)); // the hard fork into Conway, entering epoch 1 at slot 20
    for (long slot = 20; slot < 20 + K; slot++) {
      tracker.applyBlock(point(slot), conwayBlock());
      chain.add(point(slot));
    }
    PastPointResolver resolver =
        new PastPointResolver(
            tracker,
            null,
            p -> Optional.of(new PastPointResolver.PinnedUtxo(emptyUtxo(), () -> {})),
            live,
            reader,
            p -> OptionalLong.of(p.slot()),
            p -> p.slot() >= 20 ? Optional.of(Era.CONWAY) : Optional.empty(),
            PastPointResolver.AdoptionOrdering.NONE,
            K,
            () -> true);

    PastPointResolver.Result immutable = resolver.acquire(null, true);
    assertEquals(AcquireOutcome.ACQUIRED, immutable.outcome());
    assertEquals(9, immutable.capture().tip().point().slotNo(), "fixture: the anchor");
    assertEquals(Era.BABBAGE, immutable.capture().era(), "the anchor's own era");
    immutable.capture().release().run();

    PastPointResolver.Result tip = resolver.acquire(null, false);
    assertEquals(Era.CONWAY, tip.capture().era(), "a block with a header keeps its header's era");
    tip.capture().release().run();
  }

  /**
   * (+) F8.5, from genesis: nothing is retained yet (no journal anchor, no block folded), so the
   * window is empty. The tip targets go the tip-only path (F4) instead of ending the connection;
   * {@code SpecificPoint []} is refused {@code PointTooOld}, where upstream acquires Origin (the
   * named divergence, DESIGN §7.9 item 7).
   */
  @Test
  void anEmptyWindowFromGenesisAnswersTheTipTargetsOnTheTipOnlyPath() {
    LedgerStateTracker tracker =
        new LedgerStateTracker(new LedgerState(), EpochSchedule.forNetwork("preview"), 0, 0, 0, 16);
    List<LedgerPoint> chain = new ArrayList<>();
    ChainReader reader = reader(chain);
    ChainNodeQueryState live = new ChainNodeQueryState(reader, null);
    LocalStateQueryDispatcher dispatcher = new LocalStateQueryDispatcher(2, live, () -> Era.CONWAY);
    dispatcher.bindPastPoints(
        new PastPointResolver(
            tracker,
            null,
            p -> Optional.of(new PastPointResolver.PinnedUtxo(emptyUtxo(), () -> {})),
            live,
            reader,
            p -> OptionalLong.of(p.slot()),
            p -> Optional.of(Era.CONWAY),
            PastPointResolver.AdoptionOrdering.NONE,
            K,
            () -> true));

    var tip = dispatcher.acquireSession(null, false);
    assertEquals(AcquireOutcome.ACQUIRED, tip.outcome(), "VolatileTip: the tip-only path");
    tip.release().run();
    assertEquals(
        AcquireOutcome.POINT_TOO_OLD,
        dispatcher
            .acquireSession(new CborWriter().writeArrayHeader(0).toByteArray(), false)
            .outcome(),
        "Origin: refused, the named divergence");
  }

  /** (−) The past copy of the snapshot-less query state binds no header-envelope source. */
  @Test
  void aPastCopyBindsNoHeaderEnvelopeSources() {
    ChainReader reader = reader(new ArrayList<>());
    ChainNodeQueryState live = new ChainNodeQueryState(reader, null);
    live.bindHeaderEnvelope(() -> 10L, () -> 1100L);
    live.bindOcertCounters(() -> java.util.Map.of("ab".repeat(28), 3L));
    live.bindPraosNonces(
        () ->
            new PraosNonces(
                Nonce.NEUTRAL,
                Nonce.NEUTRAL,
                Nonce.NEUTRAL,
                Nonce.NEUTRAL,
                Nonce.NEUTRAL));

    ChainNodeQueryState at =
        (ChainNodeQueryState)
            live.atPoint(new PointSources(reader, null, emptyUtxo(), null, null, null));

    assertNull(at.enactedProtocolMajorSource(), "no tip value at a past point");
    assertNull(at.maxBlockHeaderSizeSource(), "no tip value at a past point");
    // R7/N2: nor the live op-cert/nonce sources (the 7a tear on this path): the past copy
    // serves NeutralNonce/empty instead of the live η against a past epoch.
    assertNull(at.chainNonces(), "no live η at a past point");
    assertNull(at.ocertCountersCbor(), "no live counters at a past point");
    assertNotNull(live.enactedProtocolMajorSource(), "the live state keeps its sources");
    assertNotNull(live.maxBlockHeaderSizeSource());
    assertNotNull(live.chainNonces(), "the live state keeps its nonces");
    assertNotNull(live.ocertCountersCbor(), "the live state keeps its counters");
  }

  // ---- fixture ---------------------------------------------------------------------------------

  private static byte[] pparams(int major) {
    return Enact.applyHardFork(ConwayProtocolParams.pparams(), new ProtocolVersion(major, 0));
  }

  private static SnapshotUtxoView emptyUtxo() {
    return new SnapshotUtxoView() {
      @Override
      public byte[] byTxIn(byte[] txInSetCbor) {
        return new CborWriter().writeMapHeader(0).toByteArray();
      }

      @Override
      public byte[] byAddress(byte[] addressSetCbor) {
        return byTxIn(addressSetCbor);
      }
    };
  }

  private static ChainReader reader(List<LedgerPoint> chain) {
    return new ChainReader() {
      @Override
      public Tip tip() {
        LedgerPoint p = chain.isEmpty() ? point(9) : chain.get(chain.size() - 1);
        return new Tip(new Point(p.slot(), p.hash()), p.slot());
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    hash[0] = (byte) slot;
    hash[31] = 0x58;
    return new LedgerPoint(slot, hash);
  }

  /** {@code [7, [header, [], [], {}, []]]}: an empty Conway block. */
  private static byte[] conwayBlock() {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(1)
            .writeUInt(1)
            .writeBytes(new byte[32])
            .writeBytes(new byte[32])
            .writeBytes(new byte[32])
            .writeArrayHeader(2)
            .writeBytes(new byte[64])
            .writeBytes(new byte[80])
            .writeUInt(1)
            .writeBytes(new byte[32])
            .writeArrayHeader(4)
            .writeBytes(new byte[32])
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(new byte[64])
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeUInt(0)
            .writeBytes(new byte[448])
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }
}
