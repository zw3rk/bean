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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Recognition of the Dijkstra witness-set novelties the reused Conway decoder cannot type ({@link
 * DijkstraWitnessSet#recognise}): the {@code script_require_guard} native arm ({@code [6,
 * credential]}) and the {@code guarding} redeemer (redeemer_tag 6). A plain Conway-shaped witness
 * set is recognised as {@link DijkstraWitnessSet.Novelty#NONE}.
 */
final class DijkstraWitnessSetTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void recognisesPlainConwayWitnessSetAsNone() {
    // {0: [[vkey, signature]]} — a vkey-only Conway witness set. No Dijkstra novelty.
    byte[] ws =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x01))
            .writeBytes(filled(64, 0x02))
            .toByteArray();
    assertEquals(DijkstraWitnessSet.Novelty.NONE, DijkstraWitnessSet.recognise(ws));
  }

  @Test
  void recognisesNativeScriptRequireGuardArm() {
    // {1: [ [6, [1, script_hash]] ]} — a native_scripts list whose sole script is the Dijkstra
    // script_require_guard arm (tag 6). Conway's NativeScriptDecoder rejects tag 6; recognition
    // names it.
    byte[] guardScript =
        new CborWriter()
            .writeArrayHeader(2) // script_require_guard = [6, credential]
            .writeUInt(6)
            .writeArrayHeader(2) // credential = [1, script_hash]
            .writeUInt(1)
            .writeBytes(filled(28, 0xAA))
            .toByteArray();
    byte[] ws =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(guardScript)
            .toByteArray();
    assertEquals(DijkstraWitnessSet.Novelty.SCRIPT_REQUIRE_GUARD, DijkstraWitnessSet.recognise(ws));
  }

  @Test
  void recognisesNativeScriptRequireGuardNestedUnderScriptAll() {
    // The guard arm nested inside a script_all: {1: [ [1, [ [0, kh], [6, cred] ]] ]}. The scan must
    // descend the container and still find the tag-6 arm.
    byte[] scriptAll =
        new CborWriter()
            .writeArrayHeader(2) // script_all = [1, [* native_script]]
            .writeUInt(1)
            .writeArrayHeader(2)
            .writeArrayHeader(2) // script_pubkey = [0, addr_keyhash]
            .writeUInt(0)
            .writeBytes(filled(28, 0xBB))
            .writeArrayHeader(2) // script_require_guard = [6, credential]
            .writeUInt(6)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(filled(28, 0xCC))
            .toByteArray();
    byte[] ws =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(scriptAll)
            .toByteArray();
    assertEquals(DijkstraWitnessSet.Novelty.SCRIPT_REQUIRE_GUARD, DijkstraWitnessSet.recognise(ws));
  }

  @Test
  void recognisesGuardingRedeemer() {
    // {5: { [6, 0] => [data, [mem, steps]] }} — a Conway-map-form redeemers witness whose key tag
    // is
    // 6 (guarding). Conway's redeemer decoder rejects tag 6; recognition names it (Plutus guard).
    byte[] ws =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(5)
            .writeMapHeader(1)
            .writeArrayHeader(2) // [tag, index]
            .writeUInt(6) // guarding
            .writeUInt(0)
            .writeArrayHeader(2) // [data, ex_units]
            .writeUInt(0) // data (plutus_data placeholder)
            .writeArrayHeader(2) // ex_units [mem, steps]
            .writeUInt(1000)
            .writeUInt(2000)
            .toByteArray();
    assertEquals(DijkstraWitnessSet.Novelty.GUARDING_REDEEMER, DijkstraWitnessSet.recognise(ws));
  }

  @Test
  void guardingRedeemerTakesPrecedenceOverRequireGuardArm() {
    // A witness set carrying BOTH a script_require_guard native arm and a guarding redeemer is
    // classified as the guarding redeemer (Plutus, the stronger phase-2 deferral).
    byte[] guardScript =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(6)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeBytes(filled(28, 0xAA))
            .toByteArray();
    byte[] ws =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(1) // native_scripts with a require_guard arm
            .writeArrayHeader(1)
            .writeEncoded(guardScript)
            .writeUInt(5) // redeemers with a guarding tag
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(6)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeUInt(1)
            .toByteArray();
    assertEquals(DijkstraWitnessSet.Novelty.GUARDING_REDEEMER, DijkstraWitnessSet.recognise(ws));
  }

  @Test
  void plutusV3WitnessSetHasNoDijkstraNovelty() {
    // At the pinned CDDL (@ PinnedCddl#COMMIT) the transaction_witness_set carries the SAME keys as
    // Conway (0-7) — there is NO key 8 for plutus_v4_script. A plutus_v3_script (key 7) witness set
    // is therefore a plain Conway-typeable witness set with no Dijkstra novelty. (A
    // plutus_v4_script
    // appears only in the `script` rule's arm 4 — a reference script or aux-data script — both of
    // which phase-1 defers; it never appears in the witness set at this commit.) This pins that the
    // reused Conway witness decode is byte-correct for Dijkstra and recognition stays NONE.
    byte[] ws =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(7) // plutus_v3_script (set)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeBytes(filled(16, 0x4d)) // an opaque plutus script blob
            .toByteArray();
    assertEquals(DijkstraWitnessSet.Novelty.NONE, DijkstraWitnessSet.recognise(ws));
  }

  // ---- T138: byte-string size without materialising indefinite chunks ----

  /** An indefinite-length byte string ({@code 0x5F} … chunks … {@code 0xFF}). */
  private static byte[] indefinite(byte[]... chunks) {
    CborWriter w = new CborWriter().writeEncoded(new byte[] {(byte) 0x5F});
    for (byte[] c : chunks) {
      w.writeBytes(c);
    }
    return w.writeEncoded(new byte[] {(byte) 0xFF}).toByteArray();
  }

  private static long byteStringSize(byte[] wire) {
    CborReader r = new CborReader(MemorySegment.ofArray(wire));
    long size = DijkstraWitnessSet.byteStringSize(r);
    assertFalse(r.hasRemaining(), "exactly one item is consumed");
    return size;
  }

  @Test
  void byteStringSizeReadsDefiniteLength() {
    assertEquals(28L, byteStringSize(new CborWriter().writeBytes(filled(28, 0xAA)).toByteArray()));
    assertEquals(0L, byteStringSize(new CborWriter().writeBytes(new byte[0]).toByteArray()));
  }

  @Test
  void byteStringSizeSumsIndefiniteChunks() {
    // Two chunks plus an empty chunk: 10 + 0 + 18 = 28, the guard credential hash size.
    assertEquals(28L, byteStringSize(indefinite(filled(10, 0xAA), new byte[0], filled(18, 0xBB))));
    // An empty indefinite string is zero bytes.
    assertEquals(0L, byteStringSize(indefinite()));
  }

  @Test
  void byteStringSizeRefusesMalformedByteStrings() {
    // A nested indefinite chunk is refused, exactly as readByteString refuses it.
    byte[] nested =
        new CborWriter()
            .writeEncoded(new byte[] {(byte) 0x5F})
            .writeEncoded(indefinite(filled(2, 0xAA)))
            .writeEncoded(new byte[] {(byte) 0xFF})
            .toByteArray();
    assertThrows(
        CborException.class, () -> byteStringSize(nested), "nested indefinite chunk refuses");
    // A text chunk is refused.
    byte[] textChunk =
        new CborWriter()
            .writeEncoded(new byte[] {(byte) 0x5F})
            .writeText("abc")
            .writeEncoded(new byte[] {(byte) 0xFF})
            .toByteArray();
    assertThrows(CborException.class, () -> byteStringSize(textChunk), "text chunk refuses");
    // A truncated indefinite string (no break) is refused.
    byte[] truncated =
        new CborWriter()
            .writeEncoded(new byte[] {(byte) 0x5F})
            .writeBytes(filled(2, 0xAA))
            .toByteArray();
    assertThrows(CborException.class, () -> byteStringSize(truncated), "truncated refuses");
    // A non-byte-string item is refused, as before.
    assertThrows(
        CborException.class,
        () -> byteStringSize(new CborWriter().writeUInt(28).toByteArray()),
        "a uint is not a byte string");
    // Empty input is refused, as before.
    assertThrows(CborException.class, () -> byteStringSize(new byte[0]), "empty input refuses");
  }
}
