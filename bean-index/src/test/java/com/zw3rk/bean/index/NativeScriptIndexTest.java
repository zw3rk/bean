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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.NativeScript;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Native-script bodies are indexed verbatim into script-by-hash (ADR-0011 #33; rules 4/8). */
final class NativeScriptIndexTest {

  @Test
  void indexesNativeScriptBodyByHash() {
    // A signature native script: [0, key_hash] — the raw CBOR is what the script hash is over.
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(Fixtures.hash28(0x55))
            .toByteArray();
    byte[] hash = NativeScript.hashOf(raw);
    WitnessSet wits =
        new WitnessSet(
            List.of(),
            List.of(new WitnessSet.NativeScriptWitness(hash, NativeScript.decode(raw), raw)),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of());

    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(
                        0x10,
                        List.of(),
                        List.of(Fixtures.adaOut(Fixtures.baseAddress(1, 2), 1_000_000L))),
                    wits,
                    null,
                    true))));

    ScriptEntry entry = idx.script(hash).orElseThrow();
    assertEquals(ScriptEntry.NATIVE, entry.language());
    assertArrayEquals(raw, entry.bytes(), "native-script body stored verbatim (matches its hash)");
  }
}
