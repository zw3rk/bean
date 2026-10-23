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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * CON7-1: Gate B's closure applier judges Plutus. Phase-1 alone never runs a script, so an EB
 * closure entry whose guard script fails (or whose {@code is_valid} disagrees with the phase-2
 * verdict) used to fold into the speculative handle. From W41 on, the ledger-bearing applier also
 * runs Dijkstra Phase-2 and refuses the entry.
 */
final class Regression_con7_1_eb_closure_dijkstra_phase2 {

  private static final byte[] SEED = filled(32, 0x11);
  private static final byte[] INPUT = filled(32, 0xA1);
  private static final byte[] COLLATERAL = filled(32, 0xC0);
  private static final byte[] KH = Blake2b.hash224(Ed25519.derivePublicKey(SEED));
  private static final long EB_SLOT = 42;

  /** {@code alwaysFailsNoDatum SPlutusV4}. */
  private static final String ALWAYS_FAILS_V4 =
      "584c0102009800aba1ab9cabd84888a64cc00920043758003223293370e90014800c880094a19900191000a45"
          + "32601200328009805000a50024928d280375400499319801a49035054350049a931";

  /** {@code alwaysSucceedsNoDatum SPlutusV4}. */
  private static final String ALWAYS_SUCCEEDS_V4 =
      "58590102003322232993370e90014800c880094a39900191000a4532600c00328009803800a500249285288993"
          + "19801a49035054350049a930dd54c9bac001914800c8a400645001006802400a6eb8c024004244440045742ae7"
          + "01";

  private static final HexFormat HEX = HexFormat.of();

