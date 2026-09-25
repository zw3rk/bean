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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression (review finding <b>D-REFTYPE</b>, the L-W35 class): small wire discriminants and keys
 * were read with a narrowing {@code (int) readUInt()}, so a value above 2<sup>32</sup> kept only
 * its low 32 bits and aliased onto a legal one. Every site now validates the full argument before
 * narrowing ({@code StrictCborReader.readSmallTag}). The bound at each site is the widest domain
 * that cannot alias: in-domain values (including unknown-but-small ones bean tolerates) decode
 * exactly as before.
 *
 * <p>Upstream bounds, cardano-ledger {@code a8202cd7f3}:
 *
 * <ul>
 *   <li>{@code script_ref} type: {@code Summands "AlonzoScript"} over a {@code Word} tag, with
 *       {@code Invalid} on anything but 0..3 ({@code Alonzo/Scripts.hs}). bean keeps its documented
 *       leniency for an unparseable {@code script_ref} ({@code RefScript.NONE}, monitored by {@code
 *       StrictRefScriptCheck}); the bound here is 255, the byte the type becomes in the script-hash
 *       preimage.
 *   <li>cost-model language: {@code mkCostModelsLenient :: Map Word8 [Int64]} ({@code
 *       Plutus/CostModels.hs:426}) — a {@code Word8} key, unknown languages retained.
 *   <li>{@code protocol_param_update} key: {@code SparseKeyed} over a {@code Word} key that fails
 *       on any key it does not know; bean classifies keys itself, so the bound is a non-negative
 *       {@code int}.
 *   <li>bean's own snapshot formats ({@code LedgerSnapshot}, {@code CertState}): each tag is
 *       bounded by the values the matching {@code encode} writes; the reference-script
 *       <b>length</b> by a non-negative {@code int} (every writer emits {@code int refScriptSize}).
 *   <li>the snapshot's upstream {@code DRep} key: {@code decodeRecordSum} over 0..3.
 * </ul>
 */
final class Regression_d_reftype_wire_discriminant_narrowing {

  private static final long ALIAS = 0x1_0000_0000L; // low 32 bits = 0

  private static byte[] hash(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final byte[] ADDRESS = enterpriseAddress();

  private static byte[] enterpriseAddress() {
    byte[] a = new byte[29];
    a[0] = 0x60; // testnet enterprise, key payment credential
    Arrays.fill(a, 1, 29, (byte) 0x11);
    return a;
  }

  private static final byte[] NATIVE_SCRIPT = {(byte) 0x82, 0x01, (byte) 0x80}; // all-of []

  /** A map TxOut {0: addr, 1: 2 ADA, 3: #6.24([type, native_script])}. */
  private static byte[] txOutWithRefScript(long type) {
    return txOut(
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(type)
            .writeEncoded(NATIVE_SCRIPT)
            .toByteArray());
  }

  /** A map TxOut {0: addr, 1: 2 ADA, 3: #6.24([type, h'4d01'])}: the Plutus-shaped content arm. */
  private static byte[] txOutWithBytesRefScript(long type) {
    return txOut(
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(type)
            .writeBytes(new byte[] {0x4d, 0x01})
            .toByteArray());
  }

  private static byte[] txOut(byte[] inner) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(ADDRESS)
        .writeUInt(1)
        .writeUInt(2_000_000)
        .writeUInt(3)
        .writeCborInCbor(inner)
        .toByteArray();
  }

  // ─────────────────────────────── script_ref type (every block) ───────────────────────────────

  @Test
  void anAliasedScriptRefTypeIsNotANativeReferenceProvider() {
    byte[] out = txOutWithRefScript(ALIAS);
    UtxoEntry entry = ConwayOutputCodec.decodeTxOutEntry(out);
    // Before: type narrowed to 0, a full NativeScriptWitness that ScriptPurposePlan registers as
    // an active reference provider. Now the script_ref is unparseable, so no provider at all.
    assertNull(entry.referenceNativeScript(), "0x1_0000_0000 must not become a native script");
    assertNull(entry.referenceScriptHash());
    // The TX-3 fee surcharge charges the whole inner payload for an unparseable script_ref
    // (the safe direction), not the native script's size.
    int innerSize =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(ALIAS)
            .writeEncoded(NATIVE_SCRIPT)
            .toByteArray()
            .length;
    assertEquals(innerSize, entry.refScriptSize());
  }

