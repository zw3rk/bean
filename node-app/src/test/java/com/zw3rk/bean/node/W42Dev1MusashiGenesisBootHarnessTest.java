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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.DijkstraCertificateSlots;
import com.zw3rk.bean.ledger.conway.ForecastHorizon;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.PraosHeaderCodec;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * W42-DEV-1. The 2026-10-18 proto-devnet refused Haskell's Dijkstra header at slot 725 with {@code
 * PARAMETERS_UNKNOWN} because the follow validator never received the schedule {@code
 * BootConfigStage} had already built from {@code dijkstra-genesis.json}. W42-DEV-2 keeps that
 * refusal and does not record it as {@code HEADER_CRYPTO}: the missing schedule is this node's
 * configuration. This boots that shape: shelley {@code systemStart 2026-10-18T12:02:38Z}, {@code
 * epochLength 3600}, {@code slotLength 1}, and a diffusion period of 7000 ms (certification gap
 * 14). The named {@code --network leios} epoch length is the current Musashi length, 21600 (the
 * same number as {@link ForecastHorizon.EraParams#LEIOS}). A boot that loaded this rewritten
 * genesis must still answer 3600, not that fallback.
 *
 * <p>Runs in the boot-harness JVM: {@link BootConfigStage#resolve} arms process-wide latches.
 */
final class W42Dev1MusashiGenesisBootHarnessTest {

  /** The differential's shelley {@code systemStart}. */
  private static final Instant DEVNET_START = Instant.parse("2026-10-18T12:02:38Z");

  /**
   * {@link SlotTime#forNetwork}{@code ("leios")} after the 2026-10-18 respin. This devnet's own
   * start is 12:02:38Z the same day, so the two clocks stay distinct.
   */
  private static final long NAMED_LEIOS_SYSTEM_START_MS = 1_792_281_600_000L;

  /** Slot 725 is the header the differential refused. Under a 3600-slot epoch it is epoch 0. */
  private static final long REFUSED_SLOT = 725L;

  /**
   * Quorum {@code 0.75} reduces to {@code 3/4}. Gap {@code ceil((3·1000+4000+7000)/1000) = 14}.
   * {@code sizeRb} is the shelley {@code maxBlockBodySize}.
   */
  private static final LeiosParams DEVNET_PARAMS =
      LeiosParams.fromDijkstraGenesis(
          LeiosPrototype.W42, 1000, 4000, 7000, 500, 3, 4, 65536, 12_000_000, 90_112, 1000);

  /** The compiled w35 fallback: diffusion 40 slots, ranking body 90000, gap 10. */
  private static final LeiosParams W35_COMPILED =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4);

  @TempDir Path dir;

  @BeforeEach
  @AfterEach
  void disarm() {
    System.clearProperty(LeiosPrototype.PROPERTY);
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
    TxLevelProjection.resetForTesting();
    LeiosKeyRegistrationRule.resetForTesting();
    DijkstraCertificateSlots.resetForTesting();
    PraosHeaderCodec.useRules(PraosHeaderCodec.Rules.UP_TO_W36);
  }

  @Test
  void devnetGenesisSuppliesTheClockTheScheduleAndTheHeaderParameters() throws Exception {
    System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "true");
    BootConfigStage.BootConfig boot = BootConfigStage.resolve(devnetArgs());
    ShelleyGenesis genesis = boot.shelleyGenesis().orElseThrow();

    assertEquals(DEVNET_START, genesis.systemStartInstant());
    assertEquals(3600L, genesis.epochLength());
    assertEquals(1L, genesis.slotLengthSeconds());
    assertEquals(
        DEVNET_START, FullNodeMain.networkSystemStart(164L, boot.shelleyGenesis()).orElseThrow());

    EpochSchedule epochs = FullNodeMain.followEpochSchedule(true, boot.shelleyGenesis(), "leios");
    assertEquals(3600L, epochs.shelleyEpochLength());
    assertNotEquals(86_400L, epochs.shelleyEpochLength());
    assertNotEquals(21_600L, epochs.shelleyEpochLength());
    assertEquals(0L, epochs.epochOf(REFUSED_SLOT));
    assertEquals(
        EpochSchedule.fromGenesis(3600L),
        FullNodeMain.bootEpochSchedule(false, boot.shelleyGenesis(), "leios"));
    assertEquals(
        EpochSchedule.fromGenesis(3600L),
        FullNodeMain.bootEpochSchedule(true, boot.shelleyGenesis(), "leios"));
    assertEquals(
        EpochSchedule.forNetwork("preview"),
        FullNodeMain.bootEpochSchedule(true, boot.shelleyGenesis(), "preview"));
    assertEquals(
        EpochSchedule.forNetwork("preprod"),
        FullNodeMain.bootEpochSchedule(true, boot.shelleyGenesis(), "preprod"));
    assertTrue(FullNodeMain.genesisClockOverridesNamedTable("leios"));
    assertFalse(FullNodeMain.genesisClockOverridesNamedTable("preview"));
    assertEquals(21_600L, EpochSchedule.forNetwork("leios").shelleyEpochLength());

    SlotTime clock = FullNodeMain.slotTimeFromGenesis(genesis);
    assertEquals(DEVNET_START.toEpochMilli(), clock.systemStartMs());
    assertNotEquals(NAMED_LEIOS_SYSTEM_START_MS, clock.systemStartMs());
    assertEquals(NAMED_LEIOS_SYSTEM_START_MS, SlotTime.forNetwork("leios").systemStartMs());
    assertEquals(1000L, clock.shelleySlotMs());
    assertEquals(3600L, clock.eraParams().epochSize());
    assertEquals(6480L, clock.eraParams().safeFromTip());
    assertNotEquals(ForecastHorizon.EraParams.LEIOS, clock.eraParams());
    assertEquals(21_600L, ForecastHorizon.EraParams.LEIOS.epochSize());

    ShelleyGenesis twoSecondSlots = ShelleyGenesis.parse(slotLength(genesisFileText(), 2));
    assertEquals(2000L, FullNodeMain.slotTimeFromGenesis(twoSecondSlots).shelleySlotMs());

    LeiosParams atEpoch0 = boot.leiosParamsForEpoch().apply(0L);
    assertNotNull(atEpoch0);
    assertEquals(DEVNET_PARAMS, atEpoch0);
    assertEquals(atEpoch0, boot.leiosParamsForEpoch().apply(epochs.epochOf(REFUSED_SLOT)));
    assertEquals(atEpoch0, boot.leiosParams());
    assertEquals(1L, atEpoch0.lHdr());
    assertEquals(4L, atEpoch0.lVote());
    assertEquals(7L, atEpoch0.lDiff());
    assertEquals(14L, atEpoch0.minCertificationGap());
    assertEquals(90_112L, atEpoch0.sizeRb());
    assertNotEquals(W35_COMPILED, atEpoch0);
    assertNotEquals(10L, atEpoch0.minCertificationGap());

    assertNull(
        BootServices.n2cSafeFromTip(new NetworkTarget("preview", 1, 2L), boot.shelleyGenesis()));
    assertNull(
        BootServices.n2cShelleySlotLengthMs(
            new NetworkTarget("preview", 1, 2L), boot.shelleyGenesis()));
    Long safeFromTip = BootServices.n2cSafeFromTip(boot.target(), boot.shelleyGenesis());
    Long slotMs = BootServices.n2cShelleySlotLengthMs(boot.target(), boot.shelleyGenesis());
    assertEquals(6480L, safeFromTip);
    assertEquals(1000L, slotMs);
    assertEraHistory(epochs, safeFromTip, slotMs, genesis.systemStartInstant().toEpochMilli());

    List<ProtocolViolation> wired = new ArrayList<>();
    PeerHeaderValidator withSchedule = validator(epochs, boot, boot.leiosParamsForEpoch());
    withSchedule.setViolationLog(ProtocolViolationLog.counting(wired::add));
    try {
      withSchedule.verify(dijkstra(REFUSED_SLOT));
    } catch (RuntimeException crypto) {
      // The Leios check already ran. A later KES/VRF failure on this synthetic header is expected.
    }
    assertFalse(mentionsMissingParameters(wired), wired.toString());

    List<ProtocolViolation> unwired = new ArrayList<>();
    PeerHeaderValidator withoutSchedule = validator(epochs, boot, null);
    withoutSchedule.setViolationLog(ProtocolViolationLog.counting(unwired::add));
    assertFalse(withoutSchedule.verify(dijkstra(REFUSED_SLOT)));
    assertEquals(0, unwired.size(), unwired.toString());
    assertFalse(mentionsMissingParameters(unwired));
  }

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
    assertEquals(3600L, r.readUInt());
    assertEquals(1000L, r.readUInt());
    assertEquals(3, r.readArrayHeader());
    r.readUInt();
    assertEquals(6480L, r.readUInt());
    r.readRawItem();
    assertEquals(129_600L, r.readUInt());
  }

  private static PeerHeaderValidator validator(
      EpochSchedule epochs,
      BootConfigStage.BootConfig boot,
      java.util.function.LongFunction<LeiosParams> params) {
    return MultiPeerFollowBoot.validatorFactory(
            seed(),
            0L,
            new HashMap<>(),
            0L,
            new PoolDistribution(List.of(), 0L),
            epochs,
            boot.praos(),
            null,
            null,
            null,
            params)
        .get();
  }

  private static boolean mentionsMissingParameters(List<ProtocolViolation> seen) {
    for (ProtocolViolation v : seen) {
      if (v.detail().contains("no Leios parameters") || v.detail().contains("PARAMETERS_UNKNOWN")) {
        return true;
      }
    }
    return false;
  }

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A 12-field Dijkstra header with no announcement and the cert bit clear. */
  private static BlockHeader dijkstra(long slot) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2);
    w.writeArrayHeader(12);
    w.writeUInt(slot);
    w.writeUInt(slot);
    w.writeNull();
    w.writeBytes(filled(32, 0x11));
    w.writeBytes(filled(32, 0x22));
    w.writeArrayHeader(2).writeBytes(filled(64, 0x33)).writeBytes(filled(80, 0x44));
    w.writeUInt(4);
    w.writeBytes(filled(32, 0x55));
    w.writeArrayHeader(4).writeBytes(filled(32, 0x66)).writeUInt(0).writeUInt(0);
    w.writeBytes(filled(64, 0x77));
    w.writeArrayHeader(2).writeUInt(12).writeUInt(0);
    w.writeBool(false);
    w.writeNull();
    w.writeBytes(filled(448, 0x88));
    return BlockHeader.decodeDijkstra(w.toByteArray());
  }

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private String[] devnetArgs() throws IOException {
    Path shelley = copy("/genesis/leios-164-shelley-genesis.json", "shelley-genesis.json");
    Path dijkstra = copy("/genesis/synthetic-dijkstra-genesis-w41.json", "dijkstra-genesis.json");
    Files.writeString(
        shelley,
        replaceOnce(
            replaceOnce(
                Files.readString(shelley),
                "\"systemStart\": \"2026-08-07T00:00:00Z\"",
                "\"systemStart\": \"2026-10-18T12:02:38Z\""),
            "\"epochLength\": 21600",
            "\"epochLength\": 3600"));
    Files.writeString(
        dijkstra,
        replaceOnce(
            Files.readString(dijkstra),
            "\"leiosDiffusionPeriodLength\": 40000",
            "\"leiosDiffusionPeriodLength\": 7000"));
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

  /**
   * The shelley document after the devnet rewrite, read back so a second slot length can be set.
   */
  private String genesisFileText() throws IOException {
    return Files.readString(dir.resolve("shelley-genesis.json"));
  }

  private static String slotLength(String json, int seconds) {
    return replaceOnce(json, "\"slotLength\": 1", "\"slotLength\": " + seconds);
  }

  private static String replaceOnce(String json, String from, String to) {
    int at = json.indexOf(from);
    if (at < 0 || json.indexOf(from, at + from.length()) >= 0) {
      throw new IllegalStateException("fixture text " + from + " is not unique");
    }
    return json.substring(0, at) + to + json.substring(at + from.length());
  }

  private Path copy(String resource, String name) throws IOException {
    Path target = dir.resolve(name);
    try (InputStream in =
        W42Dev1MusashiGenesisBootHarnessTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + resource);
      }
      Files.write(target, in.readAllBytes());
    }
    return target;
  }
}
