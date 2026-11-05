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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxAdmission;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.node.localclient.LedgerHandleTxApplier;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A Dijkstra guard native script (tag 6, {@code RequireGuard}) stored as a reference script keeps
 * its hash and has no tree ({@code ConwayOutputCodec} cannot build one). Phase 1 counts that hash
 * as a provider. Phase 2 must count it too, or a transaction upstream accepts is refused with
 * {@code MISSING_SCRIPT}.
 *
 * <p>The stored-output reader is what drops the tree, so every reference fixture is decoded with
 * {@link ConwayTx#decodeTxOutEntry}. An entry that carries script bytes and no hash stays
 * unreadable; that refusal lives in {@code Regression_p2ref_eb_closure_reference_script_phase2}.
 */
final class Regression_f1_guard_native_reference_is_a_phase2_provider {

  private static final byte[] SEED = filled(32, 0x11);
  private static final byte[] KEY_HASH = Blake2b.hash224(Ed25519.derivePublicKey(SEED));
  private static final byte[] SPEND = filled(32, 0xA1);
  private static final byte[] REFERENCE = filled(32, 0xB2);
  private static final byte[] SUB_SPEND = filled(32, 0xA3);
  private static final long SLOT = 42L;
  private static final long TWO_ADA = 2_000_000L;
  private static final long OUT = 1_800_000L;
  private static final long FEE = 200_000L;

  /** {@code [6, [0, KH]]}: satisfied when the key-hash credential KH is a guard. */
  private static final byte[] GUARD_SCRIPT = requireGuard(KEY_HASH);

  /** {@code [0, KH]}: a signature script, which the stored-output reader can build a tree for. */
  private static final byte[] SIGNATURE_SCRIPT = requireSignature(KEY_HASH);

  @BeforeEach
  void arm() {
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.INSTANCE);
    LeiosPrototype.arm(LeiosPrototype.W42);
  }

  @AfterEach
  void disarm() {
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
  }

  /** (+) Guard by reference, guard satisfied: the EB applier folds the spend. */
  @Test
  void satisfiedGuardByReferenceFoldsOnTheApplier(@TempDir Path dir) throws Exception {
    UtxoEntry reference = decodedReference(GUARD_SCRIPT);
    assertNull(reference.referenceNativeScript(), "tag 6 keeps a hash and no tree");
    assertNotNull(reference.referenceScriptHash());
    try (LsmUtxoStore store = store(dir, GUARD_SCRIPT, false)) {
      byte[] rawBody = body(true, false);
      LedgerHandle next = applier().apply(LedgerHandle.base(store), closure(rawBody, vkeysOnly(rawBody)));
      assertTrue(next.get(SPEND, 0).isEmpty(), "the folded entry spends its script-locked input");
      assertTrue(next.get(REFERENCE, 0).isPresent(), "a reference input is never spent");
    }
  }

  /**
   * (+) The same spend, admitted by the mempool. A sub-transaction is what makes the Dijkstra seam
   * claim it: a single-level body the Conway decoder accepts never reaches {@code DijkstraPhase2}.
   */
  @Test
  void satisfiedGuardByReferenceIsAdmitted() {
    Map<Transaction.Input, UtxoEntry> utxo = view(GUARD_SCRIPT, true);
    assertNull(utxo.get(new Transaction.Input(REFERENCE, 0)).referenceNativeScript());
    byte[] rawBody = body(true, true);
    Mempool.Result result = admit(utxo, DijkstraSubTxWire.tx3(rawBody, vkeysOnly(rawBody)));
    assertInstanceOf(
        Mempool.Accepted.class, result, () -> "guard by reference must be admitted: " + result);
  }

  /** (+) The same guard carried in the witness set, not by reference. */
  @Test
  void satisfiedGuardAsWitnessFoldsOnTheApplier(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = store(dir, GUARD_SCRIPT, false)) {
      // The spend is script-locked; the reference output is present but the body does not read it.
      byte[] rawBody = body(false, false);
      LedgerHandle next =
          applier()
              .apply(
                  LedgerHandle.base(store),
                  closure(rawBody, witnessesWithScript(rawBody, GUARD_SCRIPT)));
      assertTrue(next.get(SPEND, 0).isEmpty(), "a witnessed guard script spends its input");
    }
  }

  /** (+) A plain signature script by reference, whose tree the stored-output reader does build. */
  @Test
  void plainNativeByReferenceFoldsOnTheApplier(@TempDir Path dir) throws Exception {
    UtxoEntry reference = decodedReference(SIGNATURE_SCRIPT);
    assertNotNull(reference.referenceNativeScript());
    assertNotNull(reference.referenceNativeScript().script());
    try (LsmUtxoStore store = store(dir, SIGNATURE_SCRIPT, false)) {
      byte[] rawBody = body(true, false);
      LedgerHandle next = applier().apply(LedgerHandle.base(store), closure(rawBody, vkeysOnly(rawBody)));
      assertTrue(next.get(SPEND, 0).isEmpty(), "a signature script by reference spends its input");
    }
  }

  /**
   * (+) The block phase-2 path, Dijkstra arm: the guard-by-reference spend plus one sub-transaction
   * is no divergence. A single-level body is decoded by Conway and never reaches this arm.
   */
  @Test
  void satisfiedGuardByReferenceWithASubTransactionIsNoBlockDivergence() {
    byte[] rawBody = body(true, true);
    ConwayBlockBody block = block(DijkstraSubTxWire.tx3(rawBody, vkeysOnly(rawBody)));
    assertTrue(!block.transactions().get(0).decoded(), "a hierarchy stays on the Dijkstra arm");
    BlockValidator validator = blockValidator(view(GUARD_SCRIPT, true));
    List<String> divergences = validator.phase2Divergences(block);
    assertEquals(List.of(), divergences, divergences.toString());
  }

  // ---- fixtures -------------------------------------------------------------------------------

  private static LedgerHandleTxApplier applier() {
    return new LedgerHandleTxApplier(
        SLOT, new ProtocolParams(0, 0), -1, CertState.EMPTY, GovState.seeded(Map.of(), Map.of()), true);
  }

  private static Mempool.Result admit(Map<Transaction.Input, UtxoEntry> utxo, byte[] entry) {
    Mempool pool = new Mempool(new HashMap<>(utxo), new ProtocolParams(0, 0), -1, 1_000_000);
    pool.setDijkstraTip(() -> true);
    pool.setTxAdmissionSeam(DijkstraTxAdmission.of(LeiosPrototype.W42));
    pool.setFullValidation(new HashMap<>(utxo), new ProtocolParams(0, 0), -1, SlotTime.of(0, 0));
    pool.setPhase2Enforce(true);
    return pool.admit(entry);
  }

  private static BlockValidator blockValidator(Map<Transaction.Input, UtxoEntry> utxo) {
    BlockValidator validator = new BlockValidator(utxo, new ProtocolParams(0, 0), -1, false);
    validator.setLeiosPrototype(LeiosPrototype.W42);
    validator.setEnactedProtocolMajor(() -> 12);
    validator.setSlotTime(SlotTime.of(1_782_864_000_000L, 0));
    return validator;
  }

  /**
   * Top body. {@code byReference} reads {@link #REFERENCE}. {@code withSub} spends {@link
   * #SUB_SPEND} in one key-locked sub-transaction, which is what keeps the block on the Dijkstra
   * arm. The spend is locked by {@code script}'s hash; the caller stores that script.
   */
  private static byte[] body(boolean byReference, boolean withSub) {
    Map<Integer, byte[]> fields = new HashMap<>();
    fields.put(0, DijkstraSubTxWire.inputSet(SPEND, 0));
    fields.put(1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(keyAddress(), OUT)));
    fields.put(2, new CborWriter().writeUInt(FEE).toByteArray());
    fields.put(14, guards(KEY_HASH));
    if (byReference) {
      fields.put(18, DijkstraSubTxWire.inputSet(REFERENCE, 0));
    }
    if (withSub) {
      byte[] sub =
          DijkstraSubTxWire.subTransactionBody(SUB_SPEND, 0, keyAddress(), TWO_ADA);
      byte[] subTx = DijkstraSubTxWire.tx3(sub, vkeysOnly(sub));
      fields.put(23, DijkstraSubTxWire.subTransactionSet(List.of(subTx)));
    }
    return DijkstraSubTxWire.body(fields);
  }

  /** A 4-element closure entry, {@code is_valid = true}. */
  private static byte[] closure(byte[] rawBody, byte[] witnesses) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(rawBody)
        .writeEncoded(witnesses)
        .writeNull()
        .writeBool(true)
        .toByteArray();
  }

  private static byte[] vkeysOnly(byte[] signedBytes) {
    return new CborWriter().writeMapHeader(1).writeUInt(0).writeEncoded(vkey(signedBytes)).toByteArray();
  }

  /** Witness key 0 (the vkey) and key 1 (the native script). */
  private static byte[] witnessesWithScript(byte[] signedBytes, byte[] script) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeEncoded(vkey(signedBytes))
        .writeUInt(1)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeEncoded(script)
        .toByteArray();
  }

  private static byte[] vkey(byte[] signedBytes) {
    byte[] id = Blake2b.hash256(signedBytes);
    return new CborWriter()
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(Ed25519.derivePublicKey(SEED))
        .writeBytes(Ed25519.sign(SEED, id))
        .toByteArray();
  }

  /** {@code 258([[0, keyHash]])}: one key-hash guard. */
  private static byte[] guards(byte[] keyHash) {
    return new CborWriter()
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(keyHash)
        .toByteArray();
  }

  private static ConwayBlockBody block(byte[] transaction) {
    byte[] txs = new CborWriter().writeArrayHeader(1).writeEncoded(transaction).toByteArray();
    byte[] body =
        new CborWriter()
            .writeArrayHeader(4)
            .writeNull()
            .writeEncoded(txs)
            .writeNull()
            .writeNull()
            .toByteArray();
    return ConwayBlockBody.decodeNonSegregated(body, 12, DijkstraTxLevels.INSTANCE);
  }

  private static LsmUtxoStore store(Path dir, byte[] lockingScript, boolean withSub) throws IOException {
    LsmUtxoStore store = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY);
    store.put(SPEND, 0, DijkstraSubTxWire.txOut(scriptAddress(nativeHash(lockingScript)), TWO_ADA), 5);
    store.put(REFERENCE, 0, referenceOutput(lockingScript), 5);
    if (withSub) {
      store.put(SUB_SPEND, 0, DijkstraSubTxWire.txOut(keyAddress(), TWO_ADA), 5);
    }
    store.flush(5);
    return store;
  }

  private static Map<Transaction.Input, UtxoEntry> view(byte[] lockingScript, boolean withSub) {
    Map<Transaction.Input, UtxoEntry> utxo = new HashMap<>();
    utxo.put(
        new Transaction.Input(SPEND, 0),
        ConwayTx.decodeTxOutEntry(
            DijkstraSubTxWire.txOut(scriptAddress(nativeHash(lockingScript)), TWO_ADA)));
    utxo.put(new Transaction.Input(REFERENCE, 0), decodedReference(lockingScript));
    if (withSub) {
      utxo.put(
          new Transaction.Input(SUB_SPEND, 0),
          ConwayTx.decodeTxOutEntry(DijkstraSubTxWire.txOut(keyAddress(), TWO_ADA)));
    }
    return utxo;
  }

  private static UtxoEntry decodedReference(byte[] nativeScript) {
    UtxoEntry entry = ConwayTx.decodeTxOutEntry(referenceOutput(nativeScript));
    assertArrayEquals(nativeHash(nativeScript), entry.referenceScriptHash());
    return entry;
  }

  /** {@code {0: address, 1: coin, 3: #6.24(bytes .cbor [0, native])}}. */
  private static byte[] referenceOutput(byte[] nativeScript) {
    byte[] content =
        new CborWriter().writeArrayHeader(2).writeUInt(0).writeEncoded(nativeScript).toByteArray();
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(keyAddress())
        .writeUInt(1)
        .writeUInt(10_000_000L)
        .writeUInt(3)
        .writeTag(24)
        .writeBytes(content)
        .toByteArray();
  }

  /** {@code [6, [0, keyHash]]}. */
  private static byte[] requireGuard(byte[] keyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(6)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(keyHash)
        .toByteArray();
  }

  /** {@code [0, keyHash]}. */
  private static byte[] requireSignature(byte[] keyHash) {
    return new CborWriter().writeArrayHeader(2).writeUInt(0).writeBytes(keyHash).toByteArray();
  }

  /** Blake2b-224 of the native-script language tag and the script bytes. */
  private static byte[] nativeHash(byte[] script) {
    byte[] tagged = new byte[script.length + 1];
    tagged[0] = 0x00;
    System.arraycopy(script, 0, tagged, 1, script.length);
    return Blake2b.hash224(tagged);
  }

  private static byte[] scriptAddress(byte[] scriptHash) {
    byte[] address = new byte[29];
    address[0] = 0x70;
    System.arraycopy(scriptHash, 0, address, 1, 28);
    return address;
  }

  private static byte[] keyAddress() {
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(KEY_HASH, 0, address, 1, 28);
    return address;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
