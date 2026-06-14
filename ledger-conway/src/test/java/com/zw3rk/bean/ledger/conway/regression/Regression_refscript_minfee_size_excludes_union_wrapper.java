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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Regression: the Conway reference-script min-fee surcharge sizes a reference script by its {@code
 * originalBytes} — the INNER script content only, excluding the {@code [type, content]}
 * script-union array wrapper (cardano-ledger {@code txNonDistinctRefScriptsSize} → {@code
 * originalBytesSize}; the {@code [0,native]/[1..3,plutus]} wrapper lives only in {@code
 * encodeScript}, never in {@code originalBytes}).
 *
 * <p>bean previously measured the whole tag-24 byte-string payload — {@code len(CBOR([type,
 * content]))} — so it over-counted every reference script by the 2-byte array header ({@code 0x82}
 * + the 1-byte type) and, for a Plutus script, additionally by the inner byte-string's length
 * header. On a real Preview Conway block (slot 114405980) this over-charged min-fee by exactly
 * {@code 2 bytes × 15 minFeeRefScriptCostPerByte = 30 lovelace} for a tx carrying a NATIVE
 * reference script, false-rejecting (177628 vs the accepted 177598) and splitting bean from the
 * chain in enforce mode. The native case is the +2 the chain hit; the Plutus case (+2+lenHeader) is
 * covered too so the fix is correct for both script kinds.
 */
final class Regression_refscript_minfee_size_excludes_union_wrapper {

  private static byte[] fill(int len, int b) {
    byte[] a = new byte[len];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] baseAddress() {
    byte[] addr = new byte[57];
    addr[0] = 0x00; // testnet, base, key payment
    System.arraycopy(fill(28, 0xAA), 0, addr, 1, 28);
    System.arraycopy(fill(28, 0xBB), 0, addr, 29, 28);
    return addr;
  }

  /** A Conway map TxOut {0: addr, 1: coin, 3: #6.24(bstr .cbor scriptUnion)}. */
  private static byte[] txOutWithRefScript(byte[] scriptUnionCbor) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(baseAddress())
        .writeUInt(1)
        .writeUInt(2_000_000)
        .writeUInt(3)
        .writeTag(24)
        .writeBytes(scriptUnionCbor) // script_ref = #6.24(bstr .cbor [type, content])
        .toByteArray();
  }

  @Test
  void nativeReferenceScriptSizeExcludesUnionWrapper() {
    // script = [0, native_script]; native_script = [0, addr_keyhash] (RequireSignature). The
    // timelock array is embedded VERBATIM as the union's second element (writeEncoded), not wrapped
    // in a byte string — that is how a native script_ref is shaped on the wire.
    byte[] timelock =
        new CborWriter().writeArrayHeader(2).writeUInt(0).writeBytes(fill(28, 0x99)).toByteArray();
    byte[] scriptUnion =
        new CborWriter().writeArrayHeader(2).writeUInt(0).writeEncoded(timelock).toByteArray();

    UtxoEntry e = ConwayTx.decodeTxOutEntry(txOutWithRefScript(scriptUnion));

    // The ledger counts the timelock's originalBytes — the [0, keyhash] CBOR — NOT the
    // [0, timelock] union wrapper (which adds the 0x82 array header + the 0x00 type = 2 bytes).
    assertEquals(
        timelock.length, e.refScriptSize(), "native ref-script size = timelock originalBytes");
    assertEquals(
        scriptUnion.length - 2,
        e.refScriptSize(),
        "the union wrapper (0x82 + type) is exactly the 2 over-counted bytes (= 30 lovelace)");
  }

  @Test
  void plutusReferenceScriptSizeIsTheFlatProgramBytes() {
    // script = [2, plutus_v2_script]; plutus_v2_script = the raw flat program (a byte string).
    byte[] flat = fill(50, 0x77);
    byte[] scriptUnion =
        new CborWriter().writeArrayHeader(2).writeUInt(2).writeBytes(flat).toByteArray();

    UtxoEntry e = ConwayTx.decodeTxOutEntry(txOutWithRefScript(scriptUnion));

    // The ledger counts the flat program alone (PlutusBinary originalBytes) — not the [2, h'...']
    // union, and not the inner byte-string's own length header.
    assertEquals(flat.length, e.refScriptSize(), "plutus ref-script size = the flat program bytes");
  }

  @Test
  void blockOutputCarriesNativeReferenceScriptSize() {
    // A native reference script in a block-created output: decodeReferenceScript returns null for
    // native (not a phase-2 validator), but decodeSizedOutput must still record its originalBytes
    // size, so entryOf / LedgerDbBlockSink charge the TX-3 min-fee surcharge when a later tx
    // resolves a script this output deploys. The block path goes through decodeBody → decodeOutputs
    // → decodeSizedOutput, not the off-heap decodeTxOutEntry.
    byte[] timelock =
        new CborWriter().writeArrayHeader(2).writeUInt(0).writeBytes(fill(28, 0x99)).toByteArray();
    byte[] scriptUnion =
        new CborWriter().writeArrayHeader(2).writeUInt(0).writeEncoded(timelock).toByteArray();
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // inputs
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(fill(32, 0x01))
            .writeUInt(0)
            .writeUInt(1) // outputs
            .writeArrayHeader(1)
            .writeEncoded(txOutWithRefScript(scriptUnion))
            .writeUInt(2) // fee
            .writeUInt(1_000_000)
            .toByteArray();

    Transaction.Output out = ConwayTx.decodeBody(body).outputs().get(0);

    assertEquals(
        timelock.length,
        out.refScriptSize(),
        "the block output must carry the native ref-script's originalBytes size");
    assertNull(
        out.referenceScript(), "a native reference script is not modelled as a Plutus script");
  }
}
