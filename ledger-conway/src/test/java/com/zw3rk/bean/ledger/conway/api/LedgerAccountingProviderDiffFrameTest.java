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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Fold L0 step S6: the {@code LocalUndo} frame is a diff (per-key priors for the lifetime maps, the
 * protocol bytes and fingerprint kept by reference), with the legacy whole-copy frame kept behind
 * the TEST-ONLY {@code useCopyFramesForEquivalenceTestOnly} switch. No behaviour change: the same
 * state after every apply and rollback.
 */
final class LedgerAccountingProviderDiffFrameTest {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;
  private static final long FIRST_SLOT = 10_000L;

  // ---------------------------------------------------------------------------
  // D: copy vs diff equivalence through apply and rollback
  // ---------------------------------------------------------------------------

  @Test
  void copyAndDiffFramesAgreeThroughApplyAndRollback() {
    int depth = 8;
    List<LedgerAccountingProvider.Block> blocks = twelveBlockSpan(0x7A);
    Span diff = Span.fold(LedgerAccountingProviderTest.rewardLedgerCheckpoint(), depth, false);
    Span copy = Span.fold(LedgerAccountingProviderTest.rewardLedgerCheckpoint(), depth, true);
    for (LedgerAccountingProvider.Block block : blocks) {
      diff.apply(block);
      copy.apply(block);
    }
    assertEquals(diff.bytes.size(), copy.bytes.size());
    for (int index = 0; index < diff.bytes.size(); index++) {
      assertArrayEquals(
          copy.bytes.get(index), diff.bytes.get(index), "per-block digest, block " + index);
    }
    assertEquals(depth, diff.stats().size(), "the journal keeps one frame per block up to k");
    assertEquals(depth, copy.stats().size(), "the journal keeps one frame per block up to k");

    // Roll back 1, k/2 and k from the tip, crossing the epoch-43 boundary on the way down.
    int last = diff.bytes.size() - 1;
    rollbackBoth(diff, copy, diff.frontiers.get(last - 1), "depth 1");
    rollbackBoth(diff, copy, diff.frontiers.get(last - depth / 2), "depth k/2 across the boundary");
    rollbackBoth(diff, copy, diff.frontiers.get(last - depth), "depth k at the floor");

    // Replaying the popped blocks reproduces the exact recorded bytes.
    for (int index = last - depth + 1; index <= last; index++) {
      diff.apply(blocks.get(index));
      copy.apply(blocks.get(index));
      assertArrayEquals(
          diff.bytes.get(index), diff.provider.checkpoint(), "diff replay, block " + index);
      assertArrayEquals(
          copy.bytes.get(index), copy.provider.checkpoint(), "copy replay, block " + index);
    }
  }

  // ---------------------------------------------------------------------------
  // +: in-epoch frames hold no lifetime entries; rawProtocol is never written in place
  // ---------------------------------------------------------------------------

  @Test
  void inEpochFramesHoldNoLifetimeEntries() {
    // Four in-epoch blocks, a boundary block, then three more in-epoch blocks.
    int depth = 8;
    Span diff = Span.fold(seedWithPools(4), depth, false);
    Span copy = Span.fold(seedWithPools(4), depth, true);
    List<LedgerAccountingProvider.Block> blocks = boundarySpan(4, 0x10);
    for (LedgerAccountingProvider.Block block : blocks) {
      diff.apply(block);
      copy.apply(block);
    }
    List<LedgerAccountingProvider.FrameStats> diffStats = diff.stats();
    List<LedgerAccountingProvider.FrameStats> copyStats = copy.stats();
    assertEquals(blocks.size(), diffStats.size());
    // The boundary block is index 4; the live lifetime maps hold 4 pools from here on.
    assertTrue(
        diffStats.get(4).lifetimeBlockEntries() > 0, "the boundary frame captures the merged keys");
    for (int index = 5; index < blocks.size(); index++) {
      assertEquals(
          0, diffStats.get(index).lifetimeBlockEntries(), "diff in-epoch frame, block " + index);
      assertEquals(
          0, diffStats.get(index).lifetimeRewardEntries(), "diff in-epoch frame, block " + index);
      assertTrue(
          copyStats.get(index).lifetimeBlockEntries() > 0, "copy in-epoch frame, block " + index);
    }
  }

