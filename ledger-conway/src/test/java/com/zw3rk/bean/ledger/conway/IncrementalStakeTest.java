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

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * Plan 1b step 2 ({@code lode/plan/block-producer-readiness.md}): the live incremental stake adds
 * an output's coin to the staking credential in its base address, and undoes that on consumption.
 * Address shapes follow CIP-19 (verified by {@link Addresses}): a base address is {@code header ‖
 * 28-byte payment ‖ 28-byte stake} (57 bytes); enterprise/Byron carry no inline staking credential.
 */
final class IncrementalStakeTest {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A CIP-19 base address (testnet, key payment + key stake): header 0x00 ‖ 28 payment ‖ 28 stake.
   */
  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    a[0] = 0x00; // base, key payment, key stake, network 0
    Arrays.fill(a, 1, 29, (byte) 0x11); // payment hash
    Arrays.fill(a, 29, 57, (byte) stakeByte); // stake hash
    return a;
  }

  /** A base address whose stake credential is a script (header bit 5 set). */
  private static byte[] baseAddressScriptStake(int stakeByte) {
    byte[] a = baseAddress(stakeByte);
    a[0] = 0x20; // STAKE_SCRIPT_BIT
    return a;
  }

  /** An enterprise address (header bit 6 set): header ‖ 28 payment, no stake. */
  private static byte[] enterpriseAddress() {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) 0x11);
    return a;
  }

  private static Transaction.Input out(int txByte, int ix) {
    return new Transaction.Input(filled(32, txByte), ix);
  }

  // ---- produce ---------------------------------------------------------------------------------

  @Test
  void produceAddsStakeToTheStakingCredential() {
    IncrementalStake s = new IncrementalStake();
    s.produce(out(0xA0, 0), baseAddress(0x55), 100L);
    assertEquals(100L, s.stakeOf(Credential.keyHash(filled(28, 0x55))));
    assertEquals(1, s.credentialCount());
    assertEquals(1, s.indexedOutputCount());
  }

  @Test
  void scriptStakeCredentialIsDistinctFromKey() {
    IncrementalStake s = new IncrementalStake();
    s.produce(out(0xA0, 0), baseAddressScriptStake(0x55), 100L);
    assertEquals(0L, s.stakeOf(Credential.keyHash(filled(28, 0x55))));
    assertEquals(100L, s.stakeOf(Credential.scriptHash(filled(28, 0x55))));
  }

  @Test
  void multipleOutputsToSameCredentialSum() {
    IncrementalStake s = new IncrementalStake();
    Credential c = Credential.keyHash(filled(28, 0x55));
    s.produce(out(0xA0, 0), baseAddress(0x55), 100L);
    s.produce(out(0xA1, 0), baseAddress(0x55), 50L);
    assertEquals(150L, s.stakeOf(c));
    assertEquals(1, s.credentialCount());
    assertEquals(2, s.indexedOutputCount());
  }

  @Test
  void enterpriseAndByronOutputsContributeNoStake() {
    IncrementalStake s = new IncrementalStake();
    s.produce(out(0xA0, 0), enterpriseAddress(), 100L);
    byte[] byron = filled(40, 0x82); // header bit 7 set => Byron/bootstrap
    s.produce(out(0xA1, 0), byron, 100L);
    assertEquals(0, s.credentialCount());
    assertEquals(0, s.indexedOutputCount());
  }

  // ---- consume ---------------------------------------------------------------------------------

  @Test
  void consumeUndoesTheStake() {
    IncrementalStake s = new IncrementalStake();
    Credential c = Credential.keyHash(filled(28, 0x55));
    s.produce(out(0xA0, 0), baseAddress(0x55), 100L);
    s.consume(out(0xA0, 0));
    assertEquals(0L, s.stakeOf(c));
    assertEquals(0, s.credentialCount());
    assertEquals(0, s.indexedOutputCount());
  }

  @Test
  void consumeSubtractsOnlyTheConsumedOutput() {
    IncrementalStake s = new IncrementalStake();
    Credential c = Credential.keyHash(filled(28, 0x55));
    s.produce(out(0xA0, 0), baseAddress(0x55), 100L);
    s.produce(out(0xA1, 0), baseAddress(0x55), 50L);
    s.consume(out(0xA0, 0)); // spend the 100, keep the 50
    assertEquals(50L, s.stakeOf(c));
    assertEquals(1, s.credentialCount());
    assertEquals(1, s.indexedOutputCount());
  }

  @Test
  void consumingAnUnindexedInputIsANoop() {
    IncrementalStake s = new IncrementalStake();
    s.produce(out(0xA0, 0), baseAddress(0x55), 100L);
    s.consume(out(0xFF, 9)); // never produced (e.g. an enterprise output, or outside the seed)
    assertEquals(100L, s.stakeOf(Credential.keyHash(filled(28, 0x55))));
    assertEquals(1, s.indexedOutputCount());
  }
}
