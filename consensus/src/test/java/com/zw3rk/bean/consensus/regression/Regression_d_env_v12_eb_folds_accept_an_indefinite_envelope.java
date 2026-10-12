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
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.runtime.StandaloneTxEnvelope;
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
 * V12 of reports/ENV-SECURITY.md (WS71): a Leios EB closure entry in an indefinite-length envelope.
 *
 * <p>Upstream voters decode closure txs with {@code decodeFullAnnotator ... decCBOR} (consensus
 * {@code 27fa649f}, {@code Shelley/Ledger/Leios.hs:137-140}), which is {@code decodeDijkstraTopTx}
 * (cardano-ledger {@code d93c6546}, {@code Dijkstra/Tx.hs:146-163}): {@code decodeRecordNamed}
 * accepts an indefinite record that ends on the break. The reference hash binds the exact bytes
 * ({@code LeiosDemoTypes.hs:985-987}), so the entry must be folded verbatim, never re-encoded.
 *
 * <p>Before the fix the three EB folds split on these bytes: governance folded the proposal ({@code
 * StandaloneTxEnvelope}), while the UTxO fold and the σ fold ({@code ConwayTx.decodeTransaction})
 * skipped the transaction. The inputs stayed unspent in bean's UTxO view.
 */
final class Regression_d_env_v12_eb_folds_accept_an_indefinite_envelope {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** Body with one input (UTxO tombstone) and one InfoAction proposal (governance table). */
  private static byte[] body() {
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
        .writeArrayHeader(1)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeText("u") // anchor url: Url is text (BaseTypes.hs:679-686)
        .writeBytes(filled(32, 2))
        .toByteArray();
  }

  private static final byte[] WITS = new CborWriter().writeMapHeader(0).toByteArray();

  /** S3 {@code 9f B W true null ff} or S4 {@code 9f B W null ff}. */
  private static byte[] indefinite(byte[] body, Boolean flag) {
    CborWriter w = new CborWriter().beginIndefiniteArray().writeEncoded(body).writeEncoded(WITS);
    if (flag != null) {
      w.writeBool(flag);
    }
    return w.writeNull().writeBreak().toByteArray();
  }

  /** S1 {@code 84 B W true null}: the control every fold already accepts. */
  private static byte[] definite(byte[] body) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(WITS)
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

  /** Runs one closure entry through the three EB folds, the way the live sinks do. */
  private static void assertAllThreeFoldsApply(String label, byte[] entry, long slot) {
    byte[] block = emptyConwayBlock(slot);

    GovernanceTracker gov = new GovernanceTracker();
    gov.applyCertifiedBlock(point(slot), block, List.of(entry));

    LedgerStateTracker sigma = new LedgerStateTracker();
    sigma.applyBlock(point(slot), block, List.of(entry));

    ConwayBlockBody empty = ConwayShapedBody.of(BlockView.decode(block));
    Map<UtxoKey, UtxoLookup> utxo = UtxoBlockDiff.of(empty, List.of(entry));

    assertAll(
        label,
        () -> assertEquals(1, gov.govState().tabledCount(), "governance tables the proposal"),
        () ->
            assertEquals(
                0, sigma.sigmaFoldCensus().total(), "σ folds the entry instead of counting a drop"),
        () ->
            assertTrue(
                UtxoLookup.TOMBSTONE.equals(utxo.get(new UtxoKey(filled(32, 0x11), 0))),
                "the UTxO fold spends the entry's input, got " + utxo.keySet()));
  }

  @Test
  void control_aDefiniteEnvelopeIsFoldedByAllThreeFolds() {
    assertAllThreeFoldsApply("S1 84 B W true null", definite(body()), 60L);
  }

  @Test
  void v12_anIndefiniteEnvelopeWithTheFlagIsFoldedByAllThreeFolds() {
    assertAllThreeFoldsApply("S3 9f B W true null ff", indefinite(body(), true), 61L);
  }

  @Test
  void v12_anIndefiniteEnvelopeWithoutTheFlagIsFoldedByAllThreeFolds() {
    assertAllThreeFoldsApply("S4 9f B W null ff", indefinite(body(), null), 62L);
  }

  @Test
  void c4_theFoldsReadTheClosureBytesVerbatim() {
    // C4: the EB reference hash binds the exact bytes, so the fold must not need a canonical form.
    // The body it names is the verbatim first item of the envelope.
    byte[] s3 = indefinite(body(), true);
    byte[] before = s3.clone();
    assertTrue(Arrays.equals(body(), StandaloneTxEnvelope.open(s3).rawBody()));
    assertAllThreeFoldsApply("S3 verbatim", s3, 63L);
    assertTrue(Arrays.equals(before, s3), "the closure entry bytes are untouched");
  }

  @Test
  void c6_anIndefiniteEnvelopeWithIsValidFalseIsSkippedByAllThreeFolds() {
    // S5 in a Dijkstra closure: decodeDijkstraTopTx fails "Value `false` not allowed"
    // (Dijkstra/Tx.hs:156 at d93c6546). No fold may apply it, not even as collateral.
    byte[] s5 = indefinite(body(), false);
    byte[] block = emptyConwayBlock(64L);
    GovernanceTracker gov = new GovernanceTracker();
    gov.applyCertifiedBlock(point(64L), block, List.of(s5));
    ConwayBlockBody empty = ConwayShapedBody.of(BlockView.decode(block));
    Map<UtxoKey, UtxoLookup> utxo = UtxoBlockDiff.of(empty, List.of(s5));
    LedgerStateTracker sigma = new LedgerStateTracker();
    sigma.applyBlock(point(64L), block, List.of(s5));
    assertAll(
        () -> assertEquals(0, gov.govState().tabledCount(), "governance skips S5"),
        () -> assertTrue(utxo.isEmpty(), "UTxO skips S5, got " + utxo.keySet()),
        () -> assertTrue(sigma.sigmaFoldCensus().total() >= 1, "σ counts S5 as a drop"));
  }
}
