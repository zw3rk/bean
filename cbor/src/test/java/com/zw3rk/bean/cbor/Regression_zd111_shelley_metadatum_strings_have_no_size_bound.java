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
package com.zw3rk.bean.cbor;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * ZD111: the 64-byte bound on a metadatum byte string or text is upstream's {@code checkSizes = dv
 * > natVersion @2} (cardano-ledger {@code 9df9f98c}, {@code cardano-ledger-core/.../Metadata.hs:
 * 154-185}, {@code decodeMetadatum}): it binds from decoder version 3 (Allegra), and the Shelley
 * decoder (version 2) reads a string of any length. {@link TxAuxDataGrammar} enforced it at every
 * version.
 */
final class Regression_zd111_shelley_metadatum_strings_have_no_size_bound {

  private static final int SHELLEY = 2;
  private static final int ALLEGRA = 3;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** {@code {1: <item>}}: a metadata map with one label. */
  private static byte[] metadata(byte[] item) {
    return new CborWriter().writeMapHeader(1).writeUInt(1).writeEncoded(item).toByteArray();
  }

  private static void read(byte[] aux, int version) {
    TxAuxDataGrammar.read(new CborReader(MemorySegment.ofArray(aux)), aux, version);
  }

  private static byte[] bytes(int n) {
    return new CborWriter().writeBytes(filled(n, 7)).toByteArray();
  }

  private static byte[] text(int n) {
    return new CborWriter().writeText("a".repeat(n)).toByteArray();
  }

  /** (+) At the Shelley version a 65-byte string, of either kind, reads. */
  @Test
  void shelleyReadsAStringOverSixtyFourBytes() {
    assertDoesNotThrow(() -> read(metadata(bytes(65)), SHELLEY));
    assertDoesNotThrow(() -> read(metadata(text(65)), SHELLEY));
    assertDoesNotThrow(() -> read(metadata(bytes(1000)), SHELLEY));
  }

  /** (−) From the Allegra version on the same strings are refused. */
  @Test
  void allegraAndLaterRefuseAStringOverSixtyFourBytes() {
    for (int version : new int[] {ALLEGRA, 4, 5, 7, 9, 12}) {
      assertThrows(CborException.class, () -> read(metadata(bytes(65)), version), "v" + version);
      assertThrows(CborException.class, () -> read(metadata(text(65)), version), "v" + version);
    }
  }

  /** (+) Sixty-four bytes read at every version. */
  @Test
  void sixtyFourBytesReadAtEveryVersion() {
    for (int version : new int[] {SHELLEY, ALLEGRA, 9, 12}) {
      assertDoesNotThrow(() -> read(metadata(bytes(64)), version), "v" + version);
      assertDoesNotThrow(() -> read(metadata(text(64)), version), "v" + version);
    }
  }
}
