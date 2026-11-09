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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * NDC-2 review: Gate B ({@code LeiosEbValidatingGate} over {@link LedgerHandleTxApplier}) folds a
 * certified, FOLLOWED closure. A new rule's verdict there is block-path evidence, so it goes
 * through {@link MonitoredRule#SCRIPT_WELL_FORMED}'s count-first posture: counted, not enforced,
 * until the rule is. Before, the applier built its validator without {@code
 * setWellFormedCountOnly(true)} (then named {@code setBlockPath}), so a malformed output scriptRef
 * (UTXOW Sum 17, {@code Babbage/Rules/Utxow.hs:249-290}) threw out of {@code apply}, and the gate
 * parked or body-only'd a closure while {@code cardano.bean.scriptWellFormed.blockEnforce} said
 * off.
 *
 * <p>44aaf87ec graduated the rule to enforced by default, so the counting cases select its
 * kill-switch {@code -Dcardano.bean.scriptWellFormed.blockEnforce=false} explicitly; the enforced
 * case sets {@code =true} itself.
 */
final class Regression_ndc2_gate_b_counts_script_well_formedness {

  /** The test's intent is the count-only route: select SCRIPT_WELL_FORMED's kill-switch. */
  private String wellFormedSwitch;

  @BeforeEach
  void selectTheCountOnlyRoute() {
    wellFormedSwitch = System.getProperty(MonitoredRule.SCRIPT_WELL_FORMED.property());
    System.setProperty(MonitoredRule.SCRIPT_WELL_FORMED.property(), "false");
  }

  @AfterEach
  void restoreTheKillSwitch() {
    if (wellFormedSwitch == null) {
      System.clearProperty(MonitoredRule.SCRIPT_WELL_FORMED.property());
    } else {
      System.setProperty(MonitoredRule.SCRIPT_WELL_FORMED.property(), wellFormedSwitch);
    }
  }

  private static final byte[] SEED = filled(32, 0x42);
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final long SLOT = 100;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }

  /** A V3 script that does not deserialise: the version header and no term (the 00256 shape). */
  private static byte[] malformedV3() {
    return new CborWriter().writeBytes(new byte[] {0x01, 0x00, 0x00}).toByteArray();
  }

  private static byte[] wellFormedV3() {
    return new CborWriter()
        .writeBytes(
            UplcFlatEncoder.encode(
                UplcParser.toDeBruijn(UplcParser.parse("(program 1.0.0 (lam ctx (con unit ())))"))))
        .toByteArray();
  }

  private static byte[] outputWithScriptRef(byte[] address, long coin, byte[] v3Cbor) {
    byte[] script =
        new CborWriter().writeArrayHeader(2).writeUInt(3).writeBytes(v3Cbor).toByteArray();
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(3)
        .writeCborInCbor(script)
        .toByteArray();
  }

  private static byte[] body(byte[] inputTxId, byte[] output, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(output)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  private record Closure(byte[] inputTxId, byte[] inputOutput, byte[] tx) {}

  /** One Dijkstra transaction spending a 1.17-ada input into one output carrying {@code script}. */
  private static Closure closureWith(byte[] v3Cbor) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] address = enterprise(Blake2b.hash224(vkey));
    byte[] inputTxId = filled(32, 0xAB);
    byte[] inputOutput =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(1_170_000)
            .toByteArray();
    byte[] rawBody = body(inputTxId, outputWithScriptRef(address, 1_000_000, v3Cbor), 170_000);
    byte[] tx =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(rawBody)
            .writeEncoded(vkeyWitnessSet(vkey, Blake2b.hash256(rawBody)))
            .writeNull()
            .toByteArray();
    return new Closure(inputTxId, inputOutput, tx);
  }

  private static LsmUtxoStore settled(Path dir, Closure c) throws IOException {
    LsmUtxoStore s = LsmUtxoStore.create(dir, BPK);
    s.put(c.inputTxId(), 0, c.inputOutput(), 5);
    s.flush(5);
    return s;
  }

  @Test
  void aMalformedOutputScriptRefIsCountedNotThrownAndTheClosureEntryFolds(@TempDir Path dir)
      throws Exception {
    Closure c = closureWith(malformedV3());
    try (LsmUtxoStore s = settled(dir, c)) {
      LedgerHandle base = LedgerHandle.base(s);
      LedgerHandleTxApplier applier = new LedgerHandleTxApplier(SLOT);
      LedgerHandle next = applier.apply(base, c.tx());
      assertTrue(next.get(c.inputTxId(), 0).isEmpty(), "the closure entry is folded: input spent");
      assertEquals(1, applier.monitoredDivergenceCount(MonitoredRule.SCRIPT_WELL_FORMED));
      assertTrue(applier.monitoredJudged(MonitoredRule.SCRIPT_WELL_FORMED) >= 1);
      assertTrue(
          applier
              .monitoredDivergenceDetails(MonitoredRule.SCRIPT_WELL_FORMED)
              .get(0)
              .contains("MalformedReferenceScripts"));
    }
  }

  @Test
  void aWellFormedScriptRefIsJudgedAndDivergesNowhere(@TempDir Path dir) throws Exception {
    Closure c = closureWith(wellFormedV3());
    try (LsmUtxoStore s = settled(dir, c)) {
      LedgerHandleTxApplier applier = new LedgerHandleTxApplier(SLOT);
      LedgerHandle next = applier.apply(LedgerHandle.base(s), c.tx());
      assertTrue(next.get(c.inputTxId(), 0).isEmpty());
      assertEquals(1, applier.monitoredJudged(MonitoredRule.SCRIPT_WELL_FORMED));
      assertEquals(0, applier.monitoredDivergenceCount(MonitoredRule.SCRIPT_WELL_FORMED));
    }
  }

  @Test
  void onceTheRuleIsEnforcedTheSameClosureEntryIsRefusedWithSum17(@TempDir Path dir)
      throws Exception {
    Closure c = closureWith(malformedV3());
    String property = MonitoredRule.SCRIPT_WELL_FORMED.property();
    String before = System.getProperty(property);
    System.setProperty(property, "true");
    try (LsmUtxoStore s = settled(dir, c)) {
      LedgerHandle base = LedgerHandle.base(s);
      ValidationException refused =
          assertThrows(
              ValidationException.class, () -> new LedgerHandleTxApplier(SLOT).apply(base, c.tx()));
      assertTrue(
          refused.structuredError().orElseThrow()
              instanceof ConwayApplyTxErr.MalformedReferenceScripts,
          refused.getMessage());
      assertTrue(base.get(c.inputTxId(), 0).isPresent(), "the handle is not advanced");
    } finally {
      if (before == null) {
        System.clearProperty(property);
      } else {
        System.setProperty(property, before);
      }
    }
  }
}
