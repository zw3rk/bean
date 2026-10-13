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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.HardForkPParams;
import com.zw3rk.bean.ledger.conway.HardForkPParams.AlonzoGenesisParams;
import com.zw3rk.bean.ledger.conway.HardForkPParams.ConwayGenesisParams;
import com.zw3rk.bean.ledger.conway.PreConwayStateFixture;
import com.zw3rk.bean.ledger.conway.PreConwayUpdateState;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.UpdateProposals;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamsUpdate;
import com.zw3rk.bean.ledger.conway.UpdateProposals.Update;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

final class LedgerAccountingPreConwayStateCodecTest {

  // The four genesis keys of the fold under test (PreConwayFoldFixture): their delegates sign
  // every update folded below.
  private static final String AA = "aa".repeat(28);
  private static final String BB = "bb".repeat(28);
  private static final String CC = "cc".repeat(28);
  private static final String DD = "dd".repeat(28);

  @Test
  void epochScheduleCoversUniformAndMainnetSegmentsAndRejectsInvalidConfiguration() {
    LedgerAccountingPreConwayState.EpochSchedule uniform =
        new LedgerAccountingPreConwayState.EpochSchedule(0L, 0L, 1_000L, 1_000L);
    LedgerAccountingPreConwayState.EpochSchedule mainnet =
        new LedgerAccountingPreConwayState.EpochSchedule(208L, 4_492_800L, 21_600L, 432_000L);

    assertAll(
        () -> assertEquals(0L, uniform.firstSlot(0L)),
        () -> assertEquals(3_000L, uniform.firstSlot(3L)),
        () -> assertEquals(4_471_200L, mainnet.firstSlot(207L)),
        () -> assertEquals(4_492_800L, mainnet.firstSlot(208L)),
        () -> assertEquals(4_924_800L, mainnet.firstSlot(209L)),
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () -> new LedgerAccountingPreConwayState.EpochSchedule(-1L, 0L, 1L, 1L)),
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () -> new LedgerAccountingPreConwayState.EpochSchedule(0L, -1L, 1L, 1L)),
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () -> new LedgerAccountingPreConwayState.EpochSchedule(0L, 0L, 0L, 1L)),
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () -> new LedgerAccountingPreConwayState.EpochSchedule(0L, 0L, 1L, 0L)),
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () -> new LedgerAccountingPreConwayState.EpochSchedule(2L, 3L, 2L, 4L)));
  }

  @Test
  void completeStateRoundTripsDeterministicallyAndKeepsFutureBehavior() {
    LedgerAccountingPreConwayState original = seed();
    PreConwayFoldFixture.collect(
        original, update(0L, paramsUpdate(Map.of(0, uint(99L))), CC, AA), 10L, 0L);
    PreConwayFoldFixture.collect(
        original, update(1L, paramsUpdate(Map.of(0, uint(77L))), DD, BB), 950L, 0L);
    original.observeBlockEra(9);

    byte[] encoded = original.encode();
    LedgerAccountingPreConwayState restored = LedgerAccountingPreConwayState.decode(encoded);

    assertArrayEquals(encoded, restored.encode());
    assertArrayEquals(original.currentArray(), restored.currentArray());

    LedgerAccountingPreConwayState.Snapshot before = original.snapshot();
    for (long epoch = 0L; epoch < 5L; epoch++) {
      assertEquals(
          original.atEpochBoundary(epoch),
          restored.atEpochBoundary(epoch),
          "boundary result at epoch " + epoch);
      assertArrayEquals(
          original.currentArray(), restored.currentArray(), "parameter array at epoch " + epoch);
      assertArrayEquals(
          original.encode(), restored.encode(), "complete checkpoint state at epoch " + epoch);
    }

    original.restore(before);
    assertArrayEquals(encoded, original.encode(), "snapshot/restore remains byte-exact");
    assertThrows(IllegalArgumentException.class, () -> original.atEpochBoundary(-1L));
  }

  @Test
  void exactUpdateStateRestoreValidatesScalarsAndDefensivelyCopiesMaps() {
    ParamsUpdate paramsUpdate = paramsUpdate(Map.of(0, uint(99L)));
    Map<String, ParamsUpdate> proposals = new LinkedHashMap<>();
    Map<String, ParamsUpdate> futureProposals = new LinkedHashMap<>();
    proposals.put("aa", paramsUpdate);
    futureProposals.put("bb", paramsUpdate);

    PreConwayUpdateState restored =
        PreConwayStateFixture.restore(60L, 2L, proposals, futureProposals);
    proposals.clear();
    futureProposals.clear();

    assertAll(
        () -> assertEquals(Map.of("aa", paramsUpdate), restored.proposals()),
        () -> assertEquals(Map.of("bb", paramsUpdate), restored.futureProposals()),
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () -> PreConwayStateFixture.restore(0L, 2L, Map.of(), Map.of())),
        () ->
            assertThrows(
                IllegalArgumentException.class,
                () -> PreConwayStateFixture.restore(60L, 0L, Map.of(), Map.of())),
        () ->
            assertThrows(
                NullPointerException.class,
                () -> PreConwayStateFixture.restore(60L, 2L, null, Map.of())),
        () ->
            assertThrows(
                NullPointerException.class,
                () -> PreConwayStateFixture.restore(60L, 2L, Map.of(), null)));
  }

  @Test
  void corruptInputIsRejected() {
    byte[] encoded = seed().encode();
    byte[] truncated = Arrays.copyOf(encoded, encoded.length - 1);
    assertThrows(RuntimeException.class, () -> LedgerAccountingPreConwayState.decode(truncated));
  }

  @Test
  void trailingDataIsRejected() {
    byte[] encoded = seed().encode();
    byte[] trailing = Arrays.copyOf(encoded, encoded.length + 1);
    trailing[trailing.length - 1] = 0;
    assertThrows(
        IllegalStateException.class, () -> LedgerAccountingPreConwayState.decode(trailing));
  }

  @Test
  void unknownVersionIsRejected() {
    byte[] unknownVersion = seed().encode();
    CborReader reader = new CborReader(MemorySegment.ofArray(unknownVersion));
    reader.readArrayHeader();
    reader.readTextString();
    int versionOffset = Math.toIntExact(reader.position());
    unknownVersion[versionOffset] = 2;

    IllegalStateException failure =
        assertThrows(
            IllegalStateException.class,
            () -> LedgerAccountingPreConwayState.decode(unknownVersion));
    assertEquals("unsupported pre-Conway accounting state version: 2", failure.getMessage());
  }

  private static LedgerAccountingPreConwayState seed() {
    return PreConwayFoldFixture.seed(
        shelleySeed(),
        10L,
        Ratio.of(1L, 2L),
        2L,
        alonzo(),
        conway(),
        new LedgerAccountingPreConwayState.EpochSchedule(0L, 0L, 1_000L, 1_000L),
        AA,
        BB,
        CC,
        DD);
  }

  private static AlonzoGenesisParams alonzo() {
    return new AlonzoGenesisParams(
        34_482L,
        HardForkPParams.emptyCostModels(),
        Ratio.of(577L, 10_000L),
        Ratio.of(721L, 10_000_000L),
        10_000_000L,
        10_000_000_000L,
        50_000_000L,
        40_000_000_000L,
        5_000L,
        150L,
        3L);
  }

  private static ConwayGenesisParams conway() {
    List<Ratio> pool =
        List.of(Ratio.ZERO, Ratio.of(1L, 2L), Ratio.of(1L, 2L), Ratio.of(1L, 2L), Ratio.of(1L, 2L));
    List<Ratio> drep =
        List.of(
            Ratio.ZERO,
            Ratio.of(1L, 2L),
            Ratio.of(1L, 2L),
            Ratio.of(1L, 2L),
            Ratio.of(1L, 2L),
            Ratio.of(1L, 2L),
            Ratio.of(1L, 2L),
            Ratio.of(1L, 2L),
            Ratio.of(1L, 2L),
            Ratio.of(1L, 2L));
    return new ConwayGenesisParams(pool, drep, 0L, 365L, 30L, 100_000_000_000L, 500_000_000L, 20L);
  }

  private static byte[] shelleySeed() {
    CborWriter writer = new CborWriter(128).writeArrayHeader(18);
    writer.writeUInt(44L);
    writer.writeUInt(155_381L);
    writer.writeUInt(65_536L);
    writer.writeUInt(16_384L);
    writer.writeUInt(1_100L);
    writer.writeUInt(2_000_000L);
    writer.writeUInt(500_000_000L);
    writer.writeUInt(18L);
    writer.writeUInt(150L);
    writeRational(writer, Ratio.of(3L, 10L));
    writeRational(writer, Ratio.of(3L, 1_000L));
    writeRational(writer, Ratio.of(1L, 5L));
    writeRational(writer, Ratio.ONE);
    writer.writeArrayHeader(1).writeUInt(0L);
    writer.writeUInt(2L);
    writer.writeUInt(0L);
    writer.writeUInt(1_000_000L);
    writer.writeUInt(340_000_000L);
    return writer.toByteArray();
  }

  private static void writeRational(CborWriter writer, Ratio ratio) {
    writer
        .writeTag(30L)
        .writeArrayHeader(2)
        .writeInteger(ratio.numerator())
        .writeInteger(ratio.denominator());
  }

  private static byte[] uint(long value) {
    return new CborWriter().writeUInt(value).toByteArray();
  }

  private static ParamsUpdate paramsUpdate(Map<Integer, byte[]> fields) {
    CborWriter writer = new CborWriter().writeMapHeader(fields.size());
    for (Map.Entry<Integer, byte[]> field : new TreeMap<>(fields).entrySet()) {
      writer.writeUInt(field.getKey()).writeEncoded(field.getValue());
    }
    return UpdateProposals.decodeParamsUpdate(writer.toByteArray());
  }

  private static Update update(long targetEpoch, ParamsUpdate paramsUpdate, String... genesisKeys) {
    Map<String, ParamsUpdate> proposals = new LinkedHashMap<>();
    for (String genesisKey : genesisKeys) {
      proposals.put(genesisKey, paramsUpdate);
    }
    return new Update(proposals, targetEpoch);
  }
}