  private static final WitnessSet.PlutusScript FAILS =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4, HEX.parseHex(ALWAYS_FAILS_V4));
  private static final WitnessSet.PlutusScript SUCCEEDS =
      new WitnessSet.PlutusScript(
          WitnessSet.PlutusScript.Language.V4, HEX.parseHex(ALWAYS_SUCCEEDS_V4));
  private static final byte[] REDEEMER = {0x00}; // I 0
  private static final long MEM = 14_000_000L;
  private static final long STEPS = 10_000_000_000L;

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  /**
   * (−) A phase-1-valid entry whose guard script always fails must not fold. Pre-fix the applier
   * never ran phase-2, so this entry applied cleanly.
   */
  @Test
  void aFailingGuardScriptRefusesTheClosureEntry(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    try (LsmUtxoStore store = seededBase(dir)) {
      LedgerHandleTxApplier applier = liveApplier();
      byte[] entry = signedTopLevel(guardedBody(FAILS), FAILS);

      ValidationException refused =
          assertThrows(
              ValidationException.class, () -> applier.apply(LedgerHandle.base(store), entry));
      assertTrue(
          refused.getMessage().contains("Phase-2"),
          "must be the phase-2 refusal, got: " + refused.getMessage());
    }
  }

  /** (+) A phase-1-valid entry whose guard script passes still folds. */
  @Test
  void aPassingGuardScriptStillFolds(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);
    try (LsmUtxoStore store = seededBase(dir)) {
      LedgerHandleTxApplier applier = liveApplier();
      byte[] entry = signedTopLevel(guardedBody(SUCCEEDS), SUCCEEDS);

      LedgerHandle next = applier.apply(LedgerHandle.base(store), entry);
      assertTrue(
          next.get(INPUT, 0).isEmpty(),
          "the folded entry spends its input on the successor handle");
    }
  }

  private static LedgerHandleTxApplier liveApplier() {
    // No setSlotTime: the scripts under test carry no validity interval, so the applier's default
    // schedule judges them exactly as an explicit one would (and the test also compiles against
    // the pre-fix applier, which has no setter, for the behavioural pre/post contrast).
    return new LedgerHandleTxApplier(
        EB_SLOT, pparams(), -1, CertState.EMPTY, GovState.seeded(Map.of(), Map.of()), true);
  }

  private static ProtocolParams pparams() {
    long[] v3 =
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    Map<Integer, long[]> models = new HashMap<>();
    models.put(CostModels.PLUTUS_V3, v3);
    models.put(CostModels.PLUTUS_V4, v3.clone());
    return new ProtocolParams(
        0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, new CostModels(models));
  }

  /**
   * Top-level body: key-locked input, balanced output + fee, and the script guard at position 1.
   */
  private static byte[] guardedBody(WitnessSet.PlutusScript guard) {
    Map<Integer, byte[]> f = new HashMap<>();
    f.put(0, inputSet());
    f.put(1, outputs());
    f.put(2, encoded(w -> w.writeUInt(200_000)));
    f.put(13, collateralSet());
    f.put(14, guards(false, KH, true, guard.scriptHash()));
    return map(f);
  }

  private static byte[] signedTopLevel(byte[] rawBody, WitnessSet.PlutusScript script) {
    Map<Integer, byte[]> ws = new HashMap<>();
    ws.put(0, vkeyWitnesses(Blake2b.hash256(rawBody)));
    ws.put(5, redeemers(6, 1));
    ws.put(8, scripts(script));
    // A W42 closure entry is the 4-element block_transaction [body, witness, aux, is_valid].
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(rawBody)
        .writeEncoded(map(ws))
        .writeNull()
        .writeBool(true)
        .toByteArray();
  }

  private static byte[] inputSet() {
    return encoded(
        w ->
            w.writeTag(258).writeArrayHeader(1).writeArrayHeader(2).writeBytes(INPUT).writeUInt(0));
  }

  private static byte[] outputs() {
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(KH, 0, address, 1, 28);
    return encoded(
        w ->
            w.writeArrayHeader(1)
                .writeMapHeader(2)
                .writeUInt(0)
                .writeBytes(address)
                .writeUInt(1)
                .writeUInt(1_800_000));
  }

  private static byte[] guards(Object... scriptAndHash) {
    return encoded(
        w -> {
          w.writeTag(258).writeArrayHeader(scriptAndHash.length / 2);
          for (int k = 0; k < scriptAndHash.length; k += 2) {
            w.writeArrayHeader(2)
                .writeUInt((Boolean) scriptAndHash[k] ? 1 : 0)
                .writeBytes((byte[]) scriptAndHash[k + 1]);
          }
        });
  }

  private static byte[] redeemers(int tag, int index) {
    return encoded(
        w ->
            w.writeMapHeader(1)
                .writeArrayHeader(2)
                .writeUInt(tag)
                .writeUInt(index)
                .writeArrayHeader(2)
                .writeEncoded(REDEEMER)
                .writeArrayHeader(2)
                .writeUInt(MEM)
                .writeUInt(STEPS));
  }

  private static byte[] scripts(WitnessSet.PlutusScript script) {
    return encoded(w -> w.writeTag(258).writeArrayHeader(1).writeBytes(script.cbor()));
  }

  private static byte[] vkeyWitnesses(byte[] bodyId) {
    return new CborWriter()
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(Ed25519.derivePublicKey(SEED))
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  private static byte[] map(Map<Integer, byte[]> fields) {
    CborWriter w = new CborWriter().writeMapHeader(fields.size());
    for (Map.Entry<Integer, byte[]> e : new TreeMap<>(fields).entrySet()) {
      w.writeUInt(e.getKey()).writeEncoded(e.getValue());
    }
    return w.toByteArray();
  }

  private static byte[] encoded(java.util.function.Consumer<CborWriter> write) {
    CborWriter w = new CborWriter();
    write.accept(w);
    return w.toByteArray();
  }

  private static byte[] collateralSet() {
    return encoded(
        w ->
            w.writeTag(258)
                .writeArrayHeader(1)
                .writeArrayHeader(2)
                .writeBytes(COLLATERAL)
                .writeUInt(0));
  }

  private static LsmUtxoStore seededBase(Path dir) throws IOException {
    LsmUtxoStore store = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY);
    store.put(INPUT, 0, DijkstraSubTxWire.txOut(address(), 2_000_000), 5);
    store.put(COLLATERAL, 0, DijkstraSubTxWire.txOut(address(), 5_000_000), 5);
    store.flush(5);
    return store;
  }

  private static byte[] address() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(KH, 0, addr, 1, 28);
    return addr;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
