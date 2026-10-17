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
package com.zw3rk.bean.cbor.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.cbor.TxPartGrammar.Part;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression test for Z-CBORGOVALIAS (and Z-BYRONCRED): {@link TxPartGrammar} must not narrow a
 * 64-bit unsigned {@code gov_action} tag via {@code (int) Math.min(tag, 7)} when {@code
 * CborReader.readUInt()} returns a negative {@code long} for CBOR uint64 values {@code >= 2^63},
 * which caused tags {@code 0x8000_0000_0000_0000L .. 0x8000_0000_0000_0006L} to alias known {@code
 * GovAction} constructors {@code 0..6} instead of taking the unknown-tag {@code default} branch
 * (cf. {@code eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:927-976} at
 * {@code a8202cd7f3}). Also pins that {@code credential} tags outside {@code {0, 1}} (including tag
 * 2 and uint64 high-bit aliases) are rejected by {@link TxPartGrammar#checkNativeScript}.
 */
final class Regression_z_cborgovalias_gov_action_uint64_tag {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.write(p, 0, p.length);
    }
    return out.toByteArray();
  }

  private static byte[] hex(String s) {
    return HEX.parseHex(s.replace(" ", ""));
  }

  private static final byte[] ACCOUNT = cat(hex("581de1"), new byte[28]);
  private static final byte[] ANCHOR = cat(hex("82 60 5820"), new byte[32]);
  private static final int[] VERSIONS = {9, 10, 11, 12};

  private static byte[] body(byte[] govAction) {
    return cat(hex("a4 0080 0180 0200 14 81 84 00"), ACCOUNT, govAction, ANCHOR);
  }

  private static byte[] walk(byte[] part, int version) {
    return TxPartGrammar.readPart(new CborReader(MemorySegment.ofArray(part)), Part.BODY, version);
  }

  @Test
  void uint64GovActionTagPast2Pow63TakesUnknownDefaultBranchInReadPart() {
    for (int low = 0; low <= 6; low++) {
      byte[] action = hex(String.format("82 1b 800000000000000%d 00", low));
      byte[] txBody = body(action);
      for (int version : VERSIONS) {
        assertArrayEquals(
            txBody,
            walk(txBody, version),
            "uint64 tag 0x800000000000000" + low + " must take unknown default branch @" + version);
      }
    }
  }

  @Test
  void uint64GovActionTagPast2Pow63IsNotRewrittenByNormalize() {
    // Unknown gov_action [2^63 + 5, null, [], ["", h32], null] where element 2 is an empty
    // indefinite array 9f ff. If 2^63 + 5 aliases case 5 (NewConstitution), normalize() falsely
    // treats 9f ff as a header-first constitution record(2, ...) and rewrites 9f ff to 98 02.
    byte[] action = cat(hex("9f 1b 8000000000000005 f6 9fff"), ANCHOR, hex("f6 ff"));
    byte[] txBody = body(action);
    assertArrayEquals(
        txBody,
        TxPartGrammar.normalize(txBody, Part.BODY),
        "unknown uint64 gov_action tag 2^63+5 must not be normalized as case 5 (NewConstitution)");
  }

  @Test
  void validGovActionTags0To6StillEnforceExactSize() {
    byte[] overLongInfo = body(hex("82 06 00"));
    for (int version : VERSIONS) {
      assertThrows(TxPartGrammar.Refused.class, () -> walk(overLongInfo, version));
    }
    byte[] validInfo = body(hex("81 06"));
    for (int version : VERSIONS) {
      assertArrayEquals(validInfo, walk(validInfo, version));
    }
  }

  @Test
  void requireGuardCredentialRejectsTagsOutsideZeroAndOne() {
    byte[] h28 = cat(hex("581c"), new byte[28]);
    assertDoesNotThrow(() -> TxPartGrammar.checkNativeScript(cat(hex("82 06 82 00"), h28), 12));
    assertDoesNotThrow(() -> TxPartGrammar.checkNativeScript(cat(hex("82 06 82 01"), h28), 12));
    for (String badTag :
        new String[] {
          "02", "03", "1b 8000000000000000", "1b 8000000000000001", "1b ffffffffffffffff"
        }) {
      byte[] badScript = cat(hex("82 06 82 " + badTag), h28);
      assertThrows(CborException.class, () -> TxPartGrammar.checkNativeScript(badScript, 12));
    }
  }
}
