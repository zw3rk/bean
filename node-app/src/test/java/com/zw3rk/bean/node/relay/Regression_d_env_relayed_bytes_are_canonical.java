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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.txsubmission2.TxProvider;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * C3/C6 of reports/ENV-SECURITY.md (WS71): the bytes bean relays over N2N TxSubmission2 for an
 * indefinite-length N2C submission are the canonical upstream encoding, never the submitted
 * envelope.
 *
 * <p>Upstream relays {@code wrapCBORinCBOR toCBOR tx} (consensus {@code
 * Shelley/Ledger/Mempool.hs:259}), with {@code toCBOR = toEraCBOR} and {@code encCBOR =
 * toCBORForMempoolSubmission}: a definite {@code Rec} (cardano-ledger {@code a8202cd7f3}, {@code
 * Alonzo/Tx.hs:489-524}, {@code Encoding/Coders.hs:199}). The advertised size is the HardFork
 * {@code txWireSize} of that re-encoding (w44: era arm included) ({@code Mempool.hs:525}). Relaying
 * the verbatim indefinite bytes (V7) would make every bean peer whose ingest still refuses arity -1
 * raise a protocol violation against the relaying node.
 */
final class Regression_d_env_relayed_bytes_are_canonical {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final byte[] BODY =
      new CborWriter()
          .writeMapHeader(3)
          .writeUInt(0)
          .writeArrayHeader(1)
          .writeArrayHeader(2)
          .writeBytes(filled(32, 0x5A))
          .writeUInt(0)
          .writeUInt(1)
          .writeArrayHeader(1)
          .writeMapHeader(2)
          .writeUInt(0)
          .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
          .writeUInt(1)
          .writeUInt(5_000)
          .writeUInt(2)
          .writeUInt(0)
          .toByteArray();

  private static final byte[] WITS = new CborWriter().writeMapHeader(0).toByteArray();

  /** S3: {@code 9f body wits true null ff}, as an N2C client may submit it. */
  private static final byte[] INDEFINITE =
      new CborWriter()
          .beginIndefiniteArray()
          .writeEncoded(BODY)
          .writeEncoded(WITS)
          .writeBool(true)
          .writeNull()
          .writeBreak()
          .toByteArray();

  private static List<TxProvider.Entry> relayedAfterAnN2cSubmission(boolean dijkstraTip) {
    Mempool mempool = Mempool.witnessesValid(1 << 20);
    if (dijkstraTip) {
      mempool.setDijkstraTip(() -> true);
    }
    assertInstanceOf(
        Mempool.Accepted.class, mempool.admit(INDEFINITE, /* localOrigin= */ true), "admitted");
    return MempoolTxProvider.unsafeAllowRelaxed(mempool).entriesFrom(0, 10);
  }

  @Test
  void c6_anIndefiniteSubmissionIsRelayedInTheCanonicalConwayEncoding() {
    byte[] canonical =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(BODY)
            .writeEncoded(WITS)
            .writeBool(true)
            .writeNull()
            .toByteArray();
    List<TxProvider.Entry> relayed = relayedAfterAnN2cSubmission(false);
    assertEquals(1, relayed.size());
    assertArrayEquals(Blake2b.hash256(BODY), relayed.get(0).txId(), "txid over the body");
    assertArrayEquals(canonical, relayed.get(0).tx(), "the relayed bytes are the re-encoding");
    assertEquals(
        TxSubmission2.advertisedTxSize(canonical.length),
        relayed.get(0).size(),
        "the advertised size is the re-encoding's wire size");
  }

  @Test
  void c6_anIndefiniteSubmissionIsRelayedInTheCanonicalDijkstraEncoding() {
    byte[] canonical =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(BODY)
            .writeEncoded(WITS)
            .writeNull()
            .toByteArray();
    List<TxProvider.Entry> relayed = relayedAfterAnN2cSubmission(true);
    assertEquals(1, relayed.size());
    assertArrayEquals(Blake2b.hash256(BODY), relayed.get(0).txId());
    assertArrayEquals(canonical, relayed.get(0).tx());
    assertEquals(TxSubmission2.advertisedTxSize(canonical.length), relayed.get(0).size());
  }
}
