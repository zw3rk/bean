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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.node.leios.LeiosEbValidatingGate;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * NDC-A16: Gate B's count-first {@link MonitoredRule} totals (here {@code SCRIPT_WELL_FORMED}) were
 * stored on a per-closure applier that nothing in production read. The gate now keeps lifetime
 * totals and forwards each certified closure's counts once to a {@link
 * LeiosEbValidatingGate.MonitoredSink}; {@code FoldSinkStage} wires {@code
 * BlockValidator::recordMonitored}, which is what this test wires, so the counts land in the totals
 * the soak and the monitored-rule reports read for followed blocks.
 */
final class Regression_ndc2_a16_gate_b_counts_reach_block_validator {

  private static final byte[] SEED = filled(32, 0x42);
  private static final long SLOT = 100;
  private static final MonitoredRule RULE = MonitoredRule.SCRIPT_WELL_FORMED;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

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

  private record Closure(byte[] inputTxId, byte[] inputOutput, byte[] tx) {}

  /** One Dijkstra transaction spending a 1.17-ada input into one output carrying {@code script}. */
  private static Closure closureWith(byte[] v3Cbor) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] address = new byte[29];
    address[0] = 0x60;
    System.arraycopy(Blake2b.hash224(vkey), 0, address, 1, 28);
    byte[] inputTxId = filled(32, 0xAB);
    byte[] inputOutput =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(1_170_000)
            .toByteArray();
    byte[] script =
        new CborWriter().writeArrayHeader(2).writeUInt(3).writeBytes(v3Cbor).toByteArray();
    byte[] output =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(3)
            .writeCborInCbor(script)
            .toByteArray();
    byte[] rawBody =
        new CborWriter()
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
            .writeUInt(170_000)
            .toByteArray();
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(vkey)
            .writeBytes(Ed25519.sign(SEED, Blake2b.hash256(rawBody)))
            .toByteArray();
    byte[] tx =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(rawBody)
            .writeEncoded(witnesses)
            .writeNull()
            .toByteArray();
    return new Closure(inputTxId, inputOutput, tx);
  }

  private static LsmUtxoStore settled(Path dir, Closure c) throws IOException {
    LsmUtxoStore s = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY);
    s.put(c.inputTxId(), 0, c.inputOutput(), 5);
    s.flush(5);
    return s;
  }

  private static LeiosEbValidatingGate gateOver(LedgerHandle base, BlockValidator into) {
    LeiosEbValidatingGate gate =
        new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);
    gate.setMonitoredSink(into::recordMonitored);
    return gate;
  }

  // ---- (-) a divergence on a certified closure reaches the BlockValidator totals ---------------

  @Test
  void aMalformedScriptRefOnACertifiedClosureReachesTheBlockValidatorTotals(@TempDir Path dir)
      throws Exception {
    // This test's subject is the gate-b counting plumbing, which needs the count-only posture:
    // SCRIPT_WELL_FORMED is enforced by default (WS65 pattern).
    String property = MonitoredRule.SCRIPT_WELL_FORMED.property();
    System.setProperty(property, "false");
    try {
      Closure c = closureWith(malformedV3());
      try (LsmUtxoStore s = settled(dir, c)) {
        BlockValidator validator = new BlockValidator(new HashMap<>(), null, 0, false);
        LeiosEbValidatingGate gate = gateOver(LedgerHandle.base(s), validator);

        var verdict = gate.validate(SLOT, SLOT, filled(32, 0x01), List.of(c.tx()));

        assertEquals("FOLD", verdict.decision().name(), "count-only: the closure still folds");
        assertEquals(1, validator.monitoredDivergenceCount(RULE));
        assertTrue(validator.monitoredJudged(RULE) >= 1);
        assertTrue(
            validator
                .monitoredDivergenceDetails(RULE)
                .get(0)
                .contains("MalformedReferenceScripts"));
        assertEquals(1, gate.monitoredDivergenceCount(RULE), "the gate's own accessors agree");
      }
    } finally {
      System.clearProperty(property);
    }
  }

  // ---- (+) a well-formed closure is judged and diverges nowhere -------------------------------

  @Test
  void aWellFormedScriptRefIsJudgedAndDivergesNowhere(@TempDir Path dir) throws Exception {
    Closure c = closureWith(wellFormedV3());
    try (LsmUtxoStore s = settled(dir, c)) {
      BlockValidator validator = new BlockValidator(new HashMap<>(), null, 0, false);
      LeiosEbValidatingGate gate = gateOver(LedgerHandle.base(s), validator);

      gate.validate(SLOT, SLOT, filled(32, 0x02), List.of(c.tx()));

      assertEquals(1, validator.monitoredJudged(RULE));
      assertEquals(0, validator.monitoredDivergenceCount(RULE));
    }
  }

  // ---- once per closure ------------------------------------------------------------------------

  /**
   * (+) The same certified EB consulted twice (the UTxO sink, then the sigma sink) counts once; a
   * vote-time validation of it counts not at all; a different EB counts again.
   */
  @Test
  void aClosureIsCountedOnceAndVoteTimeValidationNeverCounts(@TempDir Path dir) throws Exception {
    // This test's subject is the gate-b counting plumbing, which needs the count-only posture:
    // SCRIPT_WELL_FORMED is enforced by default (WS65 pattern).
    String property = MonitoredRule.SCRIPT_WELL_FORMED.property();
    System.setProperty(property, "false");
    try {
      Closure c = closureWith(malformedV3());
      try (LsmUtxoStore s = settled(dir, c)) {
        BlockValidator validator = new BlockValidator(new HashMap<>(), null, 0, false);
        LeiosEbValidatingGate gate = gateOver(LedgerHandle.base(s), validator);
        byte[] eb = filled(32, 0x03);

        gate.validateForVote(SLOT, eb, List.of(c.tx()));
        assertEquals(0, validator.monitoredDivergenceCount(RULE), "vote time counts nothing");

        gate.validate(SLOT, SLOT, eb, List.of(c.tx()));
        gate.validate(SLOT, SLOT, eb, List.of(c.tx()));
        assertEquals(1, validator.monitoredDivergenceCount(RULE), "the same EB counts once");

        gate.validate(SLOT, SLOT, filled(32, 0x04), List.of(c.tx()));
        assertEquals(2, validator.monitoredDivergenceCount(RULE), "another EB counts again");
        assertEquals(2, gate.monitoredDivergenceCount(RULE));
      }
    } finally {
      System.clearProperty(property);
    }
  }

  /** (+) A gate with no sink wired still keeps its own totals (and does not throw). */
  @Test
  void aGateWithoutASinkKeepsItsOwnTotals(@TempDir Path dir) throws Exception {
    // This test's subject is the gate-b counting plumbing, which needs the count-only posture:
    // SCRIPT_WELL_FORMED is enforced by default (WS65 pattern).
    String property = MonitoredRule.SCRIPT_WELL_FORMED.property();
    System.setProperty(property, "false");
    try {
      Closure c = closureWith(malformedV3());
      try (LsmUtxoStore s = settled(dir, c)) {
        LeiosEbValidatingGate gate =
            new LeiosEbValidatingGate(
                () -> LedgerHandle.base(s), LeiosEbValidatingGate.Mode.MONITOR);
        gate.validate(SLOT, SLOT, filled(32, 0x05), List.of(c.tx()));
        assertEquals(1, gate.monitoredDivergenceCount(RULE));
      }
    } finally {
      System.clearProperty(property);
    }
  }

  /**
   * AD44: a rollback that unwound the fold makes the re-presented EB count again on the new fork
   * (-); a rollback below the EB's slot keeps it counted once (+, nothing unwound).
   */
  @Test
  void ad44RollbackLetsAReJudgedClosureCountAgain(@TempDir Path dir) throws Exception {
    String property = MonitoredRule.SCRIPT_WELL_FORMED.property();
    System.setProperty(property, "false");
    try {
      Closure c = closureWith(wellFormedV3());
      try (LsmUtxoStore s = settled(dir, c)) {
        BlockValidator validator = new BlockValidator(new HashMap<>(), null, 0, false);
        LeiosEbValidatingGate gate = gateOver(LedgerHandle.base(s), validator);
        byte[] eb = filled(32, 0x06);

        gate.validate(SLOT, SLOT, eb, List.of(c.tx()));
        long once = gate.monitoredJudged(RULE);
        assertEquals(1, once);

        gate.rollbackTo(SLOT + 50); // (+) the fold at SLOT is below the rollback point: kept
        gate.validate(SLOT, SLOT, eb, List.of(c.tx()));
        assertEquals(once, gate.monitoredJudged(RULE), "nothing unwound: still counted once");

        gate.rollbackTo(SLOT); // (-) unwound: the re-presented EB is re-judged and re-counted
        gate.validate(SLOT, SLOT, eb, List.of(c.tx()));
        assertEquals(2 * once, gate.monitoredJudged(RULE), "AD44: counted again after rollback");
      }
    } finally {
      System.clearProperty(property);
    }
  }
}