  @Test
  void aScriptRefTypeOf256DoesNotAliasTheNativeHashTag() {
    UtxoEntry entry = ConwayOutputCodec.decodeTxOutEntry(txOutWithBytesRefScript(256));
    assertNull(entry.referenceNativeScript());
    assertNull(entry.referenceScriptHash(), "256 must not hash as tag byte 0");
  }

  @Test
  void aRealNativeReferenceScriptStillDecodes() {
    UtxoEntry entry = ConwayOutputCodec.decodeTxOutEntry(txOutWithRefScript(0));
    assertNotNull(entry.referenceNativeScript());
    byte[] tagged = new byte[NATIVE_SCRIPT.length + 1];
    System.arraycopy(NATIVE_SCRIPT, 0, tagged, 1, NATIVE_SCRIPT.length);
    assertArrayEquals(Blake2b.hash224(tagged), entry.referenceScriptHash());
    assertEquals(NATIVE_SCRIPT.length, entry.refScriptSize());
  }

  @Test
  void anUnknownSmallScriptRefTypeKeepsItsLenientDecode() {
    // Unchanged leniency for an in-byte unknown type: hash carried, no script.
    UtxoEntry entry = ConwayOutputCodec.decodeTxOutEntry(txOutWithBytesRefScript(9));
    assertNull(entry.referenceNativeScript());
    assertNotNull(entry.referenceScriptHash());
  }

  // ─────────────────────────────── cost-model language key ───────────────────────────────

  private static CostModels costModels(long key) {
    byte[] cbor =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(key)
            .writeArrayHeader(1)
            .writeInt(5)
            .toByteArray();
    return CostModels.decode(new CborReader(MemorySegment.ofArray(cbor)));
  }

  @Test
  void anAliasedCostModelLanguageIsRefused() {
    assertThrows(RuntimeException.class, () -> costModels(ALIAS + CostModels.PLUTUS_V1));
    assertThrows(RuntimeException.class, () -> costModels(256));
  }

  @Test
  void everyWord8CostModelLanguageStillDecodes() {
    assertTrue(costModels(CostModels.PLUTUS_V3).forLanguage(CostModels.PLUTUS_V3).isPresent());
    assertTrue(costModels(255).forLanguage(255).isPresent(), "unknown Word8 languages retained");
  }

  // ─────────────────────────────── protocol_param_update key ───────────────────────────────

  private static byte[] paramUpdate(long key) {
    return new CborWriter().writeMapHeader(1).writeUInt(key).writeUInt(44).toByteArray();
  }

  @Test
  void anAliasedParamUpdateKeyIsRefused() {
    assertThrows(
        RuntimeException.class, () -> UpdateProposals.decodeParamsUpdate(paramUpdate(ALIAS)));
    assertThrows(
        RuntimeException.class, () -> ScriptDataBuilder.changedParameters(paramUpdate(ALIAS)));
  }

  @Test
  void aRealParamUpdateKeyStillDecodes() {
    assertEquals(
        java.util.Set.of(0), UpdateProposals.decodeParamsUpdate(paramUpdate(0)).fields().keySet());
    assertNotNull(ScriptDataBuilder.changedParameters(paramUpdate(0)));
  }

  // ─────────────────────────────── bean's own snapshots ───────────────────────────────

