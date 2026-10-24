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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Finding 2, test 12 — the PRODUCTION-shape arm: Gate B must FOLD a certified closure whose
 * transaction withdraws part of an account the live base holds enough of.
 *
 * <p>This is the exact signature the magic-164 producer's Gate-B latch recorded (two process
 * lifetimes through 2026-09-17T05:27Z): a certified EB whose transaction bean failed phase-1 with
 * {@code IncompleteWithdrawals}. The committee certified that EB, so the network accepted a
 * withdrawal bean refused. Every other test in this change measures a rule in isolation; this one
 * measures the seam the failure was actually observed at — {@code
 * LeiosEbValidatingGate.computeVerdict} over a closure, through {@code LedgerHandleTxApplier}'s
 * account pass.
 *
 * <p>The gate decodes closure entries with no explicit generation, so it is one of the composition
 * roots that reads the ARMED one ({@code LeiosPrototype.active()}). Arming is therefore what these
 * two tests vary, and it is what the boot sequence derives from the network's own {@code
 * dijkstra-genesis.json} in production.
 */
final class Regression_w36_gateB_partial_withdrawal_closure {

  private static final byte[] SEED = filled(32, 0x42);
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final long EB_SLOT = 81_117;
  private static final byte[] EB_HASH = filled(32, 0x0E);
  private static final byte[] STAKE_HASH = Blake2b.hash224(Ed25519.derivePublicKey(SEED));
  private static final long BALANCE = 500_000L;

  /** The drain-rule reason string the production latch recorded. */
  private static final String EXACT_DRAIN_REASON = "does not drain its reward account";

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  @Test
  void aW42PartialWithdrawalClosureFolds(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);

    byte[] input = filled(32, 0xAB);
    // withdraws 400_000 of the 500_000 the base holds — the network accepts this under w36
    byte[] tx = withdrawTx(input, 400_000, 1_230_000, 170_000);

