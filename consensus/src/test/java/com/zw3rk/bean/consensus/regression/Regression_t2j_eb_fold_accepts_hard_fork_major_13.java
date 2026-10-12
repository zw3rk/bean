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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The Leios EB folds decode a closure transaction of a Dijkstra tip through the era-unknown entry
 * {@code ConwayTx.decodeTransaction(byte[])}, whose {@code hard_fork_initiation} bound must be the
 * widest era's (major 13): upstream decodes a Dijkstra transaction with {@code decodeProtVer @era},
 * bound {@code succ (ProtVerHigh DijkstraEra)} = 13 ({@code BaseTypes.hs:253-263}, {@code
 * Procedures.hs:940/:956}, {@code Era.hs:140-141}; the same at {@code d93c6546}). With the Conway
 * bound (12) the sigma fold threw and quarantined forging and admission until restart, and the UTxO
 * fold threw out of {@code UtxoBlockDiff.of}. Major 14 stays refused by the decoder.
 */
final class Regression_t2j_eb_fold_accepts_hard_fork_major_13 {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** Body with one input (UTxO tombstone) and a hard_fork_initiation proposal of {@code major}. */
  private static byte[] body(long major) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x11))
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(20)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(1_000_000L)
        .writeBytes(filled(29, 0xE0))
        .writeArrayHeader(
            3) // hard_fork_initiation = [1, prev_gov_action_id / nil, protocol_version]
        .writeUInt(1)
        .writeNull()
        .writeArrayHeader(2)
        .writeUInt(major)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeText("u")
        .writeBytes(filled(32, 2))
        .toByteArray();
  }

  private static byte[] entry(long major) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body(major))
        .writeEncoded(new CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] praosHeader(long slot) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(slot)
        .writeNull()
        .writeBytes(filled(32, 0xC0))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(0)
        .writeBytes(filled(32, 0x00))
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  /** Empty Conway ranking block, so the only bytes under test are the EB closure. */
  private static byte[] emptyConwayBlock(long slot) {
    byte[] emptyArray = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] emptyMap = new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(7)
        .writeArrayHeader(5)
        .writeEncoded(praosHeader(slot))
        .writeEncoded(emptyArray)
        .writeEncoded(emptyArray)
        .writeEncoded(emptyMap)
        .writeEncoded(emptyArray)
        .toByteArray();
  }

  private static LedgerPoint point(long slot) {
    return new LedgerPoint(slot, filled(32, (int) (slot & 0xFF)));
  }

  @Test
  void majorThirteenIsFoldedByTheSigmaAndUtxoFolds() {
    byte[] e = entry(13);
    byte[] block = emptyConwayBlock(70L);

    LedgerStateTracker sigma = new LedgerStateTracker();
    sigma.applyBlock(point(70L), block, List.of(e));

    ConwayBlockBody empty = ConwayShapedBody.of(BlockView.decode(block));
    Map<UtxoKey, UtxoLookup> utxo = UtxoBlockDiff.of(empty, List.of(e));

    assertAll(
        () -> assertEquals(0, sigma.sigmaFoldCensus().total(), "sigma folds, no counted drop"),
        () -> assertTrue(sigma.sigmaDependentStateReady(), "forging and admission stay ready"),
        () ->
            assertEquals(
                UtxoLookup.TOMBSTONE,
                utxo.get(new UtxoKey(filled(32, 0x11), 0)),
                "the UTxO fold spends the entry's input, got " + utxo.keySet()));
  }

  @Test
  void majorTwelveIsStillFolded() {
    byte[] e = entry(12);
    byte[] block = emptyConwayBlock(71L);
    LedgerStateTracker sigma = new LedgerStateTracker();
    sigma.applyBlock(point(71L), block, List.of(e));
    assertEquals(0, sigma.sigmaFoldCensus().total());
  }

  @Test
  void majorFourteenIsStillRefusedByTheDecoder() {
    byte[] e = entry(14);
    byte[] block = emptyConwayBlock(72L);
    LedgerStateTracker sigma = new LedgerStateTracker();
    sigma.applyBlock(point(72L), block, List.of(e));
    assertTrue(sigma.sigmaFoldCensus().total() >= 1, "sigma counts the refused entry as a drop");
  }
}
