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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2s;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link CtxMessageBuilder} — the {@code bn} beacon formula (draft §3.2, review table "✓") and the
 * {@link ProtocolMessage} it builds via {@link TxRangeRootStore#rootWithTail} + {@link
 * VolatileTxTail#tail}.
 */
final class CtxMessageBuilderTest {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);

  /**
   * A {@link SignerAggregatorClient} test double exposing only what {@link CtxMessageBuilder} uses.
   */
  private static final class FakeAggregator implements SignerAggregatorClient {
    private ProtocolConfiguration.SigningConfig ctxConfig;
    int protocolConfigurationCalls;

    void setCtxConfig(long securityParameter, long step) {
      this.ctxConfig = new ProtocolConfiguration.SigningConfig(securityParameter, step);
    }

    @Override
    public Optional<ProtocolConfiguration> protocolConfiguration(long epoch) {
      protocolConfigurationCalls++;
      if (ctxConfig == null) {
        return Optional.empty();
      }
      return Optional.of(
          new ProtocolConfiguration(
              new ProtocolParams(0, 0, 0),
              Optional.of(ctxConfig),
              Optional.empty(),
              List.of("CardanoTransactions")));
    }

    @Override
    public EpochSettings epochSettings() {
      throw new UnsupportedOperationException();
    }

    @Override
    public AggregatorFeatures features() {
      throw new UnsupportedOperationException();
    }

    @Override
    public void registerSigner(String jsonBody) {
      throw new UnsupportedOperationException();
    }

    @Override
    public SignatureOutcome registerSignatures(String jsonBody) {
      throw new UnsupportedOperationException();
    }

    @Override
    public RegistrationRound registeredSigners(long epoch) {
      throw new UnsupportedOperationException();
    }
  }

  private static ChainDb newEmptyChainDb(Path dir) throws IOException {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2000);
  }

  @Test
  void kindIsCardanoTransactions(@TempDir Path dir) throws IOException {
    ChainDb chainDb = newEmptyChainDb(dir);
    try {
      CtxMessageBuilder builder =
          new CtxMessageBuilder(chainDb, TxRangeRootStore.unavailable(), new FakeAggregator());
      assertEquals(SignedEntityKind.CARDANO_TRANSACTIONS, builder.kind());
    } finally {
      chainDb.close();
    }
  }

  @Test
  void beaconForIsEmptyWithoutAVolatileTip(@TempDir Path dir) throws IOException {
    ChainDb chainDb = newEmptyChainDb(dir);
    try {
      FakeAggregator aggregator = new FakeAggregator();
      aggregator.setCtxConfig(100, 30);
      CtxMessageBuilder builder =
          new CtxMessageBuilder(chainDb, TxRangeRootStore.unavailable(), aggregator);
      assertTrue(builder.beaconFor(TimePoint.withoutTip(659, 9233)).isEmpty());
    } finally {
      chainDb.close();
    }
  }

  @Test
  void beaconForIsEmptyWithoutProtocolConfiguration(@TempDir Path dir) throws IOException {
    ChainDb chainDb = newEmptyChainDb(dir);
    try {
      CtxMessageBuilder builder =
          new CtxMessageBuilder(chainDb, TxRangeRootStore.unavailable(), new FakeAggregator());
      TimePoint tp = new TimePoint(659, 9233, Optional.of(14022629L));
      assertTrue(builder.beaconFor(tp).isEmpty());
    } finally {
      chainDb.close();
    }
  }

  @Test
  void beaconForAppliesTheUpstreamBnFormula(@TempDir Path dir) throws IOException {
    ChainDb chainDb = newEmptyChainDb(dir);
    try {
      FakeAggregator aggregator = new FakeAggregator();
      aggregator.setCtxConfig(100, 30); // mainnet {658,659,660}: step'=30, sp=100
      CtxMessageBuilder builder =
          new CtxMessageBuilder(chainDb, TxRangeRootStore.unavailable(), aggregator);
      TimePoint tp = new TimePoint(659, 9233, Optional.of(14022629L));

      Optional<Beacon> beacon = builder.beaconFor(tp);

      assertTrue(beacon.isPresent());
      Beacon.CardanoTransactions ctx = (Beacon.CardanoTransactions) beacon.get();
      assertEquals(659, ctx.epoch());
      // step=30 is already BLOCK_RANGE_LENGTH-aligned, so step'=30 unchanged; bn = floor((tip -
      // sp) / step') * step' - 1 = floor((14022629 - 100) / 30) * 30 - 1. Literal, not
      // recomputed with production's own formula (REVIEW round 3) -- independently verified by
      // hand: 14022629-100=14022529, /30 floors to 467417, *30=14022510, -1=14022509.
      assertEquals(14022509L, ctx.blockNumber());
      assertEquals(1, aggregator.protocolConfigurationCalls, "fetched protocol-configuration once");
    } finally {
      chainDb.close();
    }
  }

  /**
   * REVIEW round 3 (low): the test above uses step=30, already a multiple of {@link
   * TxRangeRootStore#BLOCK_RANGE_LENGTH} (15), so it never exercises the {@code step'} rounding
   * ({@code floor(step/15)*15}, then {@code max} with 15; pinned source: {@code
   * mithril-common/src/entities/signed_entity_config.rs:149-157 @ 3f6cb73f}). This case uses a
   * non-multiple step (40), which rounds down to step'=30 -- the same step' as the test above, so
   * the same {@code bn} (14022509).
   */
  @Test
  void beaconForRoundsANonMultipleStepDownToTheBlockRangeGrid(@TempDir Path dir)
      throws IOException {
    ChainDb chainDb = newEmptyChainDb(dir);
    try {
      FakeAggregator aggregator = new FakeAggregator();
      aggregator.setCtxConfig(100, 40); // step'=floor(40/15)*15=30, same grid as step=30 above
      CtxMessageBuilder builder =
          new CtxMessageBuilder(chainDb, TxRangeRootStore.unavailable(), aggregator);
      TimePoint tp = new TimePoint(659, 9233, Optional.of(14022629L));

      Optional<Beacon> beacon = builder.beaconFor(tp);

      assertTrue(beacon.isPresent());
      assertEquals(14022509L, ((Beacon.CardanoTransactions) beacon.get()).blockNumber());
    } finally {
      chainDb.close();
    }
  }

  /**
   * REVIEW round 3 (low): a step below {@link TxRangeRootStore#BLOCK_RANGE_LENGTH} (15) must floor
   * to the 15-block minimum, not to 0 -- the {@code max(..., BLOCK_RANGE_LENGTH)} half of the
   * formula.
   */
  @Test
  void beaconForFloorsATooSmallStepUpToTheBlockRangeMinimum(@TempDir Path dir) throws IOException {
    ChainDb chainDb = newEmptyChainDb(dir);
    try {
      FakeAggregator aggregator = new FakeAggregator();
      aggregator.setCtxConfig(100, 7); // step'=max(floor(7/15)*15, 15)=max(0,15)=15
      CtxMessageBuilder builder =
          new CtxMessageBuilder(chainDb, TxRangeRootStore.unavailable(), aggregator);
      TimePoint tp = new TimePoint(659, 9233, Optional.of(14022629L));

      Optional<Beacon> beacon = builder.beaconFor(tp);

      assertTrue(beacon.isPresent());
      // bn = floor((14022629 - 100) / 15) * 15 - 1 = floor(14022529/15)*15-1 = 934835*15-1
      assertEquals(14022524L, ((Beacon.CardanoTransactions) beacon.get()).blockNumber());
    } finally {
      chainDb.close();
    }
  }

  @Test
  void beaconForCachesTheSigningConfigWithinAnEpoch(@TempDir Path dir) throws IOException {
    ChainDb chainDb = newEmptyChainDb(dir);
    try {
      FakeAggregator aggregator = new FakeAggregator();
      aggregator.setCtxConfig(100, 30);
      CtxMessageBuilder builder =
          new CtxMessageBuilder(chainDb, TxRangeRootStore.unavailable(), aggregator);
      TimePoint tp1 = new TimePoint(659, 9233, Optional.of(14022629L));
      TimePoint tp2 = new TimePoint(659, 9233, Optional.of(14022659L));

      builder.beaconFor(tp1);
      builder.beaconFor(tp2);

      assertEquals(1, aggregator.protocolConfigurationCalls, "H3: cached per epoch, not refetched");
    } finally {
      chainDb.close();
    }
  }

  @Test
  void beaconForIsEmptyBeforeTheChainReachesTheSecurityParameter(@TempDir Path dir)
      throws IOException {
    ChainDb chainDb = newEmptyChainDb(dir);
    try {
      FakeAggregator aggregator = new FakeAggregator();
      aggregator.setCtxConfig(100, 30);
      CtxMessageBuilder builder =
          new CtxMessageBuilder(chainDb, TxRangeRootStore.unavailable(), aggregator);
      TimePoint tp = new TimePoint(659, 0, Optional.of(50L)); // tip < security_parameter
      assertTrue(builder.beaconFor(tp).isEmpty());
    } finally {
      chainDb.close();
    }
  }

  @Test
  void entityPartsRejectsANonCtxBeacon(@TempDir Path dir) throws IOException {
    ChainDb chainDb = newEmptyChainDb(dir);
    try {
      CtxMessageBuilder builder =
          new CtxMessageBuilder(chainDb, TxRangeRootStore.unavailable(), new FakeAggregator());
      assertThrows(
          IllegalArgumentException.class,
          () -> builder.entityParts(new Beacon.CardanoStakeDistribution(658)));
    } finally {
      chainDb.close();
    }
  }

  // ---- entityParts over a real ChainDb + TxRangeRootStoreFile ------------------------------

  private static byte[] minimalTxBody(int marker) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(marker)
        .toByteArray();
  }

  private static byte[] conwayBlockRaw(
      long blockNo, long slot, byte[] prevHash, int vrfByte, byte[] txBody) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(SyntheticConwayChain.header(blockNo, slot, prevHash, vrfByte, ISSUER, 0))
        .writeArrayHeader(1)
        .writeEncoded(txBody)
        .writeArrayHeader(1)
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static ChainDb.Block toChainDbBlock(byte[] rawBlock) {
    BlockHeader header = BlockView.decode(rawBlock).header();
    byte[] storedHeader =
        SyntheticConwayChain.ns8Header(
            header.blockNo(),
            header.slot(),
            header.prevHash(),
            (int) header.vrfOutput()[0],
            ISSUER,
            header.opcertCounter());
    return new ChainDb.Block(
        header.blockNo(),
        header.slot(),
        header.headerHash(),
        header.prevHash(),
        storedHeader,
        rawBlock);
  }

  @Test
  void entityPartsBuildsTheMerkleRootAndBlockNumberParts(@TempDir Path dir) throws IOException {
    ChainDb chainDb = newEmptyChainDb(dir);
    try {
      byte[] prevHash = new byte[0];
      List<byte[]> txBodies = new ArrayList<>();
      for (int i = 0; i < 16; i++) { // blocks 0..15, one full range [0,15)
        byte[] body = minimalTxBody(2000 + i);
        txBodies.add(body);
        ChainDb.Block block = toChainDbBlock(conwayBlockRaw(i, 100L + i, prevHash, i + 1, body));
        assertTrue(chainDb.addBlock(block));
        prevHash = block.hash();
      }

      TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir.resolve("mithril"), 764824073);
      try {
        CtxMessageBuilder builder = new CtxMessageBuilder(chainDb, store, new FakeAggregator());
        Beacon.CardanoTransactions beacon = new Beacon.CardanoTransactions(1, 14);

        ProtocolMessage parts = builder.entityParts(beacon);

        assertEquals(Optional.of("14"), parts.part(ProtocolMessage.PartKey.LATEST_BLOCK_NUMBER));
        assertTrue(
            parts.part(ProtocolMessage.PartKey.CARDANO_TRANSACTIONS_MERKLE_ROOT).isPresent());
        // No seed parts: EntityMessageBuilder's contract is entity-only parts (merged by the loop).
        assertFalse(parts.part(ProtocolMessage.PartKey.CURRENT_EPOCH).isPresent());

        // Cross-check against an independent fold over the same 15 tx hashes.
        HexFormat hex = HexFormat.of();
        record Keyed(long blockNo, String h) {}
        List<Keyed> keyed = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
          byte[] txId = ConwayTx.txId(txBodies.get(i));
          keyed.add(new Keyed(i, hex.formatHex(txId)));
        }
        keyed.sort(Comparator.comparingLong(Keyed::blockNo).thenComparing(Keyed::h));
        List<byte[]> leaves = new ArrayList<>();
        for (Keyed k : keyed) {
          leaves.add(k.h().getBytes(StandardCharsets.US_ASCII));
        }
        byte[] subRoot = MithrilMmr.computeRoot(leaves);
        byte[] expectedMapLeaf =
            Blake2s.hash256("0-15".getBytes(StandardCharsets.US_ASCII), subRoot);
        assertEquals(
            hex.formatHex(expectedMapLeaf),
            parts.part(ProtocolMessage.PartKey.CARDANO_TRANSACTIONS_MERKLE_ROOT).orElseThrow());
      } finally {
        store.close();
      }
    } finally {
      chainDb.close();
    }
  }

  // ---- a beacon below the live settled frontier uses rebuildPeaksAt (round-2 findings, Medium) --

  @Test
  void entityPartsForABeaconBelowTheSettledFrontierUsesThePrefixNotTheLivePeaks(@TempDir Path dir)
      throws IOException {
    ChainDb chainDb = newEmptyChainDb(dir);
    try {
      byte[] prevHash = new byte[0];
      List<byte[]> txBodies = new ArrayList<>();
      for (int i = 0; i < 45; i++) { // blocks 0..44, THREE full ranges: [0,15) [15,30) [30,45)
        byte[] body = minimalTxBody(3000 + i);
        txBodies.add(body);
        ChainDb.Block block = toChainDbBlock(conwayBlockRaw(i, 100L + i, prevHash, i + 1, body));
        assertTrue(chainDb.addBlock(block));
        prevHash = block.hash();
      }

      TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir.resolve("mithril"), 764824073);
      try {
        // Settle all three ranges into the store (as the in-node appender eventually would),
        // advancing settledEnd to 45 -- STRICTLY past the OLD beacon this test asks for below.
        for (TxRangeRootStore.RangeRoot r : VolatileTxTail.tail(chainDb, 0, 44)) {
          store.append(r.start(), r.root());
        }
        assertEquals(45L, store.settledEnd());

        CtxMessageBuilder builder = new CtxMessageBuilder(chainDb, store, new FakeAggregator());
        // An OLD beacon: bn=14 (the end of range [0,15) only), replayed well after the store moved
        // on to settledEnd=45 -- exactly the shadow comparator's own use case (REPLAY M5).
        Beacon.CardanoTransactions oldBeacon = new Beacon.CardanoTransactions(1, 14);

        ProtocolMessage parts = builder.entityParts(oldBeacon);
        String actualRootHex =
            parts.part(ProtocolMessage.PartKey.CARDANO_TRANSACTIONS_MERKLE_ROOT).orElseThrow();

        // Expected: the root over range [0,15) ALONE (one leaf -> MithrilMmr.bag of one peak
        // returns it unmerged -- the map leaf itself).
        HexFormat hex = HexFormat.of();
        record Keyed(long blockNo, String h) {}
        List<Keyed> keyed = new ArrayList<>();
        for (int i = 0; i < 15; i++) {
          keyed.add(new Keyed(i, hex.formatHex(ConwayTx.txId(txBodies.get(i)))));
        }
        keyed.sort(Comparator.comparingLong(Keyed::blockNo).thenComparing(Keyed::h));
        List<byte[]> leaves = new ArrayList<>();
        for (Keyed k : keyed) {
          leaves.add(k.h().getBytes(StandardCharsets.US_ASCII));
        }
        byte[] subRoot = MithrilMmr.computeRoot(leaves);
        byte[] expectedMapLeaf =
            Blake2s.hash256("0-15".getBytes(StandardCharsets.US_ASCII), subRoot);

        assertEquals(hex.formatHex(expectedMapLeaf), actualRootHex);
        // Non-vacuous: the WRONG answer (bagging today's three live peaks, what rootWithTail(empty)
        // would give) must differ from the correct single-range answer.
        assertFalse(hex.formatHex(store.rootWithTail(List.of())).equals(actualRootHex));
      } finally {
        store.close();
      }
    } finally {
      chainDb.close();
    }
  }

  @Test
  void entityPartsAtExactlyTheSettledFrontierBoundaryUsesTheTailPath(@TempDir Path dir)
      throws IOException {
    // bn+1 == settledEnd() exactly: the tail path (VolatileTxTail.tail returns an empty tail, and
    // the store's CURRENT peaks are exactly the ranges up to bn in this one exact case) must give
    // the same answer as the rebuildPeaksAt path would -- both are exercised, neither throws.
    ChainDb chainDb = newEmptyChainDb(dir);
    try {
      byte[] prevHash = new byte[0];
      for (int i = 0; i < 15; i++) {
        byte[] body = minimalTxBody(4000 + i);
        ChainDb.Block block = toChainDbBlock(conwayBlockRaw(i, 100L + i, prevHash, i + 1, body));
        assertTrue(chainDb.addBlock(block));
        prevHash = block.hash();
      }
      TxRangeRootStoreFile store = TxRangeRootStoreFile.open(dir.resolve("mithril"), 764824073);
      try {
        for (TxRangeRootStore.RangeRoot r : VolatileTxTail.tail(chainDb, 0, 14)) {
          store.append(r.start(), r.root());
        }
        assertEquals(15L, store.settledEnd());
        CtxMessageBuilder builder = new CtxMessageBuilder(chainDb, store, new FakeAggregator());

        ProtocolMessage parts = builder.entityParts(new Beacon.CardanoTransactions(1, 14));

        assertEquals(
            HexFormat.of().formatHex(store.rootWithTail(List.of())),
            parts.part(ProtocolMessage.PartKey.CARDANO_TRANSACTIONS_MERKLE_ROOT).orElseThrow());
      } finally {
        store.close();
      }
    } finally {
      chainDb.close();
    }
  }

  // ---- rootFor's optimistic retry (supervisor review: the prior TOCTOU 'fix' was incomplete) --

  /**
   * A {@link TxRangeRootStore} wrapper that lands one or more real {@code append()} calls on the
   * SAME underlying store the first time {@link #rootWithTail} is called — reproduces the two
   * residual TOCTOU gaps the supervisor review found in the earlier "retry once on {@link
   * IllegalArgumentException}" fix: neither case ever throws from {@code rootWithTail} itself when
   * the tail it is finally called with happens to be empty, so that exception-only retry never
   * noticed either one.
   */
  private static final class RacingStore implements TxRangeRootStore {
    private final TxRangeRootStoreFile delegate;
    private List<TxRangeRootStore.RangeRoot> pendingInjection = List.of();

    RacingStore(TxRangeRootStoreFile delegate) {
      this.delegate = delegate;
    }

    /**
     * Append every one of {@code toAppend} to the real delegate the next time rootWithTail runs.
     */
    void injectBeforeNextRootWithTail(List<TxRangeRootStore.RangeRoot> toAppend) {
      this.pendingInjection = toAppend;
    }

    @Override
    public void append(long start, byte[] root) throws IOException {
      delegate.append(start, root);
    }

    @Override
    public void appendEmpty(long windowStart) throws IOException {
      delegate.appendEmpty(windowStart);
    }

    @Override
    public List<Peak> peaks() {
      return delegate.peaks();
    }

    @Override
    public long settledEnd() {
      return delegate.settledEnd();
    }

    @Override
    public byte[] rootWithTail(List<RangeRoot> tail) {
      if (!pendingInjection.isEmpty()) {
        List<TxRangeRootStore.RangeRoot> toAppend = pendingInjection;
        pendingInjection = List.of();
        for (TxRangeRootStore.RangeRoot r : toAppend) {
          try {
            delegate.append(r.start(), r.root());
          } catch (IOException e) {
            throw new java.io.UncheckedIOException(e);
          }
        }
      }
      return delegate.rootWithTail(tail);
    }

    @Override
    public List<Peak> rebuildPeaksAt(long prefixEnd) {
      return delegate.rebuildPeaksAt(prefixEnd);
    }
  }

  @Test
  void entityPartsSurvivesAConcurrentAppendBetweenSettledEndAndAnEmptyTailBag(@TempDir Path dir)
      throws IOException {
    // Case A (supervisor review): bn+1 == settledEnd() takes the tail path with an EMPTY tail. If
    // a concurrent append lands between reading settledEnd() and bagging that empty tail,
    // rootWithTail never throws (an empty tail has nothing of its own to validate) -- the OLD
    // "retry only on exception" fix never noticed, and silently bagged the now-too-far-advanced
    // peaks. The fix must detect this via a SECOND settledEnd() read after computing the root and
    // recompute the whole decision.
    ChainDb chainDb = newEmptyChainDb(dir);
    try {
      byte[] prevHash = new byte[0];
      for (int i = 0; i < 15; i++) { // one full range [0,15)
        byte[] body = minimalTxBody(6000 + i);
        ChainDb.Block block = toChainDbBlock(conwayBlockRaw(i, 100L + i, prevHash, i + 1, body));
        assertTrue(chainDb.addBlock(block));
        prevHash = block.hash();
      }
      TxRangeRootStore.RangeRoot range0 = VolatileTxTail.tail(chainDb, 0, 14).get(0);

      // Independent reference: a store holding ONLY range0 -- the correct narrow answer.
      byte[] expectedNarrowRoot;
      try (TxRangeRootStoreFile reference =
          TxRangeRootStoreFile.open(dir.resolve("reference"), 764824073)) {
        reference.append(range0.start(), range0.root());
        expectedNarrowRoot = reference.rootWithTail(List.of());
      }

      TxRangeRootStoreFile delegate = TxRangeRootStoreFile.open(dir.resolve("mithril"), 764824073);
      try {
        delegate.append(range0.start(), range0.root());
        assertEquals(15L, delegate.settledEnd());

        RacingStore racing = new RacingStore(delegate);
        // Simulate range [15,30) settling concurrently, between entityParts' first settledEnd()
        // read and the empty-tail rootWithTail() call the boundary beacon (bn=14) takes.
        racing.injectBeforeNextRootWithTail(List.of(new TxRangeRootStore.RangeRoot(15, hash(9))));

        CtxMessageBuilder builder = new CtxMessageBuilder(chainDb, racing, new FakeAggregator());
        ProtocolMessage parts = builder.entityParts(new Beacon.CardanoTransactions(1, 14));
        String actualRootHex =
            parts.part(ProtocolMessage.PartKey.CARDANO_TRANSACTIONS_MERKLE_ROOT).orElseThrow();

        assertEquals(HexFormat.of().formatHex(expectedNarrowRoot), actualRootHex);
        // Non-vacuous: the race really landed (settledEnd moved past range0 + the injected range).
        assertEquals(30L, delegate.settledEnd());
        assertFalse(
            HexFormat.of().formatHex(delegate.rootWithTail(List.of())).equals(actualRootHex));
      } finally {
        delegate.close();
      }
    } finally {
      chainDb.close();
    }
  }

  private static byte[] hash(int fill) {
    byte[] h = new byte[TxRangeRootStore.HASH_SIZE];
    java.util.Arrays.fill(h, (byte) fill);
    return h;
  }

  @Test
  void entityPartsRetriesTheWholeDecisionNotJustTheTailWhenTheRaceRepeats(@TempDir Path dir)
      throws IOException {
    // Case B (supervisor review): entityParts' FIRST settledEnd() read is 0 (nothing settled), so
    // it builds a 2-element tail for ranges [0,15) and [15,30) (bn=29, so lastRangeStart=15). If,
    // before rootWithTail(tail) actually runs, a concurrent appender settles ALL THREE ranges
    // [0,15) [15,30) [30,45) at once (freshSettled=45, strictly > bn+1=30), rootWithTail(tail)
    // throws (the tail's own start now lies below the new settledEnd()) -- but the OLD fix's
    // single retry re-fetched the tail against freshSettled=45 and got an EMPTY tail (the store
    // "already covers" bn), then bagged the store's CURRENT (too-far-advanced, 3-range) peaks with
    // no error: the same silent-wrong-root bug as Case A, just reached via the exception branch.
    // The fix must recognise bn+1 < freshSettled and use rebuildPeaksAt, never retry the tail path.
    ChainDb chainDb = newEmptyChainDb(dir);
    try {
      byte[] prevHash = new byte[0];
      for (int i = 0; i < 45; i++) { // THREE full ranges [0,15) [15,30) [30,45)
        byte[] body = minimalTxBody(7000 + i);
        ChainDb.Block block = toChainDbBlock(conwayBlockRaw(i, 100L + i, prevHash, i + 1, body));
        assertTrue(chainDb.addBlock(block));
        prevHash = block.hash();
      }
      List<TxRangeRootStore.RangeRoot> allThree = VolatileTxTail.tail(chainDb, 0, 44);
      assertEquals(3, allThree.size());

      byte[] expectedNarrowRoot;
      try (TxRangeRootStoreFile reference =
          TxRangeRootStoreFile.open(dir.resolve("reference"), 764824073)) {
        reference.append(allThree.get(0).start(), allThree.get(0).root());
        reference.append(allThree.get(1).start(), allThree.get(1).root());
        expectedNarrowRoot = reference.rootWithTail(List.of());
      }

      TxRangeRootStoreFile delegate = TxRangeRootStoreFile.open(dir.resolve("mithril"), 764824073);
      try {
        RacingStore racing = new RacingStore(delegate);
        racing.injectBeforeNextRootWithTail(allThree); // all 3 land before rootWithTail runs

        CtxMessageBuilder builder = new CtxMessageBuilder(chainDb, racing, new FakeAggregator());
        ProtocolMessage parts = builder.entityParts(new Beacon.CardanoTransactions(1, 29));
        String actualRootHex =
            parts.part(ProtocolMessage.PartKey.CARDANO_TRANSACTIONS_MERKLE_ROOT).orElseThrow();

        assertEquals(HexFormat.of().formatHex(expectedNarrowRoot), actualRootHex);
        assertEquals(45L, delegate.settledEnd());
        assertFalse(
            HexFormat.of().formatHex(delegate.rootWithTail(List.of())).equals(actualRootHex));
      } finally {
        delegate.close();
      }
    } finally {
      chainDb.close();
    }
  }
}
