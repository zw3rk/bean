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
package com.zw3rk.bean.consensus.utxo;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The UTxO fold of an Endorser-Block closure entry: a standalone transaction whose output carries
 * an inline datum that is not a Plutus {@code Data} value no longer decodes (cardano-ledger {@code
 * a8202cd7f3} {@code Plutus/Data.hs:99-103, :220-239}). {@link UtxoBlockDiff#of} skips it by its
 * existing best-effort rule (#172-B): the input is not spent and no output is created. The valid
 * twin spends and creates. Hand-built bytes.
 */
final class PlutusDataGateEndorserFoldTest {

  private static final byte[] INPUT_TX = filled(32, 0x77);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** {@code [body, {}, true, null]}: spends {@code INPUT_TX#0}, one output with inline datum. */
  private static byte[] standaloneTx(byte[] data) {
    CborWriter w = new CborWriter().writeArrayHeader(4);
    w.writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT_TX)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(filled(29, 0x61))
        .writeUInt(1)
        .writeUInt(100)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeTag(24)
        .writeBytes(data)
        .writeUInt(2)
        .writeUInt(0);
    w.writeMapHeader(0).writeBool(true).writeNull();
    return w.toByteArray();
  }

  private static ConwayBlockBody emptyBody() {
    return ConwayBlockBody.decode(
        List.of(
            new byte[] {(byte) 0x80},
            new byte[] {(byte) 0x80},
            new byte[] {(byte) 0xa0},
            new byte[] {(byte) 0x80}));
  }

  @Test
  void aNotDataEntryIsSkippedAndItsValidTwinIsFolded() {
    byte[] bad = standaloneTx(new CborWriter().writeBytes(filled(65, 0x11)).toByteArray());
    byte[] good = standaloneTx(new CborWriter().writeBytes(filled(64, 0x11)).toByteArray());

    Map<UtxoKey, UtxoLookup> skipped = UtxoBlockDiff.of(emptyBody(), List.of(bad));
    assertTrue(
        skipped.isEmpty(), "neither the spend nor the output of a refused entry: " + skipped);
    assertThrows(
        CborException.class, () -> UtxoBlockDiff.applyEndorserTx(bad, new LinkedHashMap<>()));

    Map<UtxoKey, UtxoLookup> folded = UtxoBlockDiff.of(emptyBody(), List.of(good));
    assertEquals(2, folded.size(), "one spend and one created output");
    assertEquals(UtxoLookup.TOMBSTONE, folded.get(new UtxoKey(INPUT_TX, 0)));
  }
}
