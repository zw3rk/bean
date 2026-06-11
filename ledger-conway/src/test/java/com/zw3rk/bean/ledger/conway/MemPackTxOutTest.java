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

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Re-encoding a MemPack {@code TxOut} to a Conway CBOR {@code {0: address, 1: value}}. The vectors
 * are real values captured from a Preview snapshot's {@code tables} map (see
 * MithrilSnapshotLoadTest): a tag-0 enterprise output (full {@code CompactAddr}) and a tag-2
 * compact ada-only base-address output (reconstructed from the staking credential + {@code
 * Addr28Extra}).
 */
final class MemPackTxOutTest {

  private static final HexFormat HEX = HexFormat.of();

  /** A tag-0 output: {@code [00][1d = addrLen 29][29-byte enterprise addr][CompactValue]}. */
  private static final byte[] TAG0 =
      HEX.parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");

  /** A tag-2 output: stake cred (01 + 28) ‖ Addr28Extra (32) ‖ coin (00 + VarLen). */
  private static final byte[] TAG2 =
      HEX.parseHex(
          "02015691d68ad87582fc89b9ac43fd0227cfa4108efb791b9987b290a9ba"
              + "85b06c5a4edd9c1b857a1b55106ee40191bb091025984a9d01000000f68597d600c99f00");

  /** A real tag-1 output (datum HASH): {@code [01][addr][value]} then a 32-byte data hash. */
  private static final byte[] TAG1_DH =
      HEX.parseHex(
          "011d70c1649d5aaf546e9095318ed799e94df0c5fe2e6aa1c3e5007431ba2200"
              + "d6a7ae40b9bf1bd610bcfb528b4abb71e9c7324c15e094a29c41fe35397e633fdc52d1f4");

  /**
   * A real tag-4 output (INLINE datum): {@code [04][addr][value]} then VarLen + plutus_data CBOR.
   */
  private static final byte[] TAG4_INLINE =
      HEX.parseHex(
          "041d70bbaf8ca900440d2bf53afe3697d041392cb3cac4bc509ada17b8f8da01d8b1600148"
              + "01000000000000000c002800e3865ada8b457dcf10524e600158d6a1a15a8f3d51c117f4fbbf"
              + "6b816cfb0d04d2c8cd2e094e06e1416d9516de43f2f297d7c2070a190774667720662258"
              + "20cc54e3d1fa5cccde13ea321d7170d8f1a4c7946d2ee8389a542d1d673e714280");

  // ---- tag-5 (datum + reference script) vectors ----------------------------------------------
  // The enterprise address + ada value are reused from TAG0 (their decode is already covered); each
  // vector exercises the tag-5 appendix: a Datum sum then an AlonzoScript. The datum on the V2
  // vector is the real 77-byte inline datum the node returns (inlineDatumRaw) for tx-in
  // 000206780239c77f…#0; the script bodies are short stand-ins (the decode copies them verbatim —
  // the full 5711-byte real script is proven by the live soak cross-check).
  private static final String ENTERPRISE =
      "1d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf";
  private static final String ADA_VALUE = "0200eedd01";
  private static final String INLINE_DATUM_RAW =
      "d8799f581c03bfc3d112f31793709713caadbe006e9e5049795c5ac4a1ef4e0393"
          + "53436c75622066726f6d204175746f2054657374061901f41901900118641917701a66c719431a000f4240ff";

  /**
   * tag 5 ‖ addr ‖ value ‖ Datum(2=inline, VarLen 77 + datumRaw) ‖ Script(1=Plutus, 1=V2, body).
   */
  private static final byte[] TAG5_INLINE_V2 =
      HEX.parseHex("05" + ENTERPRISE + ADA_VALUE + "024d" + INLINE_DATUM_RAW + "0101050102030405");

  /** tag 5 with NoDatum (Datum tag 0) and a PlutusV3 (language byte 2) reference script. */
  private static final byte[] TAG5_NODATUM_V3 =
      HEX.parseHex("05" + ENTERPRISE + ADA_VALUE + "00" + "010203aabbcc");