    try (LsmUtxoStore store = settled(dir, Map.of(input, 1_000_000L))) {
      EbFoldingBlockSink.Verdict verdict =
          gate(store, view(BALANCE)).validate(EB_SLOT, EB_HASH, List.of(tx));

      assertFalse(
          verdict.reason() != null && verdict.reason().contains(EXACT_DRAIN_REASON),
          "the exact-drain reason is the production latch signature and must be gone: "
              + verdict.reason());
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.FOLD,
          verdict.decision(),
          "a certified closure the network accepted must fold, not be routed to BODY_ONLY");
    }
  }

  @Test
  void theSameClosureStillDoesNotFoldUnderW35(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.NONE);

    byte[] input = filled(32, 0xAB);
    byte[] tx = withdrawTx(input, 400_000, 1_230_000, 170_000);

    try (LsmUtxoStore store = settled(dir, Map.of(input, 1_000_000L))) {
      EbFoldingBlockSink.Verdict verdict =
          gate(store, view(BALANCE)).validate(EB_SLOT, EB_HASH, List.of(tx));

      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          verdict.decision(),
          "the deployed w35 generation keeps exact drain — this change must not move it");
      assertTrue(verdict.reason().contains(EXACT_DRAIN_REASON), verdict.reason());
    }
  }

  @Test
  void aW42OverdrawStillDoesNotFold(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);

    byte[] input = filled(32, 0xAB);
    // declares MORE than the base holds — the honest residual of the production observation: the
    // latched EB declared 5028167676 against a locally-held 5026517690, which even the new rule
    // rejects against bean's (drifted) state. That remaining disagreement is diagnostic of the
    // OTHER drift contributors, not of this rule.
    byte[] tx = withdrawTx(input, BALANCE + 1_000, 1_501_000, 170_000);

    try (LsmUtxoStore store = settled(dir, Map.of(input, 1_000_000L))) {
      EbFoldingBlockSink.Verdict verdict =
          gate(store, view(BALANCE)).validate(EB_SLOT, EB_HASH, List.of(tx));

      assertEquals(EbFoldingBlockSink.Verdict.Decision.BODY_ONLY, verdict.decision());
      assertTrue(
          verdict.reason().contains("exceeds its reward account balance"),
          "an overdraw must be reported as the w36 failure it is, so the operator can tell a"
              + " genuine over-withdrawal from local reward drift: "
              + verdict.reason());
    }
  }

  @Test
  void aW42ClosureSequencesTheRemainderAcrossTwoWithdrawals(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);

    byte[] inputA = filled(32, 0xAB);
    byte[] inputB = filled(32, 0xCD);
    byte[] first = withdrawTx(inputA, 300_000, 1_130_000, 170_000); // leaves 200_000
    byte[] second = withdrawTx(inputB, 200_000, 1_030_000, 170_000); // takes exactly the rest

    try (LsmUtxoStore store = settled(dir, Map.of(inputA, 1_000_000L, inputB, 1_000_000L))) {
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.FOLD,
          gate(store, view(BALANCE)).validate(EB_SLOT, EB_HASH, List.of(first, second)).decision(),
          "the pass overlay must SUBTRACT, so the second entry sees the 200_000 the first left");
    }
  }

  @Test
  void aW36ClosureRejectsOneLovelaceBeyondTheRemainder(@TempDir Path dir) throws Exception {
    LeiosPrototype.arm(LeiosPrototype.W42);

    byte[] inputA = filled(32, 0xAB);
    byte[] inputB = filled(32, 0xCD);
    byte[] first = withdrawTx(inputA, 300_000, 1_130_000, 170_000); // leaves 200_000
    byte[] second = withdrawTx(inputB, 200_001, 1_030_001, 170_000); // one over

    try (LsmUtxoStore store = settled(dir, Map.of(inputA, 1_000_000L, inputB, 1_000_000L))) {
      EbFoldingBlockSink.Verdict verdict =
          gate(store, view(BALANCE)).validate(EB_SLOT, EB_HASH, List.of(first, second));
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          verdict.decision(),
          "reading the base balance instead of the sequenced one would admit this");
      assertTrue(verdict.reason().contains("the account holds 200000"), verdict.reason());
    }
  }

  // ---- fixtures (the shape Regression_204_leios_eb_closure_account_pass established) ----------

  private static LeiosEbValidatingGate gate(LsmUtxoStore store, RewardAccountView accounts) {
    LedgerHandle base = LedgerHandle.base(store);
    return new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR, accounts);
  }

  private static RewardAccountView view(long balance) {
    Map<Credential, Long> balances = Map.of(Credential.keyHash(STAKE_HASH), balance);
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Map<Credential, Long> resolved = new HashMap<>();
        for (Credential c : credentials) {
          Long b = balances.get(c);
          if (b != null) {
            resolved.put(c, b);
          }
        }
        return new Accounts(new LinkedHashSet<>(credentials), resolved, 7L);
      }

      @Override
      public long accountsVersion() {
        return 7L;
      }
    };
  }

  private static byte[] withdrawTx(byte[] input, long withdrawal, long out, long fee) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] rawBody =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(input)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(txOut(enterprise(Blake2b.hash224(vkey)), out))
            .writeUInt(2)
            .writeUInt(fee)
            .writeUInt(5)
            .writeMapHeader(1)
            .writeBytes(rewardAddress())
            .writeUInt(withdrawal)
            .toByteArray();
    byte[] mempool =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(rawBody)
            .writeEncoded(vkeyWitnessSet(vkey, Blake2b.hash256(rawBody)))
            .writeNull()
            .toByteArray();
    // Under W42 the EB closure carries 4-element block transactions; under NONE the gate
    // decodes entries via ConwayTx.decodeTransaction, which requires the 3-element mempool
    // envelope.
    return LeiosPrototype.active().atLeast(LeiosPrototype.W42)
        ? TxEnvelope.blockInclusionOf(mempool)
        : mempool;
  }

  private static byte[] rewardAddress() {
    byte[] addr = new byte[29];
    addr[0] = (byte) 0xE0;
    System.arraycopy(STAKE_HASH, 0, addr, 1, 28);
    return addr;
  }

  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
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

  private static LsmUtxoStore settled(Path dir, Map<byte[], Long> inputs) throws IOException {
    LsmUtxoStore s = LsmUtxoStore.create(dir, BPK);
    byte[] addr = enterprise(Blake2b.hash224(Ed25519.derivePublicKey(SEED)));
    for (Map.Entry<byte[], Long> e : inputs.entrySet()) {
      s.put(e.getKey(), 0, txOut(addr, e.getValue()), 5);
    }
    s.flush(5);
    return s;
  }

  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
