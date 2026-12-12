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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The streaming checkpoint path (Kalxas OOM fix): {@link LedgerAccountingProvider#checkpointTo}
 * must emit byte-for-bit what {@link LedgerAccountingProvider#checkpoint()} returns, while never
 * handing any downstream more than a 64 KiB chunk at a time — no giant {@code CborWriter}
 * buffer, no contiguous multi-hundred-megabyte {@code byte[]}. {@link
 * LedgerAccountingProvider#restoreFrom(Path)} reads such a file back without ever holding it
 * whole.
 */
final class LedgerAccountingCheckpointStreamingTest {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  private static byte[] bytes(int count, int value) {
    byte[] out = new byte[count];
    Arrays.fill(out, (byte) value);
    return out;
  }

  private static LedgerAccountingProvider.ChainIdentity identity() {
    return new LedgerAccountingProvider.ChainIdentity("preview", 0, 2L, bytes(32, 0x11));
  }

  private static LedgerAccountingProvider.Configuration configuration() {
    return new LedgerAccountingProvider.Configuration(MAX_SUPPLY, 20L, 432_000L, 8);
  }

  private static byte[] protocol() {
    // Valid protocol parameters: the provider validates them on construction.
    return LedgerAccountingProviderTest.bootstrapProtocol();
  }

  private static LedgerAccountingProvider smallProvider() {
    Credential delegator = Credential.keyHash(bytes(28, 0x71));
    Credential rewardAccount = Credential.keyHash(bytes(28, 0x72));
    byte[] pool = bytes(28, 0x7A);
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    StakeSnapshot go =
        new StakeSnapshot(Map.of(delegator, 1_000_000_000_000L), Map.of(delegator, pool));
    LedgerState ledger = new LedgerState();
    ledger.seedSnapshots(empty, empty, go, 42L);
    ledger.seedPots(new Pots(0L, MAX_SUPPLY, 1_000_000L));
    ledger.seedRewardParams(
        new RewardParams(Ratio.of(3, 1000), Ratio.of(20, 100), Ratio.of(3, 10), 500L));
    ledger.seedPoolVrf(
        new PoolDistribution(
            List.of(new PoolDistribution.PoolStake(pool, bytes(32, 0x7B), 1L, 1L, 1L)), 1L));
    ledger.seedPoolParams(
        Map.of(
            hex(pool),
            new PoolParameters(0L, 340_000_000L, Ratio.ZERO, rewardAccount, List.of())));
    ledger.seedDelegations(Map.of(delegator, pool, rewardAccount, pool));
    ledger.seedRewards(Map.of(delegator, 0L, rewardAccount, 0L));
    ledger.seedBlocksPrevEpoch(Map.of(hex(pool), 10L));
    ledger.seedBlocksThisEpoch(Map.of(hex(pool), 4L));
    return LedgerAccountingProvider.fromLedgerCheckpoint(
        identity(),
        "CONWAY",
        configuration(),
        LedgerStateCheckpointCodec.encode(ledger.snapshot()),
        protocol(),
        true,
        LedgerAccountingProvider.Frontier.origin(),
        List.of(),
        0L);
  }

  private static String hex(byte[] raw) {
    return java.util.HexFormat.of().formatHex(raw);
  }

  /** Records the largest single {@code write(byte[],off,len)} a streaming write performs. */
  private static final class MaxChunkTracker extends OutputStream {
    private final OutputStream downstream;
    private int maxChunk;

    private MaxChunkTracker(OutputStream downstream) {
      this.downstream = downstream;
    }

    @Override
    public void write(int b) throws IOException {
      downstream.write(b);
      maxChunk = Math.max(maxChunk, 1);
    }

    @Override
    public void write(byte[] b, int off, int len) throws IOException {
      downstream.write(b, off, len);
      maxChunk = Math.max(maxChunk, len);
    }

    @Override
    public void flush() throws IOException {
      downstream.flush();
    }
  }

  @Test
  void streamedWritesAreBitForBitIdenticalToCheckpoint(@TempDir Path dir) throws Exception {
    LedgerAccountingProvider provider = smallProvider();
    byte[] inMemory = provider.checkpoint();

    ByteArrayOutputStream streamed = new ByteArrayOutputStream();
    provider.checkpointTo(streamed);
    assertArrayEquals(inMemory, streamed.toByteArray(), "streamed bytes equal checkpoint()");

    Path file = dir.resolve("accounting.ckpt");
    provider.checkpointTo(file);
    assertArrayEquals(inMemory, Files.readAllBytes(file), "file bytes equal checkpoint()");
    assertEquals(
        4, LedgerAccountingCheckpointCodec.unwrap(Files.readAllBytes(file)).version());
    try (var files = Files.list(dir)) {
      assertTrue(
          files.noneMatch(path -> path.getFileName().toString().endsWith(".tmp")),
          "no checkpoint temp file is left behind");
    }
  }

  @Test
  void streamingWriteNeverEmitsAGiantChunk() throws Exception {
    LedgerAccountingProvider provider = smallProvider();
    MaxChunkTracker tracker = new MaxChunkTracker(OutputStream.nullOutputStream());
    provider.checkpointTo(tracker);
    assertTrue(
        tracker.maxChunk <= 64 * 1024,
        "largest single streamed chunk is bounded, was " + tracker.maxChunk);
  }

  @Test
  void fileCheckpointRestoresToIdenticalState(@TempDir Path dir) throws Exception {
    LedgerAccountingProvider provider = smallProvider();
    Path file = dir.resolve("accounting.ckpt");
    provider.checkpointTo(file);

    LedgerAccountingProvider restored =
        LedgerAccountingProvider.restoreFrom(identity(), file);
    assertArrayEquals(
        provider.checkpoint(), restored.checkpoint(), "restoreFrom preserves the exact state");

    LedgerAccountingProvider restoredLegacy =
        LedgerAccountingProvider.restore(identity(), file);
    assertArrayEquals(
        provider.checkpoint(), restoredLegacy.checkpoint(), "restore(Path) still agrees");
  }

  @Test
  void corruptedAndTruncatedFileCheckpointsFailClosed(@TempDir Path dir) throws Exception {
    LedgerAccountingProvider provider = smallProvider();
    Path file = dir.resolve("accounting.ckpt");
    provider.checkpointTo(file);

    Path corrupt = dir.resolve("corrupt.ckpt");
    byte[] bytes = Files.readAllBytes(file);
    bytes[bytes.length / 2] ^= 0x01;
    Files.write(corrupt, bytes);
    assertThrows(
        RuntimeException.class,
        () -> LedgerAccountingProvider.restoreFrom(identity(), corrupt),
        "a payload hash mismatch must fail closed");

    Path truncated = dir.resolve("truncated.ckpt");
    Files.write(truncated, Arrays.copyOf(bytes, bytes.length / 2));
    assertThrows(
        Exception.class,
        () -> LedgerAccountingProvider.restoreFrom(identity(), truncated),
        "a truncated file must fail closed");
  }

  /**
   * A mainnet-shaped checkpoint (~100k credentials across the frozen snapshots, delegations,
   * rewards, live stake index and output coins) streams to disk and back with no single write
   * chunk above 64 KiB.
   */
  @Test
  void largeSyntheticCheckpointStreamsToFileAndBack(@TempDir Path dir) throws Exception {
    final int credentials = 100_000;
    byte[] pool = bytes(28, 0x7A);
    Map<Credential, Long> stake = new HashMap<>(credentials * 2);
    Map<Credential, byte[]> delegations = new HashMap<>(credentials * 2);
    Map<Credential, Long> rewards = new HashMap<>(credentials * 2);
    List<LedgerAccountingProvider.UtxoSeed> liveUtxo = new ArrayList<>(credentials);
    for (int i = 0; i < credentials; i++) {
      byte[] hash = distinctHash(i);
      Credential credential = Credential.keyHash(hash);
      stake.put(credential, 1_000_000L + i);
      delegations.put(credential, pool);
      rewards.put(credential, (long) i);
      liveUtxo.add(
          new LedgerAccountingProvider.UtxoSeed(
              new LedgerDryRun.InputRef(distinctTxId(i), 0L),
              new LedgerTransactionProjection.Output(
                  baseAddress(i), new LedgerTransactionProjection.Value(2_000_000L + i, List.of()))));
    }
    LedgerState ledger = new LedgerState();
    StakeSnapshot snapshot = new StakeSnapshot(stake, delegations);
    ledger.seedSnapshots(snapshot, snapshot, snapshot, 500L);
    ledger.seedPots(new Pots(0L, MAX_SUPPLY, 1_000_000L));
    ledger.seedRewardParams(
        new RewardParams(Ratio.of(3, 1000), Ratio.of(20, 100), Ratio.of(3, 10), 500L));
    ledger.seedPoolVrf(
        new PoolDistribution(
            List.of(new PoolDistribution.PoolStake(pool, bytes(32, 0x7B), 1L, 1L, 1L)), 1L));
    ledger.seedPoolParams(
        Map.of(
            hex(pool),
            new PoolParameters(0L, 340_000_000L, Ratio.ZERO, Credential.keyHash(bytes(28, 0x72)),
                List.of())));
    ledger.seedDelegations(delegations);
    ledger.seedRewards(rewards);
    LedgerAccountingProvider provider =
        LedgerAccountingProvider.fromLedgerCheckpoint(
            identity(),
            "CONWAY",
            configuration(),
            LedgerStateCheckpointCodec.encode(ledger.snapshot()),
            protocol(),
            true,
            LedgerAccountingProvider.Frontier.origin(),
            liveUtxo,
            0L);

    Path file = dir.resolve("large.ckpt");
    MaxChunkTracker tracker;
    try (OutputStream fileOut = Files.newOutputStream(file)) {
      tracker = new MaxChunkTracker(fileOut);
      provider.checkpointTo(tracker);
    }
    long size = Files.size(file);
    assertTrue(size > 20_000_000L, "the synthetic checkpoint is mainnet-shaped, was " + size);
    assertTrue(
        tracker.maxChunk <= 64 * 1024,
        "largest single streamed chunk is bounded, was " + tracker.maxChunk);

    LedgerAccountingProvider restored = LedgerAccountingProvider.restoreFrom(identity(), file);
    assertArrayEquals(
        provider.checkpoint(), restored.checkpoint(), "large restore is byte-stable");
  }

  /** 32 distinct bytes per index: the first four carry the index big-endian. */
  private static byte[] distinctTxId(int i) {
    byte[] txId = new byte[32];
    txId[0] = (byte) (i >>> 24);
    txId[1] = (byte) (i >>> 16);
    txId[2] = (byte) (i >>> 8);
    txId[3] = (byte) i;
    Arrays.fill(txId, 4, txId.length, (byte) 0xA7);
    return txId;
  }

  /** 28 distinct bytes per index: the first four carry the index big-endian. */
  private static byte[] distinctHash(int i) {
    byte[] hash = new byte[28];
    hash[0] = (byte) (i >>> 24);
    hash[1] = (byte) (i >>> 16);
    hash[2] = (byte) (i >>> 8);
    hash[3] = (byte) i;
    Arrays.fill(hash, 4, hash.length, (byte) 0xC3);
    return hash;
  }

  /** A 57-byte base address (key payment + key stake) carrying {@code distinctHash(i)}. */
  private static byte[] baseAddress(int i) {
    byte[] address = new byte[57];
    address[0] = 0x01;
    byte[] payment = distinctHash(i ^ 0xA5A5A5A5);
    byte[] stake = distinctHash(i);
    System.arraycopy(payment, 0, address, 1, 28);
    System.arraycopy(stake, 0, address, 29, 28);
    return address;
  }
}