  /**
   * tag 5 with a datum HASH (Datum tag 1 + 32 bytes) and a PlutusV1 (language byte 0) ref script.
   */
  private static final byte[] TAG5_DH_V1 =
      HEX.parseHex(
          "05"
              + ENTERPRISE
              + ADA_VALUE
              + "01"
              + "1111111111111111111111111111111111111111111111111111111111111111"
              + "010004deadbeef");

  // A real NATIVE (timelock) reference script captured from a Preview snapshot — the node renders
  // it
  // as referenceScript.script.cborHex (type SimpleScript) for tx-in 006dbc7f…#0. It is
  // `[3, 1, [[0, $keyhash]]]` = atLeast-1-of-[sig] (MOfN). In MemPack it is stored as the
  // AlonzoScript Timelock ctor (00) + VarLen(36) + these 36 CBOR bytes verbatim, and emitted into
  // script_ref as [0, native_script] with the array element 1 = these bytes (NOT byte-string
  // wrapped).
  private static final String NATIVE_SCRIPT =
      "830301818200581c2fbddf6456c21871a4eba1b2e684f59e4a14a5413de5d0243ef8d0e7";

  /** tag 5 with NoDatum (Datum tag 0) and a NATIVE (Timelock ctor 0) reference script. */
  private static final byte[] TAG5_NODATUM_NATIVE =
      HEX.parseHex("05" + ENTERPRISE + ADA_VALUE + "00" + "00" + "24" + NATIVE_SCRIPT);

  /** tag 5 with a datum HASH (Datum tag 1 + 32 bytes) AND a native reference script. */
  private static final byte[] TAG5_DH_NATIVE =
      HEX.parseHex(
          "05"
              + ENTERPRISE
              + ADA_VALUE
              + "01" // Datum tag 1 = DatumHash
              + "2222222222222222222222222222222222222222222222222222222222222222"
              + "00" // AlonzoScript ctor 0 = TimelockScript
              + "24" // VarLen 36 = native_script length
              + NATIVE_SCRIPT);

  /** Read the value at the given key (asserting the key) and skip it, to reach the next entry. */
  private static void skipEntry(CborReader r, long key) {
    assertEquals(key, r.readUInt());
    r.skipValue();
  }

  /**
   * Assert key 3 is {@code script_ref = #6.24(bstr .cbor [type, body])} with the given script type
   * and body bytes.
   */
  private static void assertRefScript(CborReader r, long expectedType, byte[] expectedBody) {
    assertEquals(3, r.readUInt());
    assertEquals(24, r.readTag()); // #6.24 CBOR-in-CBOR
    byte[] inner = r.readByteString().toArray(JAVA_BYTE);
    CborReader s = new CborReader(MemorySegment.ofArray(inner));
    assertEquals(2, s.readArrayHeader()); // [type, plutus_bytes]
    assertEquals(expectedType, s.readUInt());
    assertArrayEquals(expectedBody, s.readByteString().toArray(JAVA_BYTE));
  }

  /**
   * Assert key 3 is {@code script_ref = #6.24([0, native_script])} where the native_script is the
   * CBOR array emitted verbatim (NOT byte-string wrapped, unlike the Plutus arms).
   */
  private static void assertNativeRefScript(CborReader r, byte[] expectedNativeScript) {
    assertEquals(3, r.readUInt());
    assertEquals(24, r.readTag());
    byte[] inner = r.readByteString().toArray(JAVA_BYTE);
    byte[] expectedInner = new byte[2 + expectedNativeScript.length];
    expectedInner[0] = (byte) 0x82; // array(2)
    expectedInner[1] = (byte) 0x00; // script type 0 = native
    System.arraycopy(expectedNativeScript, 0, expectedInner, 2, expectedNativeScript.length);
    assertArrayEquals(expectedInner, inner); // inner = [0, native_script] verbatim
  }