  @Test
  void rawProtocolIsKeptByReferenceAndNeverWrittenInPlace() throws Exception {
    Span diff = Span.fold(seedWithPools(2), 8, false);
    Span copy = Span.fold(seedWithPools(2), 8, true);
    List<LedgerAccountingProvider.Block> blocks = inEpochSpan(3, 0x10, 42L);
    for (LedgerAccountingProvider.Block block : blocks) {
      diff.apply(block);
      copy.apply(block);
    }
    byte[] diffLiveBefore = liveRawProtocol(diff.provider);
    byte[] diffLiveClone = diffLiveBefore.clone();
    byte[] diffFrame = lastFrameRawProtocolRef(diff.provider);
    assertSame(diffLiveBefore, diffFrame, "the diff frame aliases the live protocol bytes");
    diff.apply(
        chainedBlock(blocks.size(), blocks.get(blocks.size() - 1).point(), 42L, bytes(28, 0x10)));
    assertSame(
        diffLiveBefore,
        liveRawProtocol(diff.provider),
        "in-epoch applies never reassign the protocol bytes");
    assertArrayEquals(
        diffLiveClone,
        liveRawProtocol(diff.provider),
        "in-epoch applies never mutate the protocol bytes in place");

    byte[] copyFrame = lastFrameRawProtocol(copy.provider);
    assertTrue(
        Arrays.equals(liveRawProtocol(copy.provider), copyFrame),
        "the copy frame holds the same bytes");
    assertNotSame(liveRawProtocol(copy.provider), copyFrame, "the copy frame owns its bytes");

    // The owner nit: the frame accessor still hands out an owned copy.
    Method accessor = lastFrameAccessor(diff.provider);
    byte[] first = (byte[]) accessor.invoke(lastFrame(diff.provider));
    byte[] second = (byte[]) accessor.invoke(lastFrame(diff.provider));
    assertNotSame(first, second, "the rawProtocol() accessor copies");
    assertArrayEquals(first, second);
  }

  // ---------------------------------------------------------------------------
  // -: a refused block leaves the state unchanged; below-floor rollback throws first
  // ---------------------------------------------------------------------------

  @Test
  void refusedBoundaryBlockLeavesTheStateUnchangedInBothModes() {
    Span diff = Span.fold(seedWithPools(4), 8, false);
    Span copy = Span.fold(seedWithPools(4), 8, true);
    List<LedgerAccountingProvider.Block> prefix = inEpochSpan(4, 0x10, 42L);
    for (LedgerAccountingProvider.Block block : prefix) {
      diff.apply(block);
      copy.apply(block);
    }
    byte[] diffBefore = diff.provider.checkpoint();
    byte[] copyBefore = copy.provider.checkpoint();
    assertArrayEquals(copyBefore, diffBefore);
    LedgerAccountingProvider.Frontier beforeFrontier = diff.provider.state().frontier();
    int journalBefore = diff.stats().size();

    // A boundary-crossing block (epoch 43): both transactions decode, the boundary merges
    // run, the first transaction folds, then the second one — phase-2-invalid with collateral
    // referencing a missing live output — is refused by collateralFee mid-apply, after the
    // snapshot. The catch restores the per-key and protocol priors in both frame modes.
    LedgerAccountingProvider.Block bad =
        chainedBlockWithTransactions(
            4,
            prefix.get(prefix.size() - 1).point(),
            43L,
            0x10,
            List.of(
                LedgerAccountingProviderTest.stakeRegistrationDelegationTx(
                    0x71, 0x7A, 9_000_000L, 170_000L),
                invalidTxWithMissingCollateral()));
    assertThrows(RuntimeException.class, () -> diff.apply(bad));
    assertThrows(RuntimeException.class, () -> copy.apply(bad));
    assertTrue(
        diff.provider.lastBoundaryState().isPresent(),
        "the boundary ran before the fold failed, so the restore is non-vacuous");
    assertTrue(
        copy.provider.lastBoundaryState().isPresent(),
        "the boundary ran before the fold failed, so the restore is non-vacuous");
    assertArrayEquals(diffBefore, diff.provider.checkpoint(), "diff: refusal restores the bytes");
    assertArrayEquals(copyBefore, copy.provider.checkpoint(), "copy: refusal restores the bytes");
    assertEquals(beforeFrontier, diff.provider.state().frontier());
    assertEquals(beforeFrontier, copy.provider.state().frontier());
    assertEquals(journalBefore, diff.stats().size(), "a refused block pushes no frame");

    // The refusal happened in the fold, not in validation: the same frontier accepts the
    // well-formed boundary block, which runs exactly one boundary.
    LedgerAccountingProvider.Block good =
        chainedBlock(4, prefix.get(prefix.size() - 1).point(), 43L, bytes(28, 0x10));
    assertEquals(1, diff.applyResult(good).boundaries().size());
    assertEquals(1, copy.applyResult(good).boundaries().size());
    assertArrayEquals(copy.provider.checkpoint(), diff.provider.checkpoint());
  }

