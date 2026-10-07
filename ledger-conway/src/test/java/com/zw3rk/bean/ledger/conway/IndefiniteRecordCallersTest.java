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
package com.zw3rk.bean.ledger.conway;

import static com.zw3rk.bean.ledger.conway.IndefHex.h28;
import static com.zw3rk.bean.ledger.conway.IndefHex.h32;
import static com.zw3rk.bean.ledger.conway.IndefHex.hex;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * CBD T2-B, blast radius of the shared record readers: every other caller of {@code
 * NativeScriptDecoder.decode} (via {@code NativeScript.decode}) and of {@code
 * Governance.decodeProposalProcedure}, each with its definite twin. A native script is a
 * record-sum ({@code Summands "TimelockRaw"}, {@code Allegra/Scripts.hs:235-245}), a proposal
 * procedure a record of four ({@code decodeRecordNamed "ProposalProcedure"}, {@code
 * Conway/Governance/Procedures.hs:559-571}), both at {@code a8202cd7f3}. The callers:
 *
 * <ul>
 *   <li>{@code ConwayOutputCodec.decodeReferenceScript} (output {@code script_ref});
 *   <li>{@code LedgerSnapshot.readEntryV2} (the stored reference-script body, read at rest);
 *   <li>{@code StrictAuxiliaryDataCheck.inspectNativeScripts} (auxiliary-data scripts);
 *   <li>{@code StrictRefScriptCheck.inspectReferenceScript};
 *   <li>{@code SnapshotGovStateLoader.decodeGovActionState} (the stored {@code
 *       gasProposalProcedure}, read at rest) through {@code Governance.decodeProposalProcedure}.
 * </ul>
 *
 * The witness-set caller is covered by {@code ConwayIndefiniteWitnessesTest}. Hand-built bytes.
 */
class IndefiniteRecordCallersTest {

  private static final String INDEF_SCRIPT = "9f 00 " + h28("11") + " ff"; // [_ 0, keyhash]
  private static final String DEF_SCRIPT = "82 00 " + h28("11");
  private static final String ADDR = "581d e0" + "11".repeat(28);

  // ---- ConwayOutputCodec.decodeReferenceScript ----

  private static byte[] outputWithScriptRef(String script) {
    String inner = "82 00 " + script; // script = [0, native_script]
    int len = hex(inner).length;
    return hex("a3 00 ", ADDR, " 01 01 03 d818 58", String.format("%02x", len), " ", inner);
  }

  @Test
  void anOutputsReferenceScriptReadsAnIndefiniteNativeScriptAndItsDefiniteTwin() {
    for (String script : new String[] {INDEF_SCRIPT, DEF_SCRIPT}) {
      UtxoEntry entry = ConwayTx.decodeTxOutEntry(outputWithScriptRef(script));
      assertNotNull(entry.referenceNativeScript(), script);
    }
  }

  // ---- LedgerSnapshot.readEntryV2, at rest ----

  @Test
  void theSnapshotReaderLoadsAStoredIndefiniteNativeScriptBody() {
    byte[] raw = hex(INDEF_SCRIPT);
    WitnessSet.NativeScriptWitness script =
        new WitnessSet.NativeScriptWitness(NativeScript.hashOf(raw), NativeScript.decode(raw), raw);
    UtxoEntry entry =
        new UtxoEntry(
            2_000_000,
            Credential.keyHash(bytes(28, 0x11)),
            null,
            MultiAsset.EMPTY,
            null,
            script,
            script.scriptHash(),
            null,
            raw.length);
    LedgerPoint tip = new LedgerPoint(301, bytes(32, 0xEE));
    Transaction.Input in = new Transaction.Input(bytes(32, 0x10), 0);
    UtxoEntry loaded =
        LedgerSnapshot.decode(LedgerSnapshot.encode(tip, Map.of(in, entry))).utxo().get(in);
    assertArrayEquals(raw, loaded.referenceNativeScript().rawScript());
  }

  // ---- StrictRefScriptCheck.inspectReferenceScript ----

  private static byte[] bodyWithScriptRef(String script) {
    return hex(
        "a3 00 80 01 81 ", HexFormat.of().formatHex(outputWithScriptRef(script)), " 0200");
  }

  @Test
  void theStrictReferenceScriptCheckTakesAnIndefiniteNativeScriptAndRefusesAnExcessTerm() {
    StrictRefScriptCheck.inspect(bodyWithScriptRef(INDEF_SCRIPT));
    StrictRefScriptCheck.inspect(bodyWithScriptRef(DEF_SCRIPT));
    assertThrows(
        RuntimeException.class,
        () -> StrictRefScriptCheck.inspect(bodyWithScriptRef("9f 00 " + h28("11") + " 00 ff")));
  }

  // ---- StrictAuxiliaryDataCheck.inspectNativeScripts ----

  private static void inspectAux(String script) {
    byte[] aux = hex("82 a0 81 ", script);
    byte[] body = hex("a1 07 5820", HexFormat.of().formatHex(Blake2b.hash256(aux)));
    StrictAuxiliaryDataCheck.inspect(body, aux);
  }

  @Test
  void theStrictAuxiliaryDataCheckTakesAnIndefiniteNativeScriptAndRefusesAnExcessTerm() {
    inspectAux(INDEF_SCRIPT);
    inspectAux(DEF_SCRIPT);
    assertThrows(RuntimeException.class, () -> inspectAux("9f 00 " + h28("11") + " 00 ff"));
  }

  // ---- Governance.decodeProposalProcedure (the stored gasProposalProcedure) ----

  private static Governance.ProposalProcedure proposal(String proposal) {
    return Governance.decodeProposalProcedure(
        new CborReader(MemorySegment.ofArray(hex(proposal))));
  }

  // info_action [6]: deposit, reward account, gov_action, anchor
  private static final String BODY_FIELDS = "01 581d e0" + "66".repeat(28) + " 81 06 82 61 75 " + h32("44");

  @Test
  void theProposalProcedureReadsBothSpellingsAndRefusesAWrongArityOrAnExcessTerm() {
    for (String p : new String[] {"84 " + BODY_FIELDS, "9f " + BODY_FIELDS + " ff"}) {
      assertEquals(1, proposal(p).deposit(), p);
    }
    assertThrows(RuntimeException.class, () -> proposal("83 " + BODY_FIELDS));
    assertThrows(RuntimeException.class, () -> proposal("9f " + BODY_FIELDS + " 00 ff"));
  }

  private static byte[] bytes(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }
}
