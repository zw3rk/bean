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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.node.relay.MempoolTxProvider;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for #127: {@link MempoolTxProvider} must advertise a transaction's <em>on-wire</em>
 * size in {@code ReplyTxIds}, not the bare inner standalone-tx CBOR length.
 *
 * <p>A tx is served in {@code ReplyTxs} as {@code [eraIndex, #6.24(bstr .cbor tx)]}: the CBOR-in-
 * CBOR (tag&nbsp;24) wrapper adds {@code 2 + {1|2|3|5}} bytes (the tag {@code 0xd818} plus the
 * byte-string length header). A stock cardano-node re-derives that same {@code txWireSize =
 * innerLen + wrapCBORinCBOROverhead innerLen} from the tx it decodes and compares it against the
 * announced size. Announcing the bare inner length under-counts by 3–7 bytes; it stays within the
 * node's 32-byte discrepancy tolerance (so it is not a hard reject), but it is still the wrong
 * value — a peer should see the size it actually receives on the wire.
 *
 * <p>w44 (rc-2026w44 turns on tx-submission V2): the advertised size also counts the 2-byte
 * HardFork era arm {@code [eraIndex, …]}, byte-exact with cardano-node, which advertises the {@code
 * GenTx (HardForkBlock xs)} size (ouroboros-consensus {@code 2416493b} {@code
 * NodeKernel.hs:1117-1123}, {@code HardFork/Combinator/Mempool.hs:342-354}).
 *
 * <p>The expected overhead here is computed inline (independent of the production helper) so the
 * assertion is a genuine cross-check, not a tautology.
 */
final class Regression_127_mempool_provider_advertises_wire_size {

  // A minimal standalone Conway tx (1 dummy input, 1 output, empty witness set), from cardano-cli
  // `transaction build-raw`. ~95 bytes → its inner length is in [24, 255], so the tag-24 wrapper
  // adds exactly 4 bytes (0xd818 = 2, plus a 2-byte 0x58<len> byte-string header).
  private static final byte[] TX =
      HexFormat.of()
          .parseHex(
              "84a300d9010281825820000000000000000000000000000000000000000000000000000000000000"
                  + "000000018182581d601faeec190a498f3f9fe91511c9e76b12c07d7d4f25184d536304397"
                  + "91a000f42400200a0f5f6");

  /**
   * Bytes the tag-24 CBOR-in-CBOR wrapper {@code #6.24(bstr .cbor tx)} adds to a tx of {@code
   * innerLen} bytes — computed independently of the production code: tag {@code 0xd818} (2 bytes)
   * plus the byte-string length header (1/2/3/5 bytes for innerLen ≤ 23 / ≤ 0xff / ≤ 0xffff /
   * else).
   */
  private static long expectedOverhead(long innerLen) {
    long lengthHeader = innerLen <= 23 ? 1 : innerLen <= 0xFF ? 2 : innerLen <= 0xFFFF ? 3 : 5;
    return 2 + lengthHeader;
  }

  @Test
  void advertisesTheTag24WrappedWireSizeNotTheInnerLength() {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    Mempool.Tx tx = Mempool.Tx.decode(TX);
    MempoolTxProvider provider = MempoolTxProvider.unsafeAllowRelaxed(mempool);
    mempool.add(tx);

    List<TxProvider.Entry> entries = provider.entriesFrom(0, 10);
    assertEquals(1, entries.size(), "the single mempool tx is announced");
    TxProvider.Entry entry = entries.get(0);

    long innerLen = entry.tx().length; // the inner standalone CBOR served under the tag-24 wrapper
    long eraArm = 2; // [eraIndex, ...]: array header + small-int era index
    long expectedWireSize = innerLen + expectedOverhead(innerLen) + eraArm;

    assertEquals(
        expectedWireSize,
        entry.size(),
        "provider must advertise the HardFork GenTx size (era arm + tag-24 wrapper + tx), not the"
            + " inner CBOR length");
    assertTrue(
        entry.size() > innerLen,
        "the wire size strictly exceeds the inner length by the CBOR-in-CBOR overhead");
  }
}