  @Test
  void rollbackBelowTheFloorThrowsBeforeMutation() {
    int depth = 8;
    List<LedgerAccountingProvider.Block> blocks = twelveBlockSpan(0x7A);
    Span diff = Span.fold(LedgerAccountingProviderTest.rewardLedgerCheckpoint(), depth, false);
    for (LedgerAccountingProvider.Block block : blocks) {
      diff.apply(block);
    }
    byte[] tip = diff.provider.checkpoint();
    LedgerAccountingProvider.Frontier tipFrontier = diff.provider.state().frontier();
    // Twelve blocks at k = 8 retain frames for blocks 4..11; f(2) is below the floor.
    LedgerAccountingProvider.Frontier belowFloor = diff.frontiers.get(2);
    assertThrows(
        IllegalStateException.class,
        () -> diff.provider.rollbackTo(belowFloor),
        "below the retained window fails closed");
    assertArrayEquals(tip, diff.provider.checkpoint(), "a refused rollback mutates nothing");
    assertEquals(tipFrontier, diff.provider.state().frontier());

    LedgerAccountingProvider.Frontier future =
        LedgerAccountingProvider.Frontier.at(
            new LedgerAccountingProvider.Point(99_999L, bytes(32, 0xFF)), 99L);
    assertThrows(
        IllegalArgumentException.class,
        () -> diff.provider.rollbackTo(future),
        "a future target is not a rollback");
    assertArrayEquals(tip, diff.provider.checkpoint());
  }

  // ---------------------------------------------------------------------------
  // Span driver and fixtures
  // ---------------------------------------------------------------------------

  /** One fold: the provider, plus the per-block checkpoint bytes, frontiers and frame stats. */
  private static final class Span {
    final LedgerAccountingProvider provider;
    final List<byte[]> bytes = new ArrayList<>();
    final List<LedgerAccountingProvider.Frontier> frontiers = new ArrayList<>();
    final List<LedgerAccountingProvider.FrameStats> frames = new ArrayList<>();

    private Span(LedgerAccountingProvider provider) {
      this.provider = provider;
    }

    static Span fold(byte[] seed, int depth, boolean copy) {
      LedgerAccountingProvider provider =
          LedgerAccountingProvider.fromLedgerCheckpoint(
              new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, bytes(32, 0x11)),
              "CONWAY",
              new LedgerAccountingProvider.Configuration(MAX_SUPPLY, 20L, 432_000L, depth),
              seed,
              LedgerAccountingProviderTest.bootstrapProtocol(),
              true,
              LedgerAccountingProvider.Frontier.origin(),
              List.of(),
              0L);
      provider.useCopyFramesForEquivalenceTestOnly(copy);
      return new Span(provider);
    }

    void apply(LedgerAccountingProvider.Block block) {
      applyResult(block);
    }

    LedgerAccountingProvider.ApplyResult applyResult(LedgerAccountingProvider.Block block) {
      LedgerAccountingProvider.ApplyResult result = provider.apply(block);
      bytes.add(provider.checkpoint());
      frontiers.add(provider.state().frontier());
      frames.add(provider.frameStatsForTestOnly().getLast());
      return result;
    }

