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
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.ADDR;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.CONWAY;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.DIJKSTRA;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.segments;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.uint;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.TailFieldFixtures.Case;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The sub-script list of {@code script_all}, {@code script_any} and {@code script_n_of_k} is a
 * plain list: no CBOR tag may stand before it, the set tag 258 included.
 *
 * <p>cardano-ledger {@code a8202cd7f3}: the three arms read the list with {@code D (sequence <$>
 * decCBOR)} ({@code eras/allegra/impl/src/Cardano/Ledger/Allegra/Scripts.hs:240-242}), a {@code
 * StrictSeq} ({@code :181-183}), whose decoder is {@code decodeStrictSeq} ({@code
 * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:461-462}) = {@code
 * decodeCollection decodeListLenOrIndef} ({@code Decoding/Decoder.hs:1146-1147}). It never calls
 * {@code allowTag} ({@code Decoder.hs:1338-1345}), and {@code decodeListLenOrIndef} fails on any
 * token that is not a list head ("expected list len or indef", cborg 0.2.10.0 {@code
 * Codec/CBOR/Read.hs:1199, :2025}). The same lines at {@code cardano-ledger-conway-1.22.1.0}:
 * {@code Allegra/Scripts.hs:216-218}, {@code DecCBOR.hs:393-394}, {@code Decoder.hs:1100-1101}; the
 * Dijkstra script reads its lists the same way ({@code Dijkstra/Scripts.hs:296-305} at {@code
 * d93c6546}). The set tag is allowed on the witness set's <em>outer</em> set of scripts only
 * ({@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/TxWits.hs:690-701}).
 *
 * <p>A script hash is taken over the verbatim bytes, so a script that carries such a tag has a hash
 * of its own, which no node of the network can witness. Every input here is hand-built from the
 * rule's shape.
 */
final class NativeScriptSubListTagTest {