  @Test
  void tag1PreservesDatumHash() {
    byte[] expected =
        HEX.parseHex("b9bf1bd610bcfb528b4abb71e9c7324c15e094a29c41fe35397e633fdc52d1f4");
    byte[] cbor = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG1_DH), 0);
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(3, r.readMapHeader()); // {0: addr, 1: value, 2: datum_option}
    skipEntry(r, 0);
    skipEntry(r, 1);
    assertEquals(2, r.readUInt());
    assertEquals(2, r.readArrayHeader()); // datum_option = [0, $hash32]
    assertEquals(0, r.readUInt());
    assertArrayEquals(expected, r.readByteString().toArray(JAVA_BYTE));
  }

  @Test
  void tag4PreservesInlineDatum() {
    // The plutus_data CBOR the node returns as inlineDatumRaw (a 32-byte bytestring datum here).
    byte[] datum =
        HEX.parseHex("5820cc54e3d1fa5cccde13ea321d7170d8f1a4c7946d2ee8389a542d1d673e714280");
    byte[] cbor = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG4_INLINE), 0);
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(3, r.readMapHeader());
    skipEntry(r, 0);
    skipEntry(r, 1);
    assertEquals(2, r.readUInt());
    assertEquals(2, r.readArrayHeader()); // datum_option = [1, #6.24(bstr)]
    assertEquals(1, r.readUInt());
    assertEquals(6, r.peekMajorType()); // CBOR tag
    assertEquals(24, r.readTag());
    assertArrayEquals(datum, r.readByteString().toArray(JAVA_BYTE));
  }

  @Test
  void tag5PreservesInlineDatumAndPlutusV2RefScript() {
    byte[] datum = HEX.parseHex(INLINE_DATUM_RAW);
    byte[] scriptBody = HEX.parseHex("0102030405");
    byte[] cbor = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG5_INLINE_V2), 0);
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(4, r.readMapHeader()); // {0: addr, 1: value, 2: datum_option, 3: script_ref}
    skipEntry(r, 0);
    skipEntry(r, 1);
    assertEquals(2, r.readUInt());
    assertEquals(2, r.readArrayHeader()); // datum_option = [1, #6.24(bstr)] (inline)
    assertEquals(1, r.readUInt());
    assertEquals(24, r.readTag());
    assertArrayEquals(datum, r.readByteString().toArray(JAVA_BYTE));
    assertRefScript(r, 2, scriptBody); // PlutusV2 → script_ref type 2
  }

  @Test
  void tag5NoDatumPlutusV3RefScript() {
    byte[] cbor = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG5_NODATUM_V3), 0);
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(3, r.readMapHeader()); // {0: addr, 1: value, 3: script_ref} — no datum
    skipEntry(r, 0);
    skipEntry(r, 1);
    assertRefScript(r, 3, HEX.parseHex("aabbcc")); // PlutusV3 → script_ref type 3
  }

  @Test
  void tag5DatumHashPlutusV1RefScript() {
    byte[] hash = HEX.parseHex("1111111111111111111111111111111111111111111111111111111111111111");
    byte[] cbor = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG5_DH_V1), 0);
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(4, r.readMapHeader());
    skipEntry(r, 0);
    skipEntry(r, 1);
    assertEquals(2, r.readUInt());
    assertEquals(2, r.readArrayHeader()); // datum_option = [0, $hash] (datum hash)
    assertEquals(0, r.readUInt());
    assertArrayEquals(hash, r.readByteString().toArray(JAVA_BYTE));
    assertRefScript(r, 1, HEX.parseHex("deadbeef")); // PlutusV1 → script_ref type 1
  }

  @Test
  void tag5NoDatumNativeRefScript() {
    byte[] cbor = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG5_NODATUM_NATIVE), 0);
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(3, r.readMapHeader()); // {0: addr, 1: value, 3: script_ref} — NoDatum
    skipEntry(r, 0);
    skipEntry(r, 1);
    assertNativeRefScript(r, HEX.parseHex(NATIVE_SCRIPT));
  }

  @Test
  void tag5DatumHashAndNativeRefScript() {
    byte[] hash = HEX.parseHex("2222222222222222222222222222222222222222222222222222222222222222");
    byte[] cbor = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG5_DH_NATIVE), 0);
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(4, r.readMapHeader()); // {0: addr, 1: value, 2: datum_option, 3: script_ref}
    skipEntry(r, 0);
    skipEntry(r, 1);
    assertEquals(2, r.readUInt());
    assertEquals(2, r.readArrayHeader()); // datum_option = [0, $hash]
    assertEquals(0, r.readUInt());
    assertArrayEquals(hash, r.readByteString().toArray(JAVA_BYTE));
    assertNativeRefScript(r, HEX.parseHex(NATIVE_SCRIPT));
  }

  @Test
  void tag0EnterpriseReEncodesAddressAndCoinExactly() {
    MemorySegment v = MemorySegment.ofArray(TAG0);
    byte[] cbor = MemPackTxOut.toConwayTxOut(v, /* testnet */ 0);

    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(2, r.readMapHeader());
    assertEquals(0, r.readUInt());
    byte[] address = r.readByteString().toArray(JAVA_BYTE);
    assertEquals(1, r.readUInt());
    long coin = r.readUInt(); // ada-only → bare uint

    // The address is the raw 29-byte enterprise CompactAddr verbatim (header 0x60 = enterprise,
    // testnet); the coin matches MaryCompactValue on the same value bytes.
    byte[] expectedAddr = Arrays.copyOfRange(TAG0, 2, 2 + 29);
    assertArrayEquals(expectedAddr, address);
    assertEquals(0x60, address[0] & 0xFF);
    long[] pos = {2 + 29};
    assertEquals(MaryCompactValue.decodeValue(v, pos).coin(), coin);
    assertTrue(coin > 0);

    // addressOf agrees with the re-encoded address (the GetUTxOByAddress filter key).
    assertArrayEquals(address, MemPackTxOut.addressOf(v, 0));
  }

  @Test
  void tag2ReconstructsValidBaseAddressAndCoin() {
    MemorySegment v = MemorySegment.ofArray(TAG2);
    byte[] cbor = MemPackTxOut.toConwayTxOut(v, /* testnet */ 0);

    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(2, r.readMapHeader());
    assertEquals(0, r.readUInt());
    byte[] address = r.readByteString().toArray(JAVA_BYTE);
    assertEquals(1, r.readUInt());
    long coin = r.readUInt();

    // A 57-byte base address: header low nibble = testnet (0), not-base/Byron bits clear.
    assertEquals(57, address.length);
    assertEquals(0, address[0] & 0x0F); // network id 0 (testnet)
    assertEquals(0, address[0] & 0x80); // not Byron
    assertEquals(0, address[0] & 0x40); // is a base address
    // Staking credential tag 01 = KeyHashObj (key), so the stake-script bit must be CLEAR. The
    // MemPack Credential tag is 0=ScriptHashObj/1=KeyHashObj; reading it as 0=key set 0x20 here and
    // produced a wrong (type-2) address — a regression the live cardano-node soak caught.
    assertEquals(0, address[0] & 0x20, "key staking credential → no stake-script header bit");
    assertTrue(coin > 0);

    // The reconstructed payment credential equals the one decoded straight from the Addr28Extra,
    // which sits after the TxOut tag (1) + the staking credential's tag (1) + its 28-byte hash, so
    // the payment half of the address is exact.
    Credential payment = Addresses.fromAddr28Extra(v, 1 + 1 + 28);
    byte[] paymentHash = Arrays.copyOfRange(address, 1, 1 + 28);
    assertArrayEquals(payment.hash(), paymentHash);
    assertEquals(payment.isScript(), (address[0] & 0x10) != 0);

    assertArrayEquals(address, MemPackTxOut.addressOf(v, 0));
  }

  @Test
  void tag2ScriptStakeSetsTheStakeScriptHeaderBit() {
    // The real tag-2 fixture with its staking-credential tag flipped 01→00 = ScriptHashObj
    // (script):
    // the reconstructed address must then carry the stake-script bit (0x20, type 2).
    byte[] scriptStake = TAG2.clone();
    scriptStake[1] = 0x00;
    byte[] cbor = MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(scriptStake), 0);
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    r.readMapHeader();
    r.readUInt();
    byte[] address = r.readByteString().toArray(JAVA_BYTE);
    assertEquals(
        0x20, address[0] & 0x20, "script staking credential → stake-script header bit set");
    assertEquals(0, address[0] & 0x40, "still a base address");
  }

  @Test
  void rejectsUnknownTag() {
    MemorySegment v = MemorySegment.ofArray(new byte[] {0x7f, 0x00});
    assertThrows(IllegalStateException.class, () -> MemPackTxOut.toConwayTxOut(v, 0));
  }
}
