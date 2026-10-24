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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.ledger.conway.api.LedgerApplyTxErrorDecoder;
import java.io.ByteArrayOutputStream;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * NDC-2: {@code MalformedReferenceScripts} is UTXOW Sum 17 ({@code Conway/Rules/Utxow.hs:255,282}
 * at cardano-ledger {@code a8202cd7f3}; {@code :267,294} at {@code
 * cardano-ledger-conway-1.22.1.0}), a variant of its own beside {@code MalformedScriptWitnesses}
 * (Sum 16). Both codec trees (Conway era 6, Dijkstra era 7) and the public decoder carry it; Sum 16
 * is unchanged.
 */
final class Regression_ndc2_utxow_sum17_round_trip {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.writeBytes(p);
    }
    return out.toByteArray();
  }

  /** {@code [[era, [[1, [utxowTag, 258([h1, h2])]]]]]}, hashes written in ascending order. */
  private static byte[] golden(int era, int utxowTag, byte[] low, byte[] high) {
    return concat(
        new byte[] {
          (byte) 0x81, // encodeEitherMismatch [Right]
          (byte) 0x82, // encodeNS [eraIndex, applyTxErr]
          (byte) era,
          (byte) 0x81, // ApplyTxError, one failure
          (byte) 0x82,
          (byte) 0x01, // ConwayUtxowFailure (LEDGER tag 1)
          (byte) 0x82,
          (byte) utxowTag, // [utxowTag, NonEmptySet ScriptHash]
          (byte) 0xd9,
          (byte) 0x01,
          (byte) 0x02, // tag 258
          (byte) 0x82, // two elements
          (byte) 0x58,
          (byte) 0x1c
        },
        low,
        new byte[] {(byte) 0x58, (byte) 0x1c},
        high);
  }

  private static final byte[] LOW = filled(28, 0x01);
  private static final byte[] HIGH = filled(28, 0xF0);

  @Test
  void sum17EncodesAsTheGoldenAndSortsItsHashes() {
    // Hashes given out of order: the NonEmptySet is written in unsigned-lexicographic order.
    byte[] encoded =
        HardForkApplyTxErrCodec.encode(
            new ConwayApplyTxErr.MalformedReferenceScripts(List.of(HIGH, LOW)));
    assertArrayEquals(golden(6, 17, LOW, HIGH), encoded);
  }

  @Test
  void sum16IsUnchanged() {
    byte[] encoded =
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.MalformedScripts(List.of(LOW, HIGH)));
    assertArrayEquals(golden(6, 16, LOW, HIGH), encoded);
  }

  @Test
  void conwayDecodesSum17IntoItsOwnVariantAndSum16IntoTheOther() {
    ConwayApplyTxErr.MalformedReferenceScripts refs =
        assertInstanceOf(
            ConwayApplyTxErr.MalformedReferenceScripts.class,
            HardForkApplyTxErrCodec.decodeFirst(golden(6, 17, LOW, HIGH)).orElseThrow());
    assertEquals(2, refs.scriptHashes().size());
    assertArrayEquals(LOW, refs.scriptHashes().get(0));
    assertArrayEquals(HIGH, refs.scriptHashes().get(1));
    assertInstanceOf(
        ConwayApplyTxErr.MalformedScripts.class,
        HardForkApplyTxErrCodec.decodeFirst(golden(6, 16, LOW, HIGH)).orElseThrow());
  }

  @Test
  void dijkstraRoundTripsBothSums() {
    ConwayApplyTxErr refs = new ConwayApplyTxErr.MalformedReferenceScripts(List.of(LOW, HIGH));
    byte[] encoded = HardForkApplyTxErrCodec.encodeDijkstra(refs);
    assertEquals(HardForkApplyTxErrCodec.DIJKSTRA_ERA_INDEX, encoded[2]);
    ConwayApplyTxErr.MalformedReferenceScripts back =
        assertInstanceOf(
            ConwayApplyTxErr.MalformedReferenceScripts.class,
            HardForkApplyTxErrCodec.decodeFirst(encoded).orElseThrow());
    assertArrayEquals(LOW, back.scriptHashes().get(0));
    assertInstanceOf(
        ConwayApplyTxErr.MalformedScripts.class,
        HardForkApplyTxErrCodec.decodeFirst(
                HardForkApplyTxErrCodec.encodeDijkstra(
                    new ConwayApplyTxErr.MalformedScripts(List.of(LOW, HIGH))))
            .orElseThrow());
  }

  @Test
  void thePublicDecoderMapsBothSums() {
    LedgerApplyTxErrorDecoder.MalformedReferenceScripts refs =
        assertInstanceOf(
            LedgerApplyTxErrorDecoder.MalformedReferenceScripts.class,
            LedgerApplyTxErrorDecoder.decodeFirst(golden(6, 17, LOW, HIGH)).orElseThrow());
    assertArrayEquals(HIGH, refs.scriptHashes().get(1));
    assertInstanceOf(
        LedgerApplyTxErrorDecoder.MalformedScripts.class,
        LedgerApplyTxErrorDecoder.decodeFirst(golden(6, 16, LOW, HIGH)).orElseThrow());
  }
}
