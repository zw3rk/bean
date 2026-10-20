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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.ForecastHorizon;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.node.localclient.NodeQueryState;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * W42-DEV-1-R1. The live darwin-2 producer boots {@code --network leios --shelley-genesis} with no
 * snapshot. This loads the abandoned 2026-09-07 genesis unchanged (epoch length 21600, slot length
 * 1, k = 108) and checks the epoch of slot 2222845, and the epoch boundary, on every schedule the
 * boot can hand out. The named {@code SlotTime.forNetwork("leios")} start is the 2026-10-18 respin,
 * so it no longer equals this file.
 *
 * <p>Runs in the boot-harness JVM: {@link BootConfigStage#resolve} arms process-wide latches.
 */
final class W42Dev1LiveMusashiGenesisBootHarnessTest {

  private static final Instant LIVE_START = Instant.parse("2026-09-07T00:00:00Z");

  /** This fixture's system start: the abandoned 2026-09-07 chain. */
  private static final long ABANDONED_SYSTEM_START_MS = 1_788_739_200_000L;

  /** {@code SlotTime.forNetwork("leios")} after the 2026-10-18 respin. */
  private static final long NAMED_SYSTEM_START_MS = 1_792_281_600_000L;

  /** A slot the live chain has adopted. 2222845 / 21600 = 102; 2222845 / 86400 = 25. */
  private static final long LIVE_SLOT = 2_222_845L;

  private static final long LIVE_EPOCH_LENGTH = 21_600L;

  /** {@code ceiling(3 * 108 / 0.05)}. Preview's window, which N2C used to send, is 25920. */
  private static final long LIVE_SAFE_FROM_TIP = 6_480L;

  /** {@code ceiling(4 * 108 / 0.05)}, the Praos randomness-stabilisation window. */
  private static final long LIVE_STABILITY_WINDOW = 8_640L;

  @TempDir Path dir;

  @BeforeEach
  @AfterEach
  void disarm() {
    System.clearProperty(LeiosPrototype.PROPERTY);
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
  }

  @Test
  void liveGenesisEpochOfAdoptedSlotsIsTheSameOnEveryBootPath() throws Exception {
    BootConfigStage.BootConfig boot = BootConfigStage.resolve(liveArgs());
    ShelleyGenesis genesis = boot.shelleyGenesis().orElseThrow();
    Optional<ShelleyGenesis> loaded = boot.shelleyGenesis();

    assertEquals(LIVE_START, genesis.systemStartInstant());
    assertEquals(LIVE_EPOCH_LENGTH, genesis.epochLength());
    assertEquals(1L, genesis.slotLengthSeconds());
    assertEquals(108L, genesis.securityParam());
    assertEquals(108, boot.securityParamK());
    assertEquals(LIVE_STABILITY_WINDOW, boot.praos().randomnessStabilisationWindow());
    assertEquals(LIVE_START, FullNodeMain.networkSystemStart(164L, loaded).orElseThrow());
    assertEquals(
        ABANDONED_SYSTEM_START_MS, BootServices.n2cSystemStartMillis(boot.target(), loaded));

    long epoch = LIVE_SLOT / genesis.epochLength();
    long boundary = genesis.epochLength() * (epoch + 1);
    assertEquals(102L, epoch);
    assertEquals(2_224_800L, boundary);
    assertEquals(25L, LIVE_SLOT / 86_400L, "the retired 86400 table puts this slot in epoch 25");

    assertEpoch("followEpochSchedule(from-genesis)", follow(true, loaded), epoch, boundary);
    assertEpoch("bootEpochSchedule(snapshot-less)", bootEpoch(false, loaded), epoch, boundary);
    assertEpoch("bootEpochSchedule(snapshot)", bootEpoch(true, loaded), epoch, boundary);
    assertEpoch(
        "forgeEpochsFor", ProducerWiring.forgeEpochsFor(true, loaded, "leios"), epoch, boundary);
    assertEpoch(
        "scheduleEpochsFor",
        BootServices.scheduleEpochsFor(true, loaded, "leios"),
        epoch,
        boundary);
    assertEpoch(
        "n2cEpochSchedule", BootServices.n2cEpochSchedule(boot.target(), loaded), epoch, boundary);
    // SettledCatchUpWiring asks for this schedule only after it has seen snapshot bytes. The live
    // launcher passes none, so that method returns before the call. The function it would call is
    // the named fallback, which now has to agree with this genesis.
    assertEpoch("followEpochSchedule(named fallback)", follow(false, loaded), epoch, boundary);
    assertEpoch("forNetwork(leios)", EpochSchedule.forNetwork("leios"), epoch, boundary);
    assertEquals(
        EpochSchedule.forNetwork("preview"),
        FullNodeMain.bootEpochSchedule(true, loaded, "preview"));
    assertEquals(86_400L, EpochSchedule.forNetwork("preview").shelleyEpochLength());
    assertEquals(432_000L, EpochSchedule.forNetwork("preprod").shelleyEpochLength());
    assertEquals(86_400L, EpochSchedule.forNetwork("preprod").shelleyFirstSlot());

    SlotTime clock = FullNodeMain.slotTimeFromGenesis(genesis);
    assertEquals(ABANDONED_SYSTEM_START_MS, clock.systemStartMs());
    assertEquals(1_000L, clock.shelleySlotMs());
    assertNull(clock.horizon());
    assertEquals(LIVE_EPOCH_LENGTH, clock.eraParams().epochSize());
    assertEquals(LIVE_SAFE_FROM_TIP, clock.eraParams().safeFromTip());
    assertEquals(ForecastHorizon.EraParams.LEIOS, SlotTime.forNetwork("leios").eraParams());
    assertEquals(NAMED_SYSTEM_START_MS, SlotTime.forNetwork("leios").systemStartMs());
    assertNotEquals(ABANDONED_SYSTEM_START_MS, SlotTime.forNetwork("leios").systemStartMs());
    assertEquals(LIVE_SAFE_FROM_TIP, BootServices.n2cSafeFromTip(boot.target(), loaded));
    assertEquals(1_000L, BootServices.n2cShelleySlotLengthMs(boot.target(), loaded));
    assertEquals(
        25_920L, ForecastHorizon.EraParams.PREVIEW.safeFromTip(), "25920 stays preview's window");
    assertEraHistory(
        BootServices.n2cEpochSchedule(boot.target(), loaded),
        LIVE_SAFE_FROM_TIP,
        1_000L,
        ABANDONED_SYSTEM_START_MS);
  }

  private static EpochSchedule follow(boolean fromGenesis, Optional<ShelleyGenesis> genesis) {
    return FullNodeMain.followEpochSchedule(fromGenesis, genesis, "leios");
  }

  private static EpochSchedule bootEpoch(boolean snapshot, Optional<ShelleyGenesis> genesis) {
    return FullNodeMain.bootEpochSchedule(snapshot, genesis, "leios");
  }

  private static void assertEpoch(String path, EpochSchedule schedule, long epoch, long boundary) {
    assertEquals(LIVE_EPOCH_LENGTH, schedule.shelleyEpochLength(), path);
    assertEquals(epoch, schedule.epochOf(LIVE_SLOT), path);
    assertEquals(epoch, schedule.epochOf(boundary - 1), path + " last slot of the epoch");
    assertEquals(epoch + 1, schedule.epochOf(boundary), path + " boundary slot");
    assertEquals(boundary, schedule.firstSlotOf(epoch + 1), path);
    assertEquals(0L, schedule.epochOf(LIVE_EPOCH_LENGTH - 1), path + " slot 21599");
    assertEquals(1L, schedule.epochOf(LIVE_EPOCH_LENGTH), path + " slot 21600");
    assertEquals(4L, schedule.epochOf(86_400L), path + " slot 86400");
  }

  /** GetEraHistory for a Shelley-from-genesis net: epoch size, slot length, safe zone. */
  private static void assertEraHistory(
      EpochSchedule epochs, long safeFromTip, long slotMs, long systemStartMs) {
    LocalStateQueryDispatcher dispatcher =
        new LocalStateQueryDispatcher(
            164L,
            NodeQueryState.GENESIS,
            () -> Era.CONWAY,
            systemStartMs,
            epochs,
            safeFromTip,
            slotMs);
    CborReader r =
        new CborReader(MemorySegment.ofArray(dispatcher.answer(hex("82 00 82 02 81 00"))));
    assertEquals(1, r.readArrayHeader());
    r.readArrayHeader();
    r.readArrayHeader();
    r.readRawItem();
    r.readUInt();
    r.readUInt();
    r.readRawItem();
    r.readArrayHeader();
    assertEquals(LIVE_EPOCH_LENGTH, r.readUInt());
    assertEquals(slotMs, r.readUInt());
    assertEquals(3, r.readArrayHeader());
    r.readUInt();
    assertEquals(safeFromTip, r.readUInt());
    r.readRawItem();
    assertEquals(129_600L, r.readUInt());
  }

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private String[] liveArgs() throws IOException {
    Path shelley =
        copy("/genesis/leios-164-shelley-genesis-2026-09-07.json", "shelley-genesis.json");
    copy("/genesis/synthetic-dijkstra-genesis-w36.json", "dijkstra-genesis.json");
    return new String[] {
      "--network",
      "leios",
      "--db-dir",
      dir.resolve("db").toString(),
      "--socket",
      dir.resolve("node.socket").toString(),
      "--shelley-genesis",
      shelley.toString(),
      "--peers",
      "127.0.0.1:3001",
      "--leios"
    };
  }

  private Path copy(String resource, String name) throws IOException {
    Path target = dir.resolve(name);
    try (InputStream in =
        W42Dev1LiveMusashiGenesisBootHarnessTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + resource);
      }
      Files.write(target, in.readAllBytes());
    }
    return target;
  }
}
