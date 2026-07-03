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

import static org.junit.jupiter.api.Assertions.*;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.node.localclient.UtxoBlockDiff;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression #172-B — the Leios Endorser-Block UTxO fold must accept the <b>standalone-transaction
 * wire form</b> and must never let one un-decodable EB payload tear down the follow loop.
 *
 * <p><b>The bug (proven live on magic-164 "Musashi").</b> Bean followed {@code
 * leios-node.play.dev.cardano.org:3001} and folded each adopted ranking block's fetched
 * Endorser-Block transactions into the UTxO ({@link UtxoBlockDiff#of(ConwayBlockBody, List)} →
 * {@code applyEndorserTx}). That path decoded each EB tx with {@code ConwayTx.decodeBody} — which
 * expects a bare <b>transaction body map</b> (major type 5). But the EB layer diffuses
 * <b>standalone Conway transactions</b> ({@code serialize' tx = [body, witness_set, valid,
 * auxiliary_data]}, a 4-element <b>array</b>, major type 4) — the exact form {@link
 * ConwayTx#decodeTransaction} and {@code LeiosEbTx.inspect} document. So the first EB tx crashed
 * the fold with
 *
 * <pre>com.zw3rk.bean.cbor.CborException: expected major type 5 but found major type 4</pre>
 *
 * and the exception propagated out of {@code NodeFollower.follow}, tearing down the upstream
 * connection. On reconnect the follow resumed at the same still-un-applied block and re-crashed —
 * <b>758 of 786 resets ended after "/ 0 block"</b> in the live log — a crash → 5 s-reconnect →
 * re-crash <b>poison-pill wedge</b>. The tip fell 30-151 s behind wall-clock, so the producer
 * forged on a stale tip and orphaned (ties to #172-A).
 *
 * <p>Worse, the magic-164 prototype injects <em>synthetic load</em> EB payloads that hash-verify
 * against the EB references but do not parse as Conway transactions at all — every one of those
 * also crashed the fold (the CertState/σ fold {@code LedgerStateTracker.applyTxBody} already
 * catches and skips them; only this UTxO fold lacked the guard).
 *
 * <p><b>The fix.</b> {@code UtxoBlockDiff.applyEndorserTx} accepts <b>both</b> shapes — a
 * standalone transaction array (extract its body + honour {@code is_valid}) and a bare body map
 * (our own forge / the #129 vectors) — and {@code UtxoBlockDiff.of} folds each EB tx
 * <b>best-effort</b>: a payload that fails to decode/apply is skipped (logged), never propagated,
 * so one poison tx can no longer wedge the follower. A real EB spend still tombstones its input
 * (the #129 double-spend gap stays closed).
 */
final class Regression_172b_leios_eb_full_tx_wire_form {

  private static byte[] txid(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >>> 8);
    id[31] = (byte) seed;
    return id;
  }

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60; // enterprise, testnet
    java.util.Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  /** A Conway ada-only TxOut {@code {0: address, 1: coin}}. */
  private static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** A minimal valid tx body {@code {0:[[txid,ix]], 1:[out], 2:fee}} spending one input. */
  private static byte[] spendBody(byte[] spendTxid, long spendIx, byte[] out, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(spendTxid)
        .writeUInt(spendIx)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(out)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  /**
   * Wrap a tx body into the standalone-transaction wire form {@code [body, witness_set, valid,
   * auxiliary_data]} — the exact form the Leios EB layer diffuses (a 4-element CBOR array).
   */
  private static byte[] standaloneTx(byte[] body, boolean valid) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body) // transaction_body
        .writeMapHeader(0) // empty transaction_witness_set {}
        .writeBool(valid) // is_valid
        .writeNull() // no auxiliary_data
        .toByteArray();
  }

  private static ConwayBlockBody emptyRb() {
    return new ConwayBlockBody(List.of());
  }

  private static UtxoKey key(byte[] id, long ix) {
    return new UtxoKey(id, ix);
  }

  // ---------------------------------------------------------------------------------------------

  /**
   * The live crash vector: a full standalone transaction (array). The old fold called {@code
   * decodeBody} on it and threw {@code "expected major type 5 but found major type 4"}; the fix
   * decodes the array's body, tombstones its input, and creates its output.
   */
  @Test
  void standaloneTransactionWireFormAppliesTheEbSpend() {
    byte[] spent = txid(0x71);
    byte[] out = conwayTxOut(enterpriseAddr(0x72), 9_800_000_000L);
    byte[] body = spendBody(spent, 0, out, 200_000_000L);
    byte[] wireTx = standaloneTx(body, true); // [body, {}, true, null]
    byte[] expectedTxId = ConwayTx.txId(body); // txid is over the BODY, not the whole tx

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(emptyRb(), List.of(wireTx));

    assertEquals(2, diff.size(), "1 EB-tx spend + 1 EB-tx create");
    assertSame(
        UtxoLookup.TOMBSTONE,
        diff.get(key(spent, 0)),
        "the standalone EB transaction's input is tombstoned (no more double-spend / no crash)");
    UtxoLookup created = diff.get(key(expectedTxId, 0));
    assertInstanceOf(
        UtxoLookup.Present.class, created, "the EB transaction's output is created at txid#0");
    assertArrayEquals(
        out, ((UtxoLookup.Present) created).value(), "output bytes are the verbatim TxOut");
  }

  /**
   * The poison pill: a synthetic non-Conway EB payload (the magic-164 prototype's load). It must be
   * skipped, not propagate — else the follow wedges in a crash→reconnect→re-crash loop.
   */
  @Test
  void syntheticNonConwayEbPayloadIsSkippedNotFatal() {
    // An array that is not a transaction: [1, 2, 3]. The old fold threw here and killed the follow.
    byte[] synthetic =
        new CborWriter().writeArrayHeader(3).writeUInt(1).writeUInt(2).writeUInt(3).toByteArray();

    Map<UtxoKey, UtxoLookup> diff =
        assertDoesNotThrow(
            () -> UtxoBlockDiff.of(emptyRb(), List.of(synthetic)),
            "a synthetic/un-decodable EB payload must be skipped, never tear down the follow");
    assertTrue(diff.isEmpty(), "a skipped synthetic EB tx contributes nothing to the diff");
  }

  /**
   * A real EB spend among synthetic load still applies: the fold skips the poison and tombstones
   * the genuine spend — so #129's double-spend gap stays closed even on a noisy prototype wire.
   */
  @Test
  void realEbSpendStillAppliesAlongsideSyntheticPayloads() {
    byte[] synthetic = new CborWriter().writeArrayHeader(2).writeUInt(9).writeUInt(9).toByteArray();
    byte[] spent = txid(0x81);
    byte[] out = conwayTxOut(enterpriseAddr(0x82), 5_000_000L);
    byte[] wireTx = standaloneTx(spendBody(spent, 0, out, 1_000L), true);

    Map<UtxoKey, UtxoLookup> diff =
        UtxoBlockDiff.of(emptyRb(), List.of(synthetic, wireTx, synthetic));

    assertSame(
        UtxoLookup.TOMBSTONE,
        diff.get(key(spent, 0)),
        "the genuine EB spend is applied even when surrounded by synthetic load");
  }

  /**
   * Backward-compatibility: a bare transaction body map (the form our own forge stores and the #129
   * vectors use) still applies — the shape-sniffing accepts both.
   */
  @Test
  void bareTransactionBodyMapStillApplies() {
    byte[] spent = txid(0x91);
    byte[] out = conwayTxOut(enterpriseAddr(0x92), 7L);
    byte[] body = spendBody(spent, 0, out, 3L);

    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(emptyRb(), List.of(body));

    assertSame(UtxoLookup.TOMBSTONE, diff.get(key(spent, 0)), "bare body map: input tombstoned");
    assertInstanceOf(
        UtxoLookup.Present.class,
        diff.get(key(ConwayTx.txId(body), 0)),
        "bare body map: output created");
  }
}
