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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import org.junit.jupiter.api.Test;

/**
 * LF2, step 7 (gate G2 of the Leios flag), as released by cardano-node 12.0.0: the header
 * validator tries the Conway reader and then the Dijkstra reader on every header in every
 * process — PV12/Dijkstra is released ({@code #6822}), so a header only the Dijkstra reader takes
 * (the Leios outer form {@code 9f ff body sig}) is well-formed here, flag or none; a Conway
 * header is well-formed either way, as before.
 *
 * <p>The rule: a node whose ledger is in Conway refuses a header of another era
 * (ouroboros-consensus {@code release-ouroboros-consensus-3.0.1.0} {@code
 * Ouroboros/Consensus/HardFork/Combinator/Ledger.hs:336-354}, {@code HardForkEnvelopeErrWrongEra};
 * {@code Protocol.hs:288-311}, {@code HardForkValidationErrWrongEra}), and without {@code
 * ExperimentalHardForksEnabled} it never leaves Conway, whose window ends at major 11 in both
 * ledger trees (cardano-ledger {@code a8202cd7f3} {@code
 * libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:127-141}; {@code
 * cardano-ledger-conway-1.22.1.0} {@code :126-140}).
 */
final class Regression_lf2_header_validator_reads_conway_only_without_leios {

  private static byte[] bstr(int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (i + 1);
    }
    return new CborWriter().writeBytes(a).toByteArray();
  }

  private static byte[] uint(long v) {
    return new CborWriter().writeUInt(v).toByteArray();
  }

  private static byte[] arrayOf(byte[]... items) {
    CborWriter w = new CborWriter().writeArrayHeader(items.length);
    for (byte[] i : items) {
      w.writeEncoded(i);
    }
    return w.toByteArray();
  }

  private static byte[] headerBody() {
    return arrayOf(
        uint(1),
        uint(5000),
        bstr(32),
        bstr(32),
        bstr(32),
        arrayOf(bstr(64), bstr(80)),
        uint(4),
        bstr(32),
        arrayOf(bstr(32), uint(0), uint(0), bstr(64)),
        arrayOf(uint(12), uint(0)));
  }

  /** The Leios consensus outer form {@code 9f ff header_body body_signature}. */
  private static byte[] breakFirstHeader() {
    return new CborWriter()
        .writeEncoded(new byte[] {(byte) 0x9f, (byte) 0xff})
        .writeEncoded(headerBody())
        .writeEncoded(bstr(448))
        .toByteArray();
  }

  /** (+) Since 12.0.0 (#6822) the Dijkstra header form is well-formed flag or none. */
  @Test
  void theDijkstraFormIsWellFormed() {
    assertTrue(HeaderValidator.isWellFormed(breakFirstHeader()));
  }

  /** (+) A definite (Conway) header is well-formed either way, as before. */
  @Test
  void aConwayHeaderIsAlwaysWellFormed() {
    assertTrue(HeaderValidator.isWellFormed(arrayOf(headerBody(), bstr(448))));
  }
}
