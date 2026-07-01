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
package com.zw3rk.bean.network.protocols.txsubmission2.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Regression for #127: {@link TxSubmission2#txWireSize} must equal, byte-for-byte, the number of
 * bytes a transaction occupies on the wire when served in {@code ReplyTxs} as {@code #6.24(bstr
 * .cbor tx)} — the CBOR-in-CBOR (tag&nbsp;24) wrapper. This is the value a provider advertises in
 * {@code ReplyTxIds}, and exactly the {@code txWireSize} a stock cardano-node re-derives from the
 * tx it decodes (cardano-ledger shelley {@code API/Mempool.hs} {@code wrapCBORinCBOROverhead}).
 *
 * <p>Ground truth is the real {@link CborWriter} that the codec itself uses ({@code
 * writeCborInCbor} → tag {@code 0xd818} + a canonical byte-string length header), so the analytic
 * {@code txWireSize} is cross-checked against actual encoded bytes rather than a re-statement of
 * its own formula.
 */
final class Regression_127_txsub_advertised_wire_size {

  /**
   * Boundary-covering inner tx lengths: a genuinely small tx (&lt; 24 → 1-byte length header), each
   * length-header boundary (23/24, 255/256, 65535/65536), and a large tx (&gt; 65535 → 5-byte
   * header). Each drives a distinct {@code wrapCBORinCBOROverhead} branch: 3, 4, 5, or 7 bytes.
   */
  @ParameterizedTest
  @ValueSource(ints = {0, 1, 10, 23, 24, 100, 255, 256, 1000, 65535, 65536, 70000})
  void txWireSizeMatchesTheTag24WrappedByteLengthExactly(int innerLen) {
    byte[] tx = new byte[innerLen];

    // The exact bytes the tx contributes to a ReplyTxs arm: #6.24(bstr .cbor tx), produced by the
    // same encoder the codec uses. This is the byte-for-byte ground truth for txWireSize.
    long wrappedBytes = new CborWriter().writeCborInCbor(tx).size();

    assertEquals(
        wrappedBytes,
        TxSubmission2.txWireSize(innerLen),
        "txWireSize must equal the tag-24-wrapped on-wire length exactly");
    assertEquals(
        wrappedBytes - innerLen,
        TxSubmission2.wrapCBORinCBOROverhead(innerLen),
        "wrapCBORinCBOROverhead must equal the wrapper bytes exactly");
    assertTrue(
        TxSubmission2.txWireSize(innerLen) > innerLen,
        "the wire size strictly exceeds the inner length (never under-advertise)");
  }

  /** The overhead is the documented {@code 2 + {1|2|3|5}} per canonical length-header size. */
  @Test
  void overheadPerLengthHeaderBranch() {
    assertEquals(3, TxSubmission2.wrapCBORinCBOROverhead(0)); // 1-byte header
    assertEquals(3, TxSubmission2.wrapCBORinCBOROverhead(23)); // 1-byte header (0x17 boundary)
    assertEquals(4, TxSubmission2.wrapCBORinCBOROverhead(24)); // 2-byte header (0x18)
    assertEquals(4, TxSubmission2.wrapCBORinCBOROverhead(255)); // 2-byte header (0xff boundary)
    assertEquals(5, TxSubmission2.wrapCBORinCBOROverhead(256)); // 3-byte header (0x19)
    assertEquals(5, TxSubmission2.wrapCBORinCBOROverhead(65535)); // 3-byte header (0xffff boundary)
    assertEquals(7, TxSubmission2.wrapCBORinCBOROverhead(65536)); // 5-byte header (0x1a)
  }

  /**
   * End-to-end: the per-tx growth of a real {@code ReplyTxs} message is the HardFork era arm plus
   * {@code txWireSize}. Documents precisely what is / isn't counted — the {@code [eraIndex, …]}
   * telescope wrapper is a separate layer the advertised size (correctly) excludes.
   */
  @Test
  void replyTxsArmGrowthIsEraArmPlusTxWireSize() {
    for (int innerLen : new int[] {10, 70000}) { // a small tx and a large tx
      byte[] tx = new byte[innerLen];
      byte[] zero =
          TxSubmission2.encode(
              new TxSubmission2Message.ReplyTxs(List.of()), TxSubmission2.CONWAY_ERA);
      byte[] one =
          TxSubmission2.encode(
              new TxSubmission2Message.ReplyTxs(List.of(tx)), TxSubmission2.CONWAY_ERA);
      long perTxArm = one.length - zero.length;

      // The era arm is `[eraIndex, …]`: a 2-element array header + the era uint (both encoded by
      // the
      // same writer the codec uses), measured here rather than hard-coded.
      long eraArm = new CborWriter().writeArrayHeader(2).writeUInt(TxSubmission2.CONWAY_ERA).size();

      assertEquals(
          eraArm + TxSubmission2.txWireSize(innerLen),
          perTxArm,
          "ReplyTxs arm = era arm + txWireSize; the advertised txWireSize excludes the era arm");
    }
  }
}
