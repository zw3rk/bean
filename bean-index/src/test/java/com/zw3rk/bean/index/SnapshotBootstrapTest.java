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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link SnapshotBootstrap#toMatch} converts one snapshot UTxO to an unspent {@link Match} anchored
 * at the snapshot point, mirroring the live block path's create-output mapping (rules 4/8):
 * datum-option → {@link Match.DatumRef}, Plutus reference script → {@link ScriptEntry}.
 */
final class SnapshotBootstrapTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final IndexPoint ANCHOR = Fixtures.point(7_777, 0xEE);

  private static Transaction.Input in(int fill, long ix) {
    return new Transaction.Input(Fixtures.txId(fill), ix);
  }

  @Test
  void adaOnlyEntryBecomesUnspentMatchAtTheAnchor() {
    byte[] addr = Fixtures.baseAddress(0x11, 0x22);
    Map<String, ScriptEntry> scripts = new HashMap<>();
    Map<String, byte[]> datums = new HashMap<>();

    Match m =
        SnapshotBootstrap.toMatch(
            in(0xA1, 3),
            addr,
            new UtxoEntry(1_000, null, MultiAsset.EMPTY),
            ANCHOR,
            scripts,
            datums);

    assertEquals(new OutputRef(Fixtures.txId(0xA1), 3), m.ref());
    assertEquals(1_000, m.coin());
    assertEquals(0, m.transactionIndex());
    assertArrayEquals(addr, m.address());
    assertEquals(ANCHOR, m.createdAt());
    assertTrue(m.isUnspent());
    assertEquals(Match.DatumRef.Kind.NONE, m.datum().kind());
    assertNull(m.scriptHash());
    assertTrue(scripts.isEmpty());
    assertTrue(datums.isEmpty());
  }

  @Test
  void inlineDatumIsHashedAndRegistered() {
    byte[] inline = Fixtures.bytes(16, 0x5A);
    Map<String, byte[]> datums = new HashMap<>();

    Match m =
        SnapshotBootstrap.toMatch(
            in(0xB2, 0),
            Fixtures.baseAddress(0x33, 0x44),
            new UtxoEntry(
                2_000,
                null,
                null,
                MultiAsset.EMPTY,
                null,
                new Transaction.Output.OutputDatum(null, inline)),
            ANCHOR,
            new HashMap<>(),
            datums);

    byte[] expectedHash = Blake2b.hash256(inline);
    assertEquals(Match.DatumRef.Kind.INLINE, m.datum().kind());
    assertArrayEquals(expectedHash, m.datum().hash());
    assertArrayEquals(inline, m.datum().inline());
    assertArrayEquals(
        inline, datums.get(HEX.formatHex(expectedHash)), "inline datum resolvable by hash");
  }

  @Test
  void datumHashPassesThroughWithoutRegistering() {
    byte[] hash = Fixtures.hash32(0x6C);
    Map<String, byte[]> datums = new HashMap<>();

    Match m =
        SnapshotBootstrap.toMatch(
            in(0xC3, 1),
            Fixtures.baseAddress(0x55, 0x66),
            new UtxoEntry(
                3_000,
                null,
                null,
                MultiAsset.EMPTY,
                null,
                new Transaction.Output.OutputDatum(hash, null)),
            ANCHOR,
            new HashMap<>(),
            datums);

    assertEquals(Match.DatumRef.Kind.HASH, m.datum().kind());
    assertArrayEquals(hash, m.datum().hash());
    assertTrue(datums.isEmpty(), "a bare datum hash has no inline bytes to register");
  }

  @Test
  void plutusReferenceScriptIsRecordedUnderItsHash() {
    WitnessSet.PlutusScript rs = Fixtures.plutusScript(WitnessSet.PlutusScript.Language.V2, 0x09);
    Map<String, ScriptEntry> scripts = new HashMap<>();

    Match m =
        SnapshotBootstrap.toMatch(
            in(0xD4, 2),
            Fixtures.baseAddress(0x77, 0x88),
            new UtxoEntry(4_000, null, MultiAsset.EMPTY, rs),
            ANCHOR,
            scripts,
            new HashMap<>());

    assertArrayEquals(
        rs.scriptHash(), m.scriptHash(), "the match carries the reference-script hash");
    ScriptEntry entry = scripts.get(HEX.formatHex(rs.scriptHash()));
    assertEquals(new ScriptEntry(ScriptEntry.PLUTUS_V2, rs.cbor()), entry);
  }
}