  private static final byte[] H32 = filled(32, 0x20);
  private static final byte[] SECRET = filled(32, 0x42);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SECRET);
  private static final byte[] KEY_HASH = Blake2b.hash224(VKEY);
  private static final long INPUT_COIN = 10_000_000;
  private static final long FEE = 1_000_000;

  /** {@code [0, addr_keyhash]}: satisfied by the signature of {@link #SECRET}. */
  private static final byte[] SIGNATURE = cat(hex("8200"), bstr(KEY_HASH));

  /** The list {@code [[0, addr_keyhash]]}, definite and indefinite. */
  private static Map<String, byte[]> lists() {
    Map<String, byte[]> m = new LinkedHashMap<>();
    m.put("definite list", cat(hex("81"), SIGNATURE));
    m.put("indefinite list", cat(hex("9f"), SIGNATURE, hex("ff")));
    return m;
  }

  /** The head bytes of a CBOR tag: the set tag and three that mean nothing here. */
  private static Map<String, byte[]> tags() {
    Map<String, byte[]> m = new LinkedHashMap<>();
    m.put("tag 258", hex("d90102"));
    m.put("tag 259", hex("d90103"));
    m.put("tag 24", hex("d818"));
    m.put("tag 6", hex("c6"));
    return m;
  }

  /**
   * The scripts that hold a sub-script list, around {@code list}: the three arms, then {@code
   * script_all} as an indefinite record and one level down.
   */
  private static Map<String, byte[]> containers(byte[] list) {
    Map<String, byte[]> m = new LinkedHashMap<>();
    m.put("script_all", cat(hex("8201"), list));
    m.put("script_any", cat(hex("8202"), list));
    m.put("script_n_of_k", cat(hex("830301"), list));
    m.put("script_all, indefinite record", cat(hex("9f01"), list, hex("ff")));
    m.put("script_all inside script_any", cat(hex("820281"), cat(hex("8201"), list)));
    return m;
  }

  /** Every container, with every tag before every spelling of its list. */
  private static Map<String, byte[]> taggedScripts() {
    Map<String, byte[]> m = new LinkedHashMap<>();
    for (var list : lists().entrySet()) {
      for (var tag : tags().entrySet()) {
        for (var c : containers(cat(tag.getValue(), list.getValue())).entrySet()) {
          m.put(c.getKey() + ", " + tag.getKey() + " before its " + list.getKey(), c.getValue());
        }
      }
    }
    return m;
  }

  /** Every container around every spelling of the untagged list. */
  private static Map<String, byte[]> plainScripts() {
    Map<String, byte[]> m = new LinkedHashMap<>();
    for (var list : lists().entrySet()) {
      for (var c : containers(list.getValue()).entrySet()) {
        m.put(c.getKey() + ", " + list.getKey(), c.getValue());
      }
    }
    return m;
  }

  /** {@code {1: [script]}}: a witness set of one native script. */
  private static byte[] witnessSetOf(byte[] script) {
    return cat(hex("a10181"), script);
  }

  private static Case caseOf(String name, byte[] script) {
    return new Case(name, "-", ConwayCborDatasetWrappers.MIN_BODY, witnessSetOf(script));
  }

  // ---- the decoders --------------------------------------------------------------------------

  /**
   * A tag before a sub-script list fails the decode ({@code Allegra/Scripts.hs:240-242}, {@code
   * Decoder.hs:1146-1147} at {@code a8202cd7f3}): in the witness set (key 1), on the wire at both
   * decoder versions, and in the reader the reference-script and auxiliary-data paths share.
   */
  @Test
  void aTagBeforeASubScriptListIsRefused() {
    for (var s : taggedScripts().entrySet()) {
      byte[] script = s.getValue();
      for (int major : new int[] {CONWAY, DIJKSTRA}) {
        String at = s.getKey() + " @" + major;
        assertThrows(
            CborException.class,
            () -> ConwayTx.decodeWitnessSet(witnessSetOf(script), major),
            "witness set: " + at);
        assertThrows(
            RuntimeException.class,
            () ->
                ConwayTx.decodeTransaction(
                    tx(ConwayCborDatasetWrappers.MIN_BODY, witnessSetOf(script), hex("f6")), major),
            "wire: " + at);
      }
      assertThrows(CborException.class, () -> NativeScript.decode(script), s.getKey());
    }
  }

  /**
   * The valid neighbour: the same scripts without the tag decode, in both spellings of the list
   * ({@code decodeListLenOrIndef}), to the tree the signer satisfies, under the hash of their own
   * bytes; the wire and the block keep reading them.
   */
  @Test
  void theSameScriptsWithoutTheTagStillDecodeAndAreSatisfiedByTheSigner() {
    Set<String> signer = Set.of(HexFormat.of().formatHex(KEY_HASH));
    for (var s : plainScripts().entrySet()) {
      byte[] script = s.getValue();
      for (int major : new int[] {CONWAY, DIJKSTRA}) {
        String at = s.getKey() + " @" + major;
        WitnessSet witnesses =
            assertDoesNotThrow(() -> ConwayTx.decodeWitnessSet(witnessSetOf(script), major), at);
        assertEquals(1, witnesses.nativeScripts().size(), at);
        WitnessSet.NativeScriptWitness witness = witnesses.nativeScripts().get(0);
        assertArrayEquals(NativeScript.hashOf(script), witness.scriptHash(), at);
        assertArrayEquals(script, witness.rawScript(), at);
        assertTrue(
            witness.script().satisfied(signer, OptionalLong.empty(), OptionalLong.empty()), at);
        assertFalse(
            witness.script().satisfied(Set.of(), OptionalLong.empty(), OptionalLong.empty()), at);
        TailFieldFixtures.assertWireAccepted(caseOf(s.getKey(), script), major);
      }
      TailFieldFixtures.assertBlockDecoded(caseOf(s.getKey(), script));
      assertDoesNotThrow(() -> NativeScript.decode(script), s.getKey());
    }
  }

  /**
   * The set tag belongs to the witness set's outer set of scripts ({@code allowTag setTag}, {@code
   * Alonzo/TxWits.hs:690-701} at {@code a8202cd7f3}): {@code {1: 258([script])}} keeps decoding.
   */
  @Test
  void theSetTagOnTheOuterSetOfScriptsIsStillRead() {
    byte[] script = cat(hex("8201"), hex("81"), SIGNATURE);
    byte[] witnesses = cat(hex("a101d9010281"), script);
    for (int major : new int[] {CONWAY, DIJKSTRA}) {
      WitnessSet decoded =
          assertDoesNotThrow(() -> ConwayTx.decodeWitnessSet(witnesses, major), "@" + major);
      assertEquals(1, decoded.nativeScripts().size(), "@" + major);
      assertArrayEquals(script, decoded.nativeScripts().get(0).rawScript(), "@" + major);
    }
  }

  // ---- the mempool and the forge -------------------------------------------------------------

  /** One input spent into one output: {@code {0: [input], 1: [[addr, coin]], 2: fee}}. */
  private static byte[] spendBody() {
    return cat(
        hex("a30081"),
        hex("82"),
        bstr(H32),
        hex("00"),
        hex("0181"),
        hex("82"),
        bstr(ADDR),
        uint(INPUT_COIN - FEE),
        hex("02"),
        uint(FEE));
  }

  /** {@code {0: [[vkey, signature]], 1: [script]}}: the signer's witness and the script. */
  private static byte[] signedWitnessSet(byte[] body, byte[] script) {
    byte[] signature = Ed25519.sign(SECRET, Blake2b.hash256(body));
    return cat(hex("a2008182"), bstr(VKEY), bstr(signature), hex("0181"), script);
  }

  private static byte[] signed(byte[] script, boolean dijkstraTip) {
    byte[] body = spendBody();
    byte[] witnesses = signedWitnessSet(body, script);
    return dijkstraTip
        ? cat(hex("83"), body, witnesses, hex("f6"))
        : tx(body, witnesses, hex("f6"));
  }

  /** A forge-safe mempool whose only output is locked by the hash of {@code script}'s bytes. */
  private static Mempool mempoolLockedBy(byte[] script, boolean dijkstraTip) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(H32, 0),
        new UtxoEntry(
            INPUT_COIN, Credential.scriptHash(NativeScript.hashOf(script)), MultiAsset.EMPTY));
    Mempool mempool = new Mempool(utxo, new ProtocolParams(44, 155_381), 1, 1 << 20);
    if (dijkstraTip) {
      mempool.setDijkstraTip(() -> true);
      assertEquals(12, mempool.protocolMajor());
    }
    assertTrue(mempool.isFullValidationEnabled(), "a ledger-backed, forge-safe mempool");
    return mempool;
  }

  /**
   * An output locked by the hash of a script that tags its sub-script list cannot be spent: the
   * transaction that presents the script and the signer's signature is malformed ({@code
   * Allegra/Scripts.hs:240-242}, {@code Decoder.hs:1146-1147} at {@code a8202cd7f3}), on a Conway
   * tip and on a Dijkstra tip, and the forge has nothing to splice.
   */
  @Test
  void aSpendThatPresentsAScriptWithATaggedSubListIsNotAdmitted() {
    for (boolean dijkstraTip : new boolean[] {false, true}) {
      for (var tag : tags().entrySet()) {
        byte[] script = cat(hex("8201"), tag.getValue(), hex("81"), SIGNATURE);
        String at = tag.getKey() + ", dijkstra tip " + dijkstraTip;
        Mempool mempool = mempoolLockedBy(script, dijkstraTip);
        Mempool.Rejected rejected =
            assertInstanceOf(
                Mempool.Rejected.class, mempool.admit(signed(script, dijkstraTip)), at);
        assertTrue(rejected.reason().startsWith("malformed transaction"), rejected.reason());
        assertTrue(mempool.bodyTxs().isEmpty(), "nothing for the forge to splice: " + at);
      }
    }
  }

  /** The valid neighbour: the spend that presents the untagged script is admitted. */
  @Test
  void theSpendThatPresentsTheUntaggedScriptIsAdmitted() {
    byte[] script = cat(hex("8201"), hex("81"), SIGNATURE);
    for (boolean dijkstraTip : new boolean[] {false, true}) {
      Mempool mempool = mempoolLockedBy(script, dijkstraTip);
      assertInstanceOf(
          Mempool.Accepted.class,
          mempool.admit(signed(script, dijkstraTip)),
          "dijkstra tip " + dijkstraTip);
      assertEquals(1, mempool.bodyTxs().size(), "dijkstra tip " + dijkstraTip);
    }
  }

  // ---- the block path ------------------------------------------------------------------------

  /**
   * A block body that carries the tagged script does not type it. The refusal is one of the
   * decoder's own ({@link CborException}), so {@link ConwayBlockBody} contains the transaction as
   * undecodable, as it contains every refusal other than {@link TxFieldRefused}: nothing of the
   * transaction is applied and no script is there to satisfy.
   */
  @Test
  void aBlockBodyDoesNotTypeAScriptWithATaggedSubList() {
    for (var s : taggedScripts().entrySet()) {
      ConwayBlockBody body =
          assertDoesNotThrow(
              () -> ConwayBlockBody.decode(segments(caseOf(s.getKey(), s.getValue()))), s.getKey());
      ConwayBlockBody.BlockTransaction transaction = body.transactions().get(0);
      assertFalse(transaction.decoded(), s.getKey());
      assertInstanceOf(CborException.class, transaction.decodeFailure(), s.getKey());
      assertTrue(transaction.witnessSet().nativeScripts().isEmpty(), s.getKey());
    }
  }

  // ---- reference scripts ---------------------------------------------------------------------

  /** A post-Alonzo output {@code {0: addr, 1: coin, 3: #6.24(bytes .cbor [0, script])}}. */
  private static byte[] outputWithReferenceScript(byte[] script) {
    return cat(
        hex("a300"),
        bstr(ADDR),
        hex("01"),
        hex("1a000f4240"),
        hex("03"),
        cborInCbor(cat(hex("8200"), script)));
  }

  private static byte[] bodyWithOutput(byte[] output) {
    return cat(hex("a300800181"), output, hex("0200"));
  }

  /**
   * A reference script is the same script ({@code decodeCIC "Script"}, {@code Babbage/TxOut.hs:
   * 769-776}; {@code Alonzo/Scripts.hs:728-759} at {@code a8202cd7f3}), so the same tag fails the
   * transaction on the wire and the block as a block: the transaction-part walk refuses it there
   * (it did before the typed reader did). The untagged script is read. The stored output read does
   * not throw: a script it cannot read leaves no script and is counted, where the typed reader used
   * to hand back the script behind the tag.
   */
  @Test
  void aReferenceScriptWithATaggedSubListIsRefusedAndNotReadFromAStoredOutput() {
    byte[] plain = cat(hex("8201"), hex("81"), SIGNATURE);
    byte[] plainBody = bodyWithOutput(outputWithReferenceScript(plain));
    for (int major : new int[] {CONWAY, DIJKSTRA}) {
      assertDoesNotThrow(() -> ConwayTx.decodeTransaction(txWithBody(plainBody), major));
    }
    assertTrue(
        ConwayBlockBody.decode(segments(new Case("plain", "-", plainBody, hex("a0"))))
            .transactions()
            .get(0)
            .decoded());
    assertNotNull(
        ConwayTx.decodeTxOutEntry(outputWithReferenceScript(plain)).referenceNativeScript());

    for (var s : taggedScripts().entrySet()) {
      byte[] output = outputWithReferenceScript(s.getValue());
      byte[] body = bodyWithOutput(output);
      for (int major : new int[] {CONWAY, DIJKSTRA}) {
        assertThrows(
            RuntimeException.class,
            () -> ConwayTx.decodeTransaction(txWithBody(body), major),
            s.getKey() + " @" + major);
      }
      assertThrows(
          CborException.class,
          () -> ConwayBlockBody.decode(segments(new Case(s.getKey(), "-", body, hex("a0")))),
          s.getKey());
      long before = ConwayOutputCodec.unreadableStoredScripts();
      UtxoEntry stored = assertDoesNotThrow(() -> ConwayTx.decodeTxOutEntry(output), s.getKey());
      assertEquals(1_000_000L, stored.coin(), s.getKey());
      assertNull(stored.referenceNativeScript(), s.getKey());
      assertNull(stored.referenceScriptHash(), s.getKey());
      assertEquals(before + 1, ConwayOutputCodec.unreadableStoredScripts(), s.getKey());
    }
  }
}
