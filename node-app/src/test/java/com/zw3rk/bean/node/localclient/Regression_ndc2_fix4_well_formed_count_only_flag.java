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
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.MonitoredRule;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraLedgerValidator;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.storage.BloomFilter;
import java.util.Arrays;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * NDC-2 / W42-DUP-BLOCKPATH (fix4 m5): NDC's flag on {@link DijkstraLedgerValidator} is named for
 * what it does, {@code wellFormedCountOnly}: script well-formedness ({@link
 * MonitoredRule#SCRIPT_WELL_FORMED}) is counted and not enforced. It used to be {@code blockPath},
 * and the Leios W42 branch declares its own {@code blockPath} in the same class for a different
 * meaning (the sub-transaction rules that stay enforced at Gate B); two fields of one name would
 * merge into one flag and either count a rule that must be enforced or enforce one that must be
 * counted.
 *
 * <p>The flag routes the rule through its block-path posture. 44aaf87ec graduated that posture to
 * enforced by default, so this test selects the count-only route explicitly with the kill-switch
 * {@code -Dcardano.bean.scriptWellFormed.blockEnforce=false}; the admission cases (flag off) still
 * refuse, because admission enforces whatever the switch says.
 */
final class Regression_ndc2_fix4_well_formed_count_only_flag {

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

  private static DijkstraLedgerValidator validator(Closure c) {
    return new DijkstraLedgerValidator(
        input ->
            java.util.Arrays.equals(input.txId(), c.inputTxId()) && input.index() == 0
                ? Optional.of(ConwayTx.decodeTxOutEntry(c.inputOutput()))
                : Optional.empty(),
        null,
        -1);
  }

  /** (-) Default: admission semantics, the malformed script ref is refused outright. */
  @Test
  void byDefaultAMalformedScriptRefIsRefused() {
    // The shipped default, not the class's count-only route: clear the switch for this case.
    System.clearProperty(MonitoredRule.SCRIPT_WELL_FORMED.property());
    Closure c = closureWith(malformedV3());
    DijkstraLedgerValidator validator = validator(c);

    assertThrows(
        ValidationException.class,
        () -> validator.validate(DijkstraTx.decodeTransaction(c.tx()), SLOT));
  }

  /** (+) With the flag set the same transaction passes and the rule is COUNTED. */
  @Test
  void withTheFlagTheMalformedScriptRefIsCountedAndTheValidatorRegistersItsDelegate() {
    Closure c = closureWith(malformedV3());
    DijkstraLedgerValidator validator = validator(c);
    validator.setWellFormedCountOnly(true);

    validator.validate(DijkstraTx.decodeTransaction(c.tx()), SLOT);

    assertEquals(1, validator.monitoredDivergenceCount(MonitoredRule.SCRIPT_WELL_FORMED));
    assertTrue(validator.monitoredJudged(MonitoredRule.SCRIPT_WELL_FORMED) >= 1);
  }

  /** (+) The flag is switched off again by {@code setWellFormedCountOnly(false)}. */
  @Test
  void theFlagCanBeSwitchedOffAgain() {
    Closure c = closureWith(malformedV3());
    DijkstraLedgerValidator validator = validator(c);
    validator.setWellFormedCountOnly(true);
    validator.setWellFormedCountOnly(false);

    assertThrows(
        ValidationException.class,
        () -> validator.validate(DijkstraTx.decodeTransaction(c.tx()), SLOT));
  }

  /**
   * No ambiguous name: NDC-2's {@code wellFormedCountOnly} and W42's {@code blockPath} coexist as
   * two distinct flags (count-only well-formedness on the boundary vs the followed-block path for
   * W42 totals), each documented against the other, so one cannot silently merge with the other.
   */
  @Test
  void theAmbiguousNameIsGone() {
    assertTrue(
        Stream.of(DijkstraLedgerValidator.class.getDeclaredMethods())
            .anyMatch(m -> m.getName().equals("setWellFormedCountOnly")));
    assertTrue(
        Stream.of(DijkstraLedgerValidator.class.getDeclaredMethods())
            .anyMatch(m -> m.getName().equals("setBlockPath")));
    assertTrue(
        Stream.of(DijkstraLedgerValidator.class.getDeclaredFields())
            .anyMatch(f -> f.getName().equals("wellFormedCountOnly")));
    assertTrue(
        Stream.of(DijkstraLedgerValidator.class.getDeclaredFields())
            .anyMatch(f -> f.getName().equals("blockPath")));
  }

  /** (+) Gate B's applier sets it: the closure entry folds and the rule is counted. */
  @Test
  void gateBsApplierSetsTheFlag() throws Exception {
    Closure c = closureWith(malformedV3());
    java.nio.file.Path dir = java.nio.file.Files.createTempDirectory("ndc2-fix4-flag");
    try (var s =
        com.zw3rk.bean.storage.LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY)) {
      s.put(c.inputTxId(), 0, c.inputOutput(), 5);
      s.flush(5);
      LedgerHandleTxApplier applier = new LedgerHandleTxApplier(SLOT);
      applier.apply(com.zw3rk.bean.storage.LedgerHandle.base(s), c.tx());
      assertEquals(1, applier.monitoredDivergenceCount(MonitoredRule.SCRIPT_WELL_FORMED));
    }
  }
}
