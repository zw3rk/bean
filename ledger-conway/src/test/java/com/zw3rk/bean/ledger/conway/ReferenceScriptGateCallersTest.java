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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cborInCbor;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.tx;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.txWithBody;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * A {@code script_ref} the ledger decoder cannot read is refused on every path that decodes a
 * transaction: the wire decoder, the mempool and the forge's input, the block-body decoders (as a
 * refusal of the block, not a contained transaction), and the typed output reader. The
 * stored-output read is not gated: it counts and logs. cardano-ledger {@code a8202cd7f3} ({@code
 * Babbage/TxOut.hs:640, :657-660, :769-776}; {@code Binary/Decoding.hs:120-126}; {@code
 * Alonzo/Scripts.hs:728-759}; {@code Allegra/Scripts.hs:235-245}); Leios pin {@code d93c6546}
 * ({@code Dijkstra/Scripts.hs:291-315, :471-476}). Every input is hand-built from the rule's shape;
 * the dataset samples mirrored are {@code conway:script/invalid-zap-1/00015-b778f6a7b1b43d46} (a
 * key hash of 27 bytes), {@code conway:script/invalid-zap-1/00002-fbd8117af7ce6d85} (a slot that is
 * {@code #2(bytes)}), {@code conway:script/invalid-zap-0/00001-51910226a8a27256} (a chunked key
 * hash) and {@code dijkstra:script/invalid-zap-1/00001-9a71dd8b5e310a9e} (a guard hash of 27
 * bytes).
 */
final class ReferenceScriptGateCallersTest {

  private static final int MAINNET_MAJOR = 11;
  private static final int DIJKSTRA_MAJOR = 12;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final byte[] ADDR = cat(hex("61"), filled(28, 0x2a));
  private static final byte[] H32 = filled(32, 0x20);
  private static final byte[] SECRET = filled(32, 0x42);
  private static final long INPUT_COIN = 10_000_000;
  private static final long FEE = 1_000_000;

  private static final byte[] KH1 = filled(28, 0x11);
  private static final byte[] KH2 = filled(28, 0x22);

  private static byte[] sig(byte[] hash) {
    return cat(hex("8200"), bstr(hash));
  }

  /** {@code [type, native]}: a native reference script's content. */
  private static byte[] nativeContent(byte[] script) {
    return cat(hex("8200"), script);
  }

  private static final byte[] VALID = nativeContent(sig(KH1));

  /** Malformed contents the Haskell decoder refuses at every version. */
  private static Map<String, byte[]> malformed() {
    Map<String, byte[]> m = new LinkedHashMap<>();
    m.put("key hash of 27 bytes", nativeContent(sig(filled(27, 0x11))));
    m.put("slot that is a bignum", nativeContent(hex("8204c24101")));
    m.put("unknown type", hex("82094100"));
    m.put("a byte after the script", cat(VALID, hex("00")));
    m.put("three fields", cat(hex("83"), hex("00"), sig(KH1), hex("00")));
    return m;
  }

  /**
   * The typed reader checks the record, the type, the slot and leftover bytes; it does not check
   * the size of a key hash (the transaction-part walk does, on every wire and block path).
   */
  private static boolean typedReaderChecksIt(String name) {
    return !name.startsWith("key hash");
  }

  private static byte[] outputWith(byte[] content) {
    return cat(
        hex("a300"), bstr(ADDR), hex("01"), hex("1a000f4240"), hex("03"), cborInCbor(content));
  }

  private static byte[] bodyWithOutputs(byte[] output) {
    return cat(hex("a300800181"), output, hex("0200"));
  }

  private static byte[] bodyWithCollateralReturn(byte[] output) {
    return cat(hex("a400800180"), hex("0200"), hex("10"), output);
  }

  private static Map<String, byte[]> bodies(byte[] content) {
    Map<String, byte[]> m = new LinkedHashMap<>();
    m.put("output list", bodyWithOutputs(outputWith(content)));
    m.put("collateral return", bodyWithCollateralReturn(outputWith(content)));
    return m;
  }

  /** The wire decoder ({@code Mempool.Tx.decode}, N2N and N2C ingress). */
  @Test
  void theWireDecoderRefusesAMalformedReferenceScriptAndAcceptsItsValidTwin() {
    for (int major : new int[] {MAINNET_MAJOR, DIJKSTRA_MAJOR}) {
      for (var p : bodies(VALID).entrySet()) {
        assertDoesNotThrow(
            () -> ConwayTx.decodeTransaction(txWithBody(p.getValue()), major),
            p.getKey() + " / " + major);
      }
      for (var s : malformed().entrySet()) {
        for (var p : bodies(s.getValue()).entrySet()) {
          assertThrows(
              CborException.class,
              () -> ConwayTx.decodeTransaction(txWithBody(p.getValue()), major),
              s.getKey() + " / " + p.getKey() + " / major " + major);
        }
      }
    }
  }

  /** The standalone envelope reader and the typed body reader. */
  @Test
  void theEnvelopeReaderAndTheTypedReaderRefuseWhatTheWireDecoderRefuses() {
    for (var s : malformed().entrySet()) {
      byte[] t = txWithBody(bodies(s.getValue()).get("output list"));
      assertThrows(CborException.class, () -> TxEnvelope.read(t), s.getKey());
      if (typedReaderChecksIt(s.getKey())) {
        // Part B: the typed reader no longer swallows the script to "no script".
        byte[] body = bodies(s.getValue()).get("output list");
        assertThrows(RuntimeException.class, () -> ConwayTx.decodeBody(body, false), s.getKey());
        byte[] collateral = bodies(s.getValue()).get("collateral return");
        assertThrows(
            RuntimeException.class, () -> ConwayTx.decodeBody(collateral, false), s.getKey());
      }
    }
    byte[] ok = bodies(VALID).get("output list");
    assertDoesNotThrow(() -> TxEnvelope.read(txWithBody(ok)));
    assertDoesNotThrow(() -> ConwayTx.decodeBody(ok, false));
  }

  private static byte[] spendBody(Transaction.Input input, byte[] content) {
    return cat(
        hex("a30081"),
        hex("82"),
        bstr(input.txId()),
        hex("00"),
        hex("0181"),
        outputWithValue(content, INPUT_COIN - FEE),
        hex("02"),
        new CborWriter().writeUInt(FEE).toByteArray());
  }

  private static byte[] outputWithValue(byte[] content, long coin) {
    return cat(
        hex("a300"),
        bstr(ADDR),
        hex("01"),
        new CborWriter().writeUInt(coin).toByteArray(),
        hex("03"),
        cborInCbor(content));
  }

  private static byte[] signedWitnessSet(byte[] body) {
    byte[] vkey = Ed25519.derivePublicKey(SECRET);
    byte[] signature = Ed25519.sign(SECRET, Blake2b.hash256(body));
    return cat(hex("a1008182"), bstr(vkey), bstr(signature));
  }

  private static Mempool fullValidationMempool(Transaction.Input input, boolean dijkstraTip) {
    byte[] keyHash = Blake2b.hash224(Ed25519.derivePublicKey(SECRET));
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(input, new UtxoEntry(INPUT_COIN, Credential.keyHash(keyHash), MultiAsset.EMPTY));
    Mempool mempool = new Mempool(utxo, new ProtocolParams(44, 155_381), 1, 1 << 20);
    if (dijkstraTip) {
      mempool.setDijkstraTip(() -> true);
      assertEquals(12, mempool.protocolMajor());
    }
    assertTrue(mempool.isFullValidationEnabled(), "a ledger-backed, forge-safe mempool");
    return mempool;
  }

  private static byte[] signed(byte[] body, boolean dijkstraTip) {
    return dijkstraTip
        ? cat(hex("83"), body, signedWitnessSet(body), hex("f6"))
        : tx(body, signedWitnessSet(body), hex("f6"));
  }

  /** Mempool admission and the forge input, on a Conway tip and on a Dijkstra tip. */
  @Test
  void theMempoolRefusesAMalformedReferenceScriptAndForgesNothing() {
    Transaction.Input input = new Transaction.Input(H32, 0);
    for (boolean dijkstraTip : new boolean[] {false, true}) {
      byte[] good = signed(spendBody(input, VALID), dijkstraTip);
      assertInstanceOf(
          Mempool.Accepted.class, fullValidationMempool(input, dijkstraTip).admit(good));
      for (var s : malformed().entrySet()) {
        byte[] bad = signed(spendBody(input, s.getValue()), dijkstraTip);
        Mempool mempool = fullValidationMempool(input, dijkstraTip);
        assertInstanceOf(
            Mempool.Rejected.class,
            mempool.admit(bad),
            s.getKey() + " / dijkstra tip " + dijkstraTip);
        assertTrue(mempool.bodyTxs().isEmpty(), "nothing for the forge to splice");
      }
    }
  }

  /** The block-body decoder: the block is refused, the transaction is not contained. */
  @Test
  void theBlockBodyDecoderRefusesTheBlockInsteadOfContainingTheTransaction() {
    Transaction.Input input = new Transaction.Input(H32, 0);
    byte[] goodBody = spendBody(input, VALID);
    List<byte[]> good =
        List.of(
            cat(hex("81"), goodBody),
            cat(hex("81"), signedWitnessSet(goodBody)),
            hex("a0"),
            hex("80"));
    assertTrue(ConwayBlockBody.decode(good).transactions().get(0).decoded());
    for (var s : malformed().entrySet()) {
      byte[] body = spendBody(input, s.getValue());
      List<byte[]> segments =
          List.of(
              cat(hex("81"), body), cat(hex("81"), signedWitnessSet(body)), hex("a0"), hex("80"));
      assertThrows(CborException.class, () -> ConwayBlockBody.decode(segments), s.getKey());
    }
  }

  /** The Dijkstra non-segregated block body: the same refusal. */
  @Test
  void theNonSegregatedBlockBodyRefusesTheBlockToo() {
    for (var s : malformed().entrySet()) {
      byte[] body = spendBody(new Transaction.Input(H32, 0), s.getValue());
      CborWriter w = new CborWriter().writeArrayHeader(4).writeNull().writeArrayHeader(1);
      w.writeArrayHeader(3).writeEncoded(body).writeEncoded(hex("a0")).writeNull();
      w.writeNull().writeNull();
      byte[] block = w.toByteArray();
      assertThrows(
          CborException.class, () -> ConwayBlockBody.decodeNonSegregated(block), s.getKey());
      assertThrows(
          CborException.class,
          () -> ConwayBlockBody.decodeNonSegregated(block, DIJKSTRA_MAJOR),
          s.getKey());
    }
  }

  /**
   * Stored data at rest is read without throwing: the stored-output read ({@code
   * ConwayTx.decodeTxOutEntry}, the UTxO snapshot and LSM reads) never applies the gate. A script
   * it cannot read leaves no script and is counted.
   */
  @Test
  void theStoredOutputReadIsNotGatedAndCountsWhatItCannotRead() {
    long before = ConwayOutputCodec.unreadableStoredScripts();
    int unreadable = 0;
    for (var s : malformed().entrySet()) {
      if (!typedReaderChecksIt(s.getKey())) {
        continue;
      }
      byte[] stored = outputWith(s.getValue());
      UtxoEntry entry = assertDoesNotThrow(() -> ConwayTx.decodeTxOutEntry(stored), s.getKey());
      assertEquals(1_000_000L, entry.coin());
      if (!s.getKey().equals("unknown type")) { // an unknown small type keeps its hash (old read)
        assertNull(entry.referenceScriptHash(), s.getKey());
        assertNull(entry.referenceNativeScript(), s.getKey());
      }
      unreadable++;
    }
    assertEquals(before + unreadable, ConwayOutputCodec.unreadableStoredScripts());
    long clean = ConwayOutputCodec.unreadableStoredScripts();
    assertNotNull(ConwayTx.decodeTxOutEntry(outputWith(VALID)).referenceNativeScript());
    assertEquals(clean, ConwayOutputCodec.unreadableStoredScripts());
  }

  private static NativeScript.All allOfTwo(byte[] content) {
    UtxoEntry entry = ConwayTx.decodeTxOutEntry(outputWith(content));
    assertNotNull(entry.referenceNativeScript(), "the script must be read");
    NativeScript.All all =
        assertInstanceOf(NativeScript.All.class, entry.referenceNativeScript().script());
    return all;
  }

  /**
   * Part B: a valid native reference script is read whole, whichever way its records are spelled.
   * The three spellings are one script (all-of {@code [kh1, kh2]}); two of them were lost or
   * misread by the typed reader before.
   */
  @Test
  void aValidNativeReferenceScriptIsReadWholeInEverySpelling() {
    byte[] definite = nativeContent(cat(hex("8201"), hex("82"), sig(KH1), sig(KH2)));
    byte[] indefiniteSub =
        nativeContent(cat(hex("8201"), hex("82"), hex("9f00"), bstr(KH1), hex("ff"), sig(KH2)));
    byte[] indefiniteList =
        nativeContent(
            cat(hex("8201"), hex("9f"), hex("9f00"), bstr(KH1), hex("ff"), sig(KH2), hex("ff")));
    byte[] indefiniteOuter =
        cat(hex("9f00"), cat(hex("8201"), hex("82"), sig(KH1), sig(KH2)), hex("ff"));
    for (byte[] content : List.of(definite, indefiniteSub, indefiniteList, indefiniteOuter)) {
      NativeScript.All all = allOfTwo(content);
      assertEquals(2, all.scripts().size());
      assertArrayEquals(
          KH1, assertInstanceOf(NativeScript.Signature.class, all.scripts().get(0)).keyHash());
      assertArrayEquals(
          KH2, assertInstanceOf(NativeScript.Signature.class, all.scripts().get(1)).keyHash());
      // And the wire reads it, at both versions, to the same script.
      for (int major : new int[] {MAINNET_MAJOR, DIJKSTRA_MAJOR}) {
        assertDoesNotThrow(
            () ->
                ConwayTx.decodeTransaction(
                    txWithBody(bodyWithOutputs(outputWith(content))), major));
      }
    }
    // The hash of the script is the same for every spelling of the inner records only when the
    // bytes are the same: the hash is over the verbatim bytes, so each spelling has its own.
    assertNotNull(ConwayTx.decodeTxOutEntry(outputWith(definite)).referenceScriptHash());
  }

  /** A definite record count that is not the tag's size is refused (decodeRecordSum). */
  @Test
  void aNativeScriptRecordOfTheWrongDefiniteSizeIsNotRead() {
    assertThrows(
        RuntimeException.class,
        () -> NativeScript.decode(cat(hex("83"), hex("00"), bstr(KH1), hex("00"))));
    assertThrows(RuntimeException.class, () -> NativeScript.decode(cat(hex("8100"))));
    assertThrows(
        RuntimeException.class,
        () -> NativeScript.decode(cat(hex("82"), hex("03"), hex("00"), hex("80"))));
    assertDoesNotThrow(() -> NativeScript.decode(sig(KH1)));
    assertDoesNotThrow(
        () -> NativeScript.decode(cat(hex("83"), hex("03"), hex("01"), hex("81"), sig(KH1))));
  }

  /**
   * Dijkstra only: the guard script (native tag 6) and Plutus V4 are valid at decoder version 12.
   * The typed reader carries the guard script's hash and no script, and reads Plutus V4 as a
   * PlutusV4 script (X50: cardano-ledger {@code a8202cd7f3} and {@code d93c6546}, {@code
   * Alonzo/Scripts.hs:756}, {@code Dijkstra/Scripts.hs:471-476}); the wire refuses both below 12.
   */
  @Test
  void theGuardScriptIsCarriedByHashAndPlutusV4IsTypedAtVersion12AndBothAreRefusedBelow() {
    byte[] guardScript = cat(hex("8206"), cat(hex("8200"), bstr(KH1)));
    byte[] guard = nativeContent(guardScript);
    byte[] v4Bytes = filled(10, 0x33);
    byte[] v4 = cat(hex("8204"), bstr(v4Bytes));
    for (byte[] content : List.of(guard, v4)) {
      byte[] t = txWithBody(bodyWithOutputs(outputWith(content)));
      assertThrows(CborException.class, () -> ConwayTx.decodeTransaction(t, MAINNET_MAJOR));
      assertDoesNotThrow(() -> ConwayTx.decodeTransaction(t, DIJKSTRA_MAJOR));
    }
    UtxoEntry g = ConwayTx.decodeTxOutEntry(outputWith(guard));
    assertNull(g.referenceNativeScript());
    assertArrayEquals(Blake2b.hash224(cat(hex("00"), guardScript)), g.referenceScriptHash());
    UtxoEntry p = ConwayTx.decodeTxOutEntry(outputWith(v4));
    assertNotNull(p.referenceScript());
    assertEquals(WitnessSet.PlutusScript.Language.V4, p.referenceScript().language());
    assertArrayEquals(v4Bytes, p.referenceScript().cbor());
    assertArrayEquals(Blake2b.hash224(cat(hex("04"), v4Bytes)), p.referenceScriptHash());
    // The typed body reader (no version) does not throw on them.
    assertDoesNotThrow(() -> ConwayTx.decodeBody(bodyWithOutputs(outputWith(guard)), false));
    assertDoesNotThrow(() -> ConwayTx.decodeBody(bodyWithOutputs(outputWith(v4)), false));
    // A guard that is malformed (a hash of 27 bytes) is refused at 12.
    byte[] badGuard = nativeContent(cat(hex("8206"), cat(hex("8200"), bstr(filled(27, 0x11)))));
    assertThrows(
        CborException.class,
        () ->
            ConwayTx.decodeTransaction(
                txWithBody(bodyWithOutputs(outputWith(badGuard))), DIJKSTRA_MAJOR));
  }

  /** The monitor now re-asserts the grammar: it fires on the malformed scripts and no others. */
  @Test
  void theStrictMonitorAgreesWithTheGate() {
    for (var s : malformed().entrySet()) {
      for (var p : bodies(s.getValue()).entrySet()) {
        assertThrows(RuntimeException.class, () -> StrictRefScriptCheck.inspect(p.getValue()));
      }
    }
    // Valid forms the earlier hand-written check refused: an indefinite [type, script] record,
    // and a key hash that is not 28 bytes is now refused.
    byte[] indefiniteOuter = cat(hex("9f00"), sig(KH1), hex("ff"));
    for (var p : bodies(indefiniteOuter).entrySet()) {
      assertDoesNotThrow(() -> StrictRefScriptCheck.inspect(p.getValue()), p.getKey());
    }
  }
}
