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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.TPraosVrf;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A keyless {@code --peers} node on a snapshot-less net must boot: its per-peer validators seed
 * from the genesis-derived nonce fold, not only a producer's.
 *
 * <p>LedgerStage only armed the from-genesis nonce engine ({@link FromGenesisEpochNonce}) for
 * producers, so {@link FollowStage} handed {@code followMultiPeer} a null seed and every pure
 * relay on a fresh (snapshot-less) network died at boot with {@code --peers requires either
 * --snapshot or the from-genesis producer seed} — no relay could ever join a fresh net. {@link
 * FollowStage#followGenesisSeed} now builds the identical genesis-derived engine for any peered
 * snapshot-less genesis boot.
 *
 * <p>Pins: the builder needs no keys or pools (the seed depends ONLY on the loaded genesis
 * files); the producer path passes through unchanged; the snapshot, single-peer and seedless
 * shapes are untouched (the seedless one still refuses, with accurate messaging).
 */
final class Regression_keyless_peered_from_genesis_seed {

  /** The leios-164 from-genesis fixture, written out beside the test's db. */
  private static Path genesisFile(Path dir) throws Exception {
    byte[] bytes;
    try (InputStream in =
        Regression_keyless_peered_from_genesis_seed.class.getResourceAsStream(
            "/genesis/leios-164-shelley-genesis.json")) {
      if (in == null) {
        throw new IllegalStateException("genesis fixture not found");
      }
      bytes = in.readAllBytes();
    }
    Path file = dir.resolve("shelley-genesis.json");
    Files.write(file, bytes);
    return file;
  }

  private static Optional<ShelleyGenesis> genesisOf(Path file) throws Exception {
    return Optional.of(
        ShelleyGenesis.parse(Files.readString(file, StandardCharsets.UTF_8)));
  }

  private static ChainDb chainDb(Path dir) {
    return new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
  }

  private static PraosParams praos() {
    return new PraosParams(2160, Ratio.of(1, 20), 129_600L, 62);
  }

  /**
   * The confirmed builder needs no keys or pools: its only inputs are the genesis file bytes
   * (η₀), the genesis epoch schedule/k/f and the chain store. A null ledger seed (the keyless
   * relay shape) on a peered snapshot-less genesis boot therefore builds the same engine a
   * producer gets — and its η₀ is exactly {@code Blake2b256} of the genesis file.
   */
  @Test
  void keylessPeeredGenesisBootBuildsTheProducerIdenticalSeed(@TempDir Path dir) throws Exception {
    Path file = genesisFile(dir);
    ShelleyGenesis sg = genesisOf(file).orElseThrow();
    ChainDb db = chainDb(dir);

    FromGenesisEpochNonce seed =
        FollowStage.followGenesisSeed(null, null, Optional.of(sg), file, db, true);

    assertNotNull(
        seed,
        "a keyless --peers node on a snapshot-less net gets a from-genesis seed (was: boot"
            + " refused with '--peers requires either --snapshot or the from-genesis producer"
            + " seed')");
    byte[] eta0 = TPraosVrf.initialNonce(Files.readAllBytes(file));
    FromGenesisEpochNonce independent =
        new FromGenesisEpochNonce(
            eta0,
            EpochSchedule.fromGenesis(sg.epochLength()),
            sg.securityParam(),
            sg.activeSlotsCoeff(),
            () -> -1L);
    assertEquals(
        independent.genesisNonces(),
        seed.genesisNonces(),
        "the seed's η₀ is derived from the shelley-genesis bytes alone — no keys, no pools,"
            + " no producer state");
    FromGenesisEpochNonce producerSeed =
        BootServices.buildFromGenesisEpochNonce(true, null, Optional.of(sg), file, chainDb(dir));
    assertEquals(
        producerSeed.genesisNonces(),
        seed.genesisNonces(),
        "the keyless relay seed is the producer path's identical output: same η₀, same"
            + " schedule, same k/f");
  }

  /** The producer path is untouched: a non-null ledger seed passes through by identity. */
  @Test
  void producerSeedPassesThroughUnchanged(@TempDir Path dir) throws Exception {
    Path file = genesisFile(dir);
    ShelleyGenesis sg = genesisOf(file).orElseThrow();
    ChainDb db = chainDb(dir);
    FromGenesisEpochNonce ledgerSeed =
        new FromGenesisEpochNonce(
            TPraosVrf.initialNonce(Files.readAllBytes(file)),
            EpochSchedule.fromGenesis(sg.epochLength()),
            sg.securityParam(),
            sg.activeSlotsCoeff(),
            () -> -1L);

    assertSame(
        ledgerSeed,
        FollowStage.followGenesisSeed(ledgerSeed, null, Optional.of(sg), file, db, true),
        "a producer's ledger-built seed must reach the follow unchanged (genesis boot)");
    assertSame(
        ledgerSeed,
        FollowStage.followGenesisSeed(
            ledgerSeed, new byte[] {7}, Optional.of(sg), file, db, true),
        "a producer's ledger-built seed must reach the follow unchanged (snapshot boot)");
  }

  /**
   * The snapshot path is untouched: with snapshot bytes the helper never builds, so a keyless
   * snapshot boot still seeds its validators from the snapshot downstream.
   */
  @Test
  void snapshotBootNeverBuildsAFromGenesisSeed(@TempDir Path dir) throws Exception {
    Path file = genesisFile(dir);
    ShelleyGenesis sg = genesisOf(file).orElseThrow();

    assertNull(
        FollowStage.followGenesisSeed(null, new byte[] {7}, Optional.of(sg), file, chainDb(dir), true),
        "a snapshot boot must not gain a from-genesis seed — its validators seed from the snapshot");
  }

  /** Off the --peers path nothing changes: no peers, no seed. */
  @Test
  void peerlessBootNeverBuildsAFromGenesisSeed(@TempDir Path dir) throws Exception {
    Path file = genesisFile(dir);
    ShelleyGenesis sg = genesisOf(file).orElseThrow();

    assertNull(
        FollowStage.followGenesisSeed(null, null, Optional.of(sg), file, chainDb(dir), false),
        "a peerless/single-peer boot must not gain a from-genesis seed here — that path never"
            + " ran followMultiPeer");
  }

  /**
   * The seedless shape still refuses: no snapshot and no genesis (an unrecognised net with
   * nothing to seed from) keeps the explicit startup error — now naming the from-genesis seed
   * instead of the producer-only one.
   */
  @Test
  void seedlessPeeredBootStillRefuses(@TempDir Path dir) {
    ChainDb db = chainDb(dir);

    assertNull(
        sneakySeed(db), "without a genesis there is nothing to seed from — the follow must refuse");

    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () ->
                MultiPeerFollowBoot.followMultiPeer(
                    List.of("127.0.0.1:3001"),
                    null, // target (unused before the seed refusal)
                    "preprod",
                    db,
                    dir,
                    null, // followSink
                    null, // deepReanchorGuard
                    null, // liveDistribution
                    null, // snapshotStateBytes
                    null, // snapshotPoint
                    null, // settledNonceSeed
                    null, // mempool
                    null, // liveEpochNonce
                    null, // tipEvents
                    null, // running
                    null, // dynamicPeers
                    null, // followerRef
                    null, // diffusion
                    null, // consumers
                    null, // rttTracker
                    null, // peerGovernorMode
                    null, // configuredRoots
                    null, // bigLedgerView
                    false, // warmPool
                    0, // hotTarget
                    1, // followPipelineDepth
                    null, // peerRank
                    false, // abandonOwnForkAtEqualHeight
                    null, // ownRelays (E53): unread; the seed refusal throws before it
                    null, // fromGenesisSeed
                    Optional.empty(), // shelleyGenesis
                    praos(),
                    null, // leiosHeaderDetector
                    null, // leiosProducer
                    null, // announceBuffer
                    null, // tentativePipelining (P0: inert in this seed-refusal test)
                    null, // snapshotQueryStateForOcert
                    null, // chainQueryStateForOcert
                    null, // branchBlockValidator
                    null, // branchAncestorLedger
                    null, // ledgerGateRef
                    null, // vrfKeyBinding
                    null, // syncTimers
                    null, // leiosParamsForEpoch
                    null), // nonceFoldCeiling
            "a --peers boot with neither snapshot nor genesis must still refuse to dial");
    assertTrue(
        refused.getMessage().contains("--snapshot"),
        "the refusal still names the snapshot path: " + refused.getMessage());
    assertTrue(
        refused.getMessage().contains("--shelley-genesis"),
        "the refusal still names the snapshot-less path: " + refused.getMessage());
  }

  private static FromGenesisEpochNonce sneakySeed(ChainDb db) {
    try {
      return FollowStage.followGenesisSeed(null, null, Optional.empty(), null, db, true);
    } catch (Exception e) {
      throw new AssertionError("the seedless helper must return null, not throw", e);
    }
  }
}
