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
package com.zw3rk.bean.ledger.dijkstra;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ForecastHorizon;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * The rc-2026w50 audit readiness surface. #6326 (definite-length-only bytestring decoders) is
 * reverted for W50 and expected back at W51 / node 11.3; no W50/W51 enum constant exists yet (the
 * class doc of {@link LeiosPrototype} says why), so readiness is the {@link
 * LeiosPrototype#acceptsIndefiniteByteStrings()} switch plus the refusal logic it gates, exercised
 * here through its boolean form. #6350's {@code OutsideForecast} predicate fires exactly when a
 * redeemer-bearing level's validity end lies at or past the forecast horizon. Musashi behavior is
 * unchanged throughout: chunked strings still decode under W42/W49.
 */
final class W50W51ReadinessTest {

  private static byte[] filled(int n, int value) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) value);
    return out;
  }

  /** An indefinite-length byte string ({@code 0x5F} … chunks … {@code 0xFF}). */
  private static byte[] indefinite(byte[]... chunks) {
    CborWriter w = new CborWriter().writeEncoded(new byte[] {(byte) 0x5F});
    for (byte[] c : chunks) {
      w.writeBytes(c);
    }
    return w.writeEncoded(new byte[] {(byte) 0xFF}).toByteArray();
  }

  @Test
  void everyCurrentGenerationAcceptsIndefiniteByteStrings() {
    // Musashi through W49 is unchanged: chunked strings still decode.
    assertTrue(LeiosPrototype.NONE.acceptsIndefiniteByteStrings());
    assertTrue(LeiosPrototype.W42.acceptsIndefiniteByteStrings());
    assertTrue(LeiosPrototype.W49.acceptsIndefiniteByteStrings());
  }

  @Test
  void w51RefusesIndefiniteByteStrings() {
    // The #6326 flip: !atLeast(W51). W49 stays true (asserted above); W51 is false.
    assertFalse(LeiosPrototype.W51.acceptsIndefiniteByteStrings());
    byte[] wire = indefinite(filled(10, 0xAA), filled(18, 0xBB));
    assertThrows(
        CborException.class,
        () ->
            DijkstraWitnessSet.byteStringSize(
                new CborReader(MemorySegment.ofArray(wire)), LeiosPrototype.W51),
        "0x5f under W51 refuses (#6326)");
    assertEquals(
        28L,
        DijkstraWitnessSet.byteStringSize(
            new CborReader(MemorySegment.ofArray(wire)), LeiosPrototype.W49),
        "the same bytes still decode under W49");
  }

  @Test
  void armedGenerationNamesAndGenesisDetectionAreUnchanged() {
    assertEquals(Optional.of(LeiosPrototype.W49), LeiosPrototype.resolveOverride("w49"));
    assertEquals(Optional.of(LeiosPrototype.W42), LeiosPrototype.resolveOverride("w42"));
    assertEquals(LeiosPrototype.W42, LeiosPrototype.forDijkstraKeyCount(24));
    assertEquals(LeiosPrototype.W49, LeiosPrototype.forDijkstraKeys(24, true));
    assertThrows(
        IllegalArgumentException.class, () -> LeiosPrototype.resolveOverride("w50"));
    // rc-2026w51 (owner decision 2026-12-19): w51 is a valid name; it forces W51 on a W49 key set.
    assertEquals(Optional.of(LeiosPrototype.W51), LeiosPrototype.resolveOverride("w51"));
  }

  @Test
  void byteStringSizeAcceptsIndefiniteTodayAndRefusesItUnderDefiniteOnly() {
    byte[] wire = indefinite(filled(10, 0xAA), filled(18, 0xBB));
    // Musashi through the prototype overload: unchanged.
    assertEquals(
        28L,
        DijkstraWitnessSet.byteStringSize(
            new CborReader(MemorySegment.ofArray(wire)), LeiosPrototype.W49));
    // The #6326 switch in its false position: 0x5f refused before any chunk is read.
    assertThrows(
        CborException.class,
        () ->
            DijkstraWitnessSet.byteStringSize(
                new CborReader(MemorySegment.ofArray(wire)), false),
        "0x5f under definite-only refuses (#6326)");
    // Definite-length strings are accepted under both positions.
    byte[] definite = new CborWriter().writeBytes(filled(28, 0xAA)).toByteArray();
    assertEquals(
        28L,
        DijkstraWitnessSet.byteStringSize(new CborReader(MemorySegment.ofArray(definite)), false));
  }

  @Test
  void plutusV4Key8StillReadsAChunkedScriptUnderW42AndW49() {
    byte[] script = filled(11, 0x5A);
    CborWriter w = new CborWriter();
    w.writeMapHeader(1).writeUInt(8).writeArrayHeader(1).writeEncoded(indefinite(script));
    byte[] witnessSet = w.toByteArray();
    assertEquals(1, DijkstraWitnessSet.plutusV4Scripts(witnessSet, LeiosPrototype.W42).size());
    assertEquals(1, DijkstraWitnessSet.plutusV4Scripts(witnessSet, LeiosPrototype.W49).size());
    assertThrows(
        CborException.class,
        () -> DijkstraWitnessSet.plutusV4Scripts(witnessSet, LeiosPrototype.W51),
        "a chunked V4 script is refused under W51 definite-only decoding (#6326)");
  }

  /** #6350: at the horizon is already outside; no redeemers / no end / no horizon never is. */
  @Test
  void outsideForecastFiresExactlyAtOrPastTheHorizonForRedeemerBearingLevels() {
    ForecastHorizon horizon = ForecastHorizon.ofEndSlot(1000);
    assertFalse(
        DijkstraLedgerValidator.outsideForecast(OptionalLong.of(999), true, horizon),
        "the last translatable slot is inside");
    assertTrue(
        DijkstraLedgerValidator.outsideForecast(OptionalLong.of(1000), true, horizon),
        "the horizon end itself is outside");
    assertTrue(DijkstraLedgerValidator.outsideForecast(OptionalLong.of(1001), true, horizon));
    assertFalse(
        DijkstraLedgerValidator.outsideForecast(OptionalLong.of(1000), false, horizon),
        "no redeemers, no translation needed");
    assertFalse(
        DijkstraLedgerValidator.outsideForecast(OptionalLong.empty(), true, horizon),
        "no validity end, nothing to translate");
    assertFalse(
        DijkstraLedgerValidator.outsideForecast(OptionalLong.of(1000), true, null),
        "no horizon wired, rule unjudged");
    assertTrue(
        DijkstraLedgerValidator.outsideForecast(OptionalLong.of(-1L), true, horizon),
        "an unsigned-bound slot past 2^63 is past any horizon");
  }
}