  /** A v3 LedgerSnapshot of one entry, with the given credential tag and ref-script tuple. */
  private static byte[] ledgerSnapshot(long credTag, long refTag, long refSize) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(3)
        .writeUInt(42)
        .writeBytes(hash(32, 0x01))
        .writeArrayHeader(1)
        .writeArrayHeader(8)
        .writeBytes(hash(32, 0x02))
        .writeUInt(0)
        .writeUInt(2_000_000)
        .writeUInt(credTag)
        .writeBytes(hash(28, 0x03))
        .writeArrayHeader(0)
        .writeArrayHeader(4)
        .writeUInt(refTag)
        .writeBytes(new byte[0])
        .writeBytes(hash(28, 0x04))
        .writeUInt(refSize)
        .writeArrayHeader(5)
        .writeUInt(1)
        .writeBytes(new byte[0])
        .writeBytes(new byte[0])
        .writeUInt(0)
        .writeUInt(0)
        .toByteArray();
  }

  @Test
  void anAliasedSnapshotCredentialTagIsRefused() {
    assertThrows(
        RuntimeException.class, () -> LedgerSnapshot.decode(ledgerSnapshot(ALIAS + 1, 4, 3)));
  }

  @Test
  void anAliasedSnapshotRefScriptTagIsRefused() {
    assertThrows(
        RuntimeException.class, () -> LedgerSnapshot.decode(ledgerSnapshot(1, ALIAS + 4, 3)));
  }

  @Test
  void anAliasedSnapshotRefScriptLengthIsRefused() {
    // The LENGTH site: 0x1_0000_0003 used to reload as refScriptSize 3, silently undercharging the
    // TX-3 surcharge for that input after a resume.
    assertThrows(
        RuntimeException.class, () -> LedgerSnapshot.decode(ledgerSnapshot(1, 4, ALIAS + 3)));
    assertThrows(
        RuntimeException.class,
        () -> LedgerSnapshot.decode(ledgerSnapshot(1, 4, 0x8000_0000L)),
        "a length that is negative as an int never came from an encoder");
  }

  @Test
  void aSnapshotStillRoundTripsThroughEncode() {
    UtxoEntry entry =
        new UtxoEntry(
            2_000_000,
            Credential.keyHash(hash(28, 0x03)),
            null,
            MultiAsset.EMPTY,
            null,
            null,
            hash(28, 0x04),
            null,
            Integer.MAX_VALUE);
    Transaction.Input in = new Transaction.Input(hash(32, 0x02), 0);
    byte[] bytes = LedgerSnapshot.encode(new LedgerPoint(42, hash(32, 0x01)), Map.of(in, entry));
    UtxoEntry back = LedgerSnapshot.decode(bytes).utxo().get(in);
    assertEquals(Integer.MAX_VALUE, back.refScriptSize(), "the widest length still reloads");
    assertEquals(entry.paymentCredential(), back.paymentCredential());
  }

  private static byte[] certState(long stakeCredTag, long voteKind) {
    return new CborWriter()
        .writeArrayHeader(6)
        .writeUInt(2)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(stakeCredTag)
        .writeBytes(hash(28, 0x05))
        .writeUInt(2_000_000)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(1)
        .writeBytes(hash(28, 0x06))
        .writeUInt(voteKind)
        .toByteArray();
  }

  @Test
  void anAliasedCertStateTagIsRefused() {
    assertThrows(RuntimeException.class, () -> CertState.decode(certState(ALIAS + 2, 1)));
    assertThrows(RuntimeException.class, () -> CertState.decode(certState(2, ALIAS + 1)));
  }

  @Test
  void aCertStateWithRealTagsStillDecodes() {
    CertState s = CertState.decode(certState(2, 1));
    assertArrayEquals(s.encode(), CertState.decode(s.encode()).encode());
  }

  /** A minimal ConwayGovState whose pulser carries one DRep-distribution key [tag]. */
  private static byte[] govState(long drepTag) {
    CborWriter w = new CborWriter().writeArrayHeader(7);
    w.writeArrayHeader(2).writeArrayHeader(4); // proposals = [roots, omap]
    for (int i = 0; i < 4; i++) {
      w.writeArrayHeader(0); // SNothing root
    }
    w.writeArrayHeader(0); // empty omap
    w.writeArrayHeader(0); // committee = SNothing
    for (int i = 0; i < 4; i++) {
      w.writeUInt(0); // constitution, cur/prev/future pparams (skipped)
    }
    w.writeArrayHeader(2).writeArrayHeader(4).writeUInt(0); // pulser, psProposals
    w.writeMapHeader(1).writeArrayHeader(1).writeUInt(drepTag).writeUInt(7); // psDRepDistr
    w.writeMapHeader(0).writeMapHeader(0); // psDRepState, psPoolDistr
    w.writeUInt(0); // RatifyState (not read)
    return w.toByteArray();
  }

  @Test
  void anAliasedSnapshotDRepTagIsRefused() {
    assertThrows(RuntimeException.class, () -> SnapshotGovStateLoader.decode(govState(ALIAS + 2)));
  }

  @Test
  void aSnapshotDRepAbstainKeyStillDecodes() {
    assertEquals(
        7L,
        SnapshotGovStateLoader.decode(govState(2))
            .dRepDistribution()
            .stakeOf(new DelegationCerts.DRep.Abstain()));
  }
}
