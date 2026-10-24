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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * NDC-4: {@link SnapshotGovStateLoader#decodeConstitutionGuardrails} reads the enacted
 * constitution's guardrails script from {@code ConwayGovState} idx 2, {@code Constitution =
 * [anchor, nullable scripthash]} ({@code encodeNullStrictMaybe}; cardano-ledger {@code a8202cd7f3},
 * {@code eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:1040-1053}).
 */
final class SnapshotGovStateConstitutionTest {

  private static final byte[] SCRIPT = filled(28, 0xC3);

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  /** A gov state whose idx 0 and 1 are empty containers and idx 2 is {@code constitution}. */
  private static byte[] govState(CborWriter constitution) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(3);
    w.writeArrayHeader(0); // proposals
    w.writeArrayHeader(0); // committee
    return concat(w.toByteArray(), constitution.toByteArray());
  }

  private static byte[] concat(byte[] a, byte[] b) {
    byte[] out = Arrays.copyOf(a, a.length + b.length);
    System.arraycopy(b, 0, out, a.length, b.length);
    return out;
  }

  private static CborWriter constitution(byte[] scriptOrNull) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2);
    w.writeArrayHeader(2).writeText("https://c.example").writeBytes(filled(32, 0x11)); // anchor
    if (scriptOrNull == null) {
      w.writeNull();
    } else {
      w.writeBytes(scriptOrNull);
    }
    return w;
  }

  /** (+) A constitution with a guardrails script. */
  @Test
  void aConstitutionWithAScriptYieldsIt() {
    Optional<byte[]> script =
        SnapshotGovStateLoader.decodeConstitutionGuardrails(govState(constitution(SCRIPT)));
    assertArrayEquals(SCRIPT, script.orElseThrow());
  }

  /** (+) A constitution with a nil script: none, which is a known answer. */
  @Test
  void aConstitutionWithNilYieldsNone() {
    assertEquals(
        Optional.empty(),
        SnapshotGovStateLoader.decodeConstitutionGuardrails(govState(constitution(null))));
  }

  /** (-) A gov state too short to hold a constitution is an error, never "none". */
  @Test
  void aGovStateWithoutAConstitutionIsRefused() {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2);
    w.writeArrayHeader(0);
    w.writeArrayHeader(0);
    assertThrows(
        IllegalArgumentException.class,
        () -> SnapshotGovStateLoader.decodeConstitutionGuardrails(w.toByteArray()));
  }

  /** (-) A constitution that is not a two-element array is an error. */
  @Test
  void aMalformedConstitutionIsRefused() {
    CborWriter bad = new CborWriter();
    bad.writeArrayHeader(1);
    bad.writeNull();
    IllegalArgumentException refused =
        assertThrows(
            IllegalArgumentException.class,
            () -> SnapshotGovStateLoader.decodeConstitutionGuardrails(govState(bad)));
    assertTrue(refused.getMessage().contains("two-element"), refused.getMessage());
  }
}