    List<LedgerAccountingProvider.FrameStats> stats() {
      return provider.frameStatsForTestOnly();
    }
  }

  private static void rollbackBoth(
      Span diff, Span copy, LedgerAccountingProvider.Frontier target, String what) {
    diff.provider.rollbackTo(target);
    copy.provider.rollbackTo(target);
    int index = diff.frontiers.indexOf(target);
    assertTrue(index >= 0, "rollback target is a recorded frontier: " + what);
    assertArrayEquals(
        diff.bytes.get(index), diff.provider.checkpoint(), "diff rollback restores " + what);
    assertArrayEquals(
        copy.bytes.get(index), copy.provider.checkpoint(), "copy rollback restores " + what);
    assertArrayEquals(
        copy.provider.checkpoint(), diff.provider.checkpoint(), "modes agree after " + what);
  }

  /** Twelve blocks: eight in epoch 42, four in epoch 43 (one boundary crossing). */
  private static List<LedgerAccountingProvider.Block> twelveBlockSpan(int issuerByte) {
    List<LedgerAccountingProvider.Block> blocks = new ArrayList<>();
    LedgerAccountingProvider.Point parent = null;
    for (int index = 0; index < 12; index++) {
      long epoch = index < 8 ? 42L : 43L;
      LedgerAccountingProvider.Block block =
          chainedBlock(index, parent, epoch, bytes(28, issuerByte));
      blocks.add(block);
      parent = block.point();
    }
    return blocks;
  }

  /** Eight blocks: four in epoch 42, a boundary block, then three in epoch 43. */
  private static List<LedgerAccountingProvider.Block> boundarySpan(int poolCount, int poolBase) {
    List<LedgerAccountingProvider.Block> blocks = new ArrayList<>();
    LedgerAccountingProvider.Point parent = null;
    for (int index = 0; index < 8; index++) {
      long epoch = index < 4 ? 42L : 43L;
      LedgerAccountingProvider.Block block =
          chainedBlock(index, parent, epoch, bytes(28, poolBase + (index % poolCount)));
      blocks.add(block);
      parent = block.point();
    }
    return blocks;
  }

  /** A run of in-epoch blocks, issuers rotating over two pools. */
  private static List<LedgerAccountingProvider.Block> inEpochSpan(
      int count, int poolBase, long epoch) {
    List<LedgerAccountingProvider.Block> blocks = new ArrayList<>();
    LedgerAccountingProvider.Point parent = null;
    for (int index = 0; index < count; index++) {
      LedgerAccountingProvider.Block block =
          chainedBlock(index, parent, epoch, bytes(28, poolBase + (index % 2)));
      blocks.add(block);
      parent = block.point();
    }
    return blocks;
  }

  /** Three epochs of {@code perEpoch} blocks, issuers rotating over all pools. */
  private static List<LedgerAccountingProvider.Block> epochsSpan(
      int pools, int poolBase, int perEpoch) {
    List<LedgerAccountingProvider.Block> blocks = new ArrayList<>();
    LedgerAccountingProvider.Point parent = null;
    for (int index = 0; index < 3 * perEpoch; index++) {
      long epoch = 42L + index / perEpoch;
      LedgerAccountingProvider.Block block =
          chainedBlock(index, parent, epoch, bytes(28, poolBase + (index % pools)));
      blocks.add(block);
      parent = block.point();
    }
    return blocks;
  }

  private static LedgerAccountingProvider.Block chainedBlock(
      long blockNo, LedgerAccountingProvider.Point parent, long epoch, byte[] issuer) {
    return new LedgerAccountingProvider.Block(
        new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, bytes(32, 0x11)),
        blockNo,
        Optional.ofNullable(parent),
        new LedgerAccountingProvider.Point(FIRST_SLOT + blockNo, bytes(32, 0xA0 + (int) blockNo)),
        epoch,
        9,
        0,
        issuer,
        List.of());
  }

  private static LedgerAccountingProvider.Block chainedBlockWithTransactions(
      long blockNo,
      LedgerAccountingProvider.Point parent,
      long epoch,
      int issuerByte,
      List<byte[]> transactions) {
    List<LedgerAccountingProvider.BlockTransaction> decoded = new ArrayList<>();
    for (byte[] body : transactions) {
      ConwayTx.DecodedTransaction parsed = ConwayTx.decodeTransaction(body);
      decoded.add(
          new LedgerAccountingProvider.BodyTransaction(
              parsed.rawBody(), parsed.valid(), LedgerStateEventProjection.BodyFormat.CONWAY));
    }
    LedgerAccountingProvider.Block bare =
        chainedBlock(blockNo, parent, epoch, bytes(28, issuerByte));
    return new LedgerAccountingProvider.Block(
        bare.chain(),
        bare.blockNo(),
        bare.parent(),
        bare.point(),
        bare.epoch(),
        bare.protocolMajor(),
        bare.protocolMinor(),
        bare.issuerPoolId(),
        List.copyOf(decoded));
  }

  /**
   * A phase-2-invalid transaction whose collateral references a live output that does not exist.
   * It decodes cleanly, so the fold reaches it after the boundary merges; {@code collateralFee}
   * then refuses it mid-apply. No collateral return and no total-collateral field, so the only
   * refusal is the missing live output.
   */
  private static byte[] invalidTxWithMissingCollateral() {
    byte[] address = new byte[57];
    address[0] = 0;
    Arrays.fill(address, 1, 29, (byte) 0x60);
    Arrays.fill(address, 29, 57, (byte) 0x71);
    CborWriter body = new CborWriter().writeMapHeader(4);
    body.writeUInt(0).writeArrayHeader(0);
    body.writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(9_000_000L);
    body.writeUInt(2).writeUInt(170_000L);
    body.writeUInt(13)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(bytes(32, 0xEE))
        .writeUInt(0L);
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body.toByteArray())
        .writeMapHeader(0)
        .writeBool(false)
        .writeNull()
        .toByteArray();
  }

  /**
   * A seeded Conway ledger with {@code poolCount} registered pools, each with prior-epoch blocks
   * and this-epoch blocks already counted, so the first boundary populates the lifetime maps.
   */
  private static byte[] seedWithPools(int poolCount) {
    LedgerState ledger = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    Map<com.zw3rk.bean.ledger.conway.Credential, Long> stake = new LinkedHashMap<>();
    Map<com.zw3rk.bean.ledger.conway.Credential, byte[]> delegations = new LinkedHashMap<>();
    Map<String, Long> prevBlocks = new LinkedHashMap<>();
    Map<String, Long> thisBlocks = new LinkedHashMap<>();
    List<PoolDistribution.PoolStake> distribution = new ArrayList<>();
    Map<String, PoolParameters> params = new LinkedHashMap<>();
    for (int pool = 0; pool < poolCount; pool++) {
      byte[] poolId = bytes(28, 0x10 + pool);
      String poolHex = bytesHex(poolId);
      Credential delegator = Credential.keyHash(bytes(28, 0x80 + pool));
      Credential rewardAccount = Credential.keyHash(bytes(28, 0xC0 + pool));
      stake.put(delegator, 1_000_000_000_000L);
      delegations.put(delegator, poolId);
      delegations.put(rewardAccount, poolId);
      prevBlocks.put(poolHex, 10L);
      thisBlocks.put(poolHex, 4L);
      distribution.add(new PoolDistribution.PoolStake(poolId, bytes(32, 0xA0 + pool), 1L, 1L, 1L));
      params.put(
          poolHex, new PoolParameters(0L, 340_000_000L, Ratio.ZERO, rewardAccount, List.of()));
    }
    StakeSnapshot go = new StakeSnapshot(Map.copyOf(stake), Map.copyOf(delegations));
    ledger.seedSnapshots(empty, empty, go, 42L);
    ledger.seedPots(new Pots(0L, 10_000_000_000_000L, 1_000_000L));
    ledger.seedRewardParams(
        new RewardParams(Ratio.of(3, 1000), Ratio.of(20, 100), Ratio.of(3, 10), 500L));
    ledger.seedPoolVrf(new PoolDistribution(List.copyOf(distribution), poolCount));
    ledger.seedPoolParams(params);
    ledger.seedDelegations(delegations);
    ledger.seedRewards(rewardZeroes(delegations));
    ledger.seedBlocksPrevEpoch(prevBlocks);
    ledger.seedBlocksThisEpoch(thisBlocks);
    return LedgerStateCheckpointCodec.encode(ledger.snapshot());
  }

  private static byte[] bytes(int count, int value) {
    byte[] bytes = new byte[count];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static String bytesHex(byte[] value) {
    return java.util.HexFormat.of().formatHex(value);
  }

  private static Map<com.zw3rk.bean.ledger.conway.Credential, Long> rewardZeroes(
      Map<com.zw3rk.bean.ledger.conway.Credential, byte[]> delegations) {
    Map<com.zw3rk.bean.ledger.conway.Credential, Long> rewards = new LinkedHashMap<>();
    for (com.zw3rk.bean.ledger.conway.Credential credential : delegations.keySet()) {
      rewards.put(credential, 0L);
    }
    return rewards;
  }

  // ---------------------------------------------------------------------------
  // Reflection probes and the measurement report
  // ---------------------------------------------------------------------------

  private static byte[] liveRawProtocol(LedgerAccountingProvider provider) throws Exception {
    Field field = LedgerAccountingProvider.class.getDeclaredField("rawProtocol");
    field.setAccessible(true);
    return (byte[]) field.get(provider);
  }

  private static Deque<?> localJournal(LedgerAccountingProvider provider) throws Exception {
    Field field = LedgerAccountingProvider.class.getDeclaredField("localJournal");
    field.setAccessible(true);
    return (Deque<?>) field.get(provider);
  }

  private static Object lastFrame(LedgerAccountingProvider provider) throws Exception {
    return ((ArrayDeque<?>) localJournal(provider)).getLast();
  }

  private static Method lastFrameAccessor(LedgerAccountingProvider provider) throws Exception {
    Method accessor = lastFrame(provider).getClass().getMethod("rawProtocol");
    accessor.setAccessible(true);
    return accessor;
  }

  private static byte[] lastFrameRawProtocol(LedgerAccountingProvider provider) throws Exception {
    return (byte[]) lastFrameAccessor(provider).invoke(lastFrame(provider));
  }

  /** The array the frame actually stores (the accessor hands out a copy; see the owner nit). */
  private static byte[] lastFrameRawProtocolRef(LedgerAccountingProvider provider)
      throws Exception {
    Field field = lastFrame(provider).getClass().getDeclaredField("rawProtocol");
    field.setAccessible(true);
    return (byte[]) field.get(lastFrame(provider));
  }

  private static long totalCodecBytes(List<LedgerAccountingProvider.FrameStats> stats) {
    long total = 0L;
    for (LedgerAccountingProvider.FrameStats frame : stats) {
      total += frame.codecBytes();
    }
    return total;
  }

  private static void reportFrameBytes(
      String mode, List<LedgerAccountingProvider.FrameStats> frames) {
    int window = 30;
    System.out.printf(
        "[frame-bytes] mode=%s frames=%d totalCodecBytes=%d%n",
        mode, frames.size(), totalCodecBytes(frames));
    for (int start = 0; start < frames.size(); start += window) {
      int end = Math.min(start + window, frames.size());
      List<LedgerAccountingProvider.FrameStats> slice = frames.subList(start, end);
      long total = totalCodecBytes(slice);
      long max = 0L;
      long lifetimeEntries = 0L;
      for (LedgerAccountingProvider.FrameStats frame : slice) {
        max = Math.max(max, frame.codecBytes());
        lifetimeEntries += frame.lifetimeBlockEntries() + frame.lifetimeRewardEntries();
      }
      System.out.printf(
          "[frame-bytes] mode=%s window=[%d,%d) blocks=%d total=%d mean=%.1f max=%d"
              + " lifetimeEntries=%d%n",
          mode,
          start,
          end,
          slice.size(),
          total,
          (double) total / slice.size(),
          max,
          lifetimeEntries);
    }
    long boundaryBytes = 0L;
    long inEpochBytes = 0L;
    int boundaryFrames = 0;
    int inEpochFrames = 0;
    for (int index = 0; index < frames.size(); index++) {
      // The measurement span crosses a boundary every 30 blocks, at offsets 30 and 60.
      boolean boundary = index == 30 || index == 60;
      if (boundary) {
        boundaryBytes += frames.get(index).codecBytes();
        boundaryFrames++;
      } else {
        inEpochBytes += frames.get(index).codecBytes();
        inEpochFrames++;
      }
    }
    System.out.printf(
        "[frame-bytes] mode=%s boundaryFrames=%d boundaryBytes=%d inEpochFrames=%d"
            + " inEpochBytes=%d inEpochMean=%.1f%n",
        mode,
        boundaryFrames,
        boundaryBytes,
        inEpochFrames,
        inEpochBytes,
        inEpochFrames == 0 ? 0.0 : (double) inEpochBytes / inEpochFrames);
  }

  // ---------------------------------------------------------------------------
  // Measurement: frame bytes per block, copy vs diff, with marginals per window
  // ---------------------------------------------------------------------------

  @Test
  void frameBytesPerBlockOverAMultiEpochSpan() {
    int pools = 50;
    int depth = 64;
    int perEpoch = 30;
    Span diff = Span.fold(seedWithPools(pools), depth, false);
    Span copy = Span.fold(seedWithPools(pools), depth, true);
    List<LedgerAccountingProvider.Block> blocks = epochsSpan(pools, 0x10, perEpoch);
    for (LedgerAccountingProvider.Block block : blocks) {
      diff.apply(block);
      copy.apply(block);
    }
    assertEquals(blocks.size(), diff.bytes.size());
    for (int index = 0; index < blocks.size(); index++) {
      assertArrayEquals(
          copy.bytes.get(index), diff.bytes.get(index), "per-block digest, block " + index);
    }
    reportFrameBytes("diff", diff.frames);
    reportFrameBytes("copy", copy.frames);

    List<LedgerAccountingProvider.FrameStats> diffStats = diff.stats();
    long diffTotal = totalCodecBytes(diffStats);
    long copyTotal = totalCodecBytes(copy.stats());
    assertTrue(diffTotal < copyTotal, "diff frames hold strictly fewer bytes than copy frames");
    for (int index = 0; index < diffStats.size(); index++) {
      int blockIndex = blocks.size() - diffStats.size() + index;
      boolean boundaryBlock = blockIndex == perEpoch || blockIndex == 2 * perEpoch;
      if (!boundaryBlock) {
        assertEquals(
            0,
            diffStats.get(index).lifetimeBlockEntries(),
            "in-epoch diff frame, block " + blockIndex);
        assertEquals(
            0,
            diffStats.get(index).lifetimeRewardEntries(),
            "in-epoch diff frame, block " + blockIndex);
      }
    }
  }

  // ---------------------------------------------------------------------------
  // Measurement over a transaction-carrying span (repo-fixture tx shapes)
  // ---------------------------------------------------------------------------

  @Test
  void frameBytesPerBlockOverATransactionCarryingSpan() {
    int pools = 50;
    int depth = 64;
    int perEpoch = 30;
    Span diff = Span.fold(seedWithPools(pools), depth, false);
    Span copy = Span.fold(seedWithPools(pools), depth, true);
    List<LedgerAccountingProvider.Block> blocks = txSpan(pools, 0x10, perEpoch);
    for (LedgerAccountingProvider.Block block : blocks) {
      diff.apply(block);
      copy.apply(block);
    }
    assertEquals(blocks.size(), diff.bytes.size());
    for (int index = 0; index < blocks.size(); index++) {
      assertArrayEquals(
          copy.bytes.get(index), diff.bytes.get(index), "per-block digest, block " + index);
    }
    reportFrameBytes("diff-tx", diff.frames);
    reportFrameBytes("copy-tx", copy.frames);

    List<LedgerAccountingProvider.FrameStats> diffStats = diff.stats();
    long diffTotal = totalCodecBytes(diffStats);
    long copyTotal = totalCodecBytes(copy.stats());
    assertTrue(diffTotal < copyTotal, "diff frames hold strictly fewer bytes than copy frames");
    for (int index = 0; index < diffStats.size(); index++) {
      int blockIndex = blocks.size() - diffStats.size() + index;
      boolean boundaryBlock = blockIndex == perEpoch || blockIndex == 2 * perEpoch;
      if (!boundaryBlock) {
        assertEquals(
            0,
            diffStats.get(index).lifetimeBlockEntries(),
            "in-epoch diff tx frame, block " + blockIndex);
        assertEquals(
            0,
            diffStats.get(index).lifetimeRewardEntries(),
            "in-epoch diff tx frame, block " + blockIndex);
      }
    }

    // Rollback across the transaction-carrying tail agrees in both modes: the per-key
    // output-coin priors restore identically.
    int last = diff.bytes.size() - 1;
    rollbackBoth(diff, copy, diff.frontiers.get(last - 5), "tx-span depth 5");

    // The second boundary (block 60) merges into non-empty lifetime maps, so its frame holds
    // real prior values, not just inserted keys. Roll back across it: the per-key priors
    // restore identically in both modes.
    int secondBoundary = -1;
    for (int index = 0; index < diffStats.size(); index++) {
      int blockIndex = blocks.size() - diffStats.size() + index;
      if (blockIndex == 2 * perEpoch) {
        secondBoundary = index;
      }
    }
    assertTrue(secondBoundary >= 0, "the second boundary frame is retained");
    assertTrue(
        diffStats.get(secondBoundary).lifetimeBlockEntries() > 0,
        "the second boundary frame holds block priors");
    assertTrue(
        diffStats.get(secondBoundary).lifetimeRewardEntries() > 0,
        "the second boundary frame holds reward priors");
    rollbackBoth(
        diff, copy, diff.frontiers.get(last - 35), "tx-span across the second boundary");
  }

  /**
   * Ninety blocks over three epochs carrying real transactions: each block registers one fresh
   * credential and delegates it, and (from block 1 on) spends the previous block's output. The
   * chained spends populate the per-key output-coin priors; the two boundary blocks populate
   * the lifetime maps. Preview chunk files need the full node pipeline to fold (no LAP-level
   * chunk harness exists), so this repo-fixture span is the real-transaction measurement.
   */
  private static List<LedgerAccountingProvider.Block> txSpan(
      int pools, int poolBase, int perEpoch) {
    List<LedgerAccountingProvider.Block> blocks = new ArrayList<>();
    LedgerAccountingProvider.Point parent = null;
    byte[] prevTxId = null;
    for (int index = 0; index < 3 * perEpoch; index++) {
      long epoch = 42L + index / perEpoch;
      List<byte[]> txs = new ArrayList<>();
      byte[] regTx =
          LedgerAccountingProviderTest.stakeRegistrationDelegationTx(
              spanCredential(index), poolBase + (index % pools), 9_000_000L, 170_000L);
      txs.add(regTx);
      if (prevTxId != null) {
        txs.add(spendPriorOutput(prevTxId, 0L, spanCredential(index), 8_800_000L, 200_000L));
      }
      prevTxId = ConwayTx.txId(ConwayTx.decodeTransaction(regTx).rawBody());
      blocks.add(
          chainedBlockWithTransactions(index, parent, epoch, poolBase + (index % pools), txs));
      parent = blocks.get(blocks.size() - 1).point();
    }
    return blocks;
  }

  /** Ninety distinct credential bytes outside the seeded pools, delegators and reward accounts. */
  private static int spanCredential(int index) {
    if (index < 62) {
      return 0x42 + index;
    }
    if (index < 77) {
      return 0xB1 + (index - 62);
    }
    return 0xF1 + (index - 77);
  }

  /** A minimal phase-2-valid Conway spend of one prior output to a base address. */
  private static byte[] spendPriorOutput(
      byte[] inputTxId, long inputIndex, int outCredential, long outCoin, long fee) {
    byte[] address = new byte[57];
    address[0] = 0;
    Arrays.fill(address, 1, 29, (byte) 0x60);
    Arrays.fill(address, 29, 57, (byte) outCredential);
    CborWriter body = new CborWriter().writeMapHeader(3);
    body.writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(inputIndex);
    body.writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(outCoin);
    body.writeUInt(2).writeUInt(fee);
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body.toByteArray())
        .writeMapHeader(0)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }
}
