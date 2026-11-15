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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongFunction;
import org.junit.jupiter.api.Test;

/**
 * WS76 F5 (owner decision 2026-10-01: "re-check under new rules"): the producer must pack the FIRST
 * block of an epoch whose rules differ from the held set's only with what the new rules accept.
 * Upstream ticks the ledger to the forging slot ({@code applyChainTick}) and takes the mempool
 * snapshot valid against that ticked state ({@code getSnapshotFor}) before packing
 * (ouroboros-consensus {@code release-ouroboros-consensus-4.2.0.0}, {@code
 * ouroboros-consensus-diffusion/src/ouroboros-consensus-diffusion/Ouroboros/Consensus/NodeKernel.hs:
 * 675-707}). bean's held set is judged under the rules of the tip it was last rebuilt on, which
 * move only when the crossing block is APPLIED — so bean packed its own crossing block under the
 * previous epoch's rules: a block the network rejects (a self-orphan) whenever a held transaction
 * is valid only under those.
 *
 * <p>Fixture: a key-hash withdrawal with no DRep delegation (legal at 9, illegal at 10) and a plain
 * transfer, both held at 9; the forging slot's epoch is under 10 from slot {@value #BOUNDARY}.
 */
final class Regression_ws76_forge_crossing_block_under_new_rules {

  private static final long BOUNDARY = 100L;
  private static final ProtocolParams PARAMS = new ProtocolParams(0, 0);

  /** The withdrawing account's signing key (a test key, no real key material). */
  private static final byte[] STAKER_SECRET = filled(32, 0x42);

  private static final byte[] STAKER_VKEY = Ed25519.derivePublicKey(STAKER_SECRET);
  private static final Credential STAKER = Credential.keyHash(Blake2b.hash224(STAKER_VKEY));

  /** The rules of the forging slot's epoch, as {@link BlockValidator#rulesForSlot} gives them. */
  private static final LongFunction<BlockValidator.Rules> RULES =
      slot -> new BlockValidator.Rules(PARAMS, slot < BOUNDARY ? 9 : 10);

  /**
   * (−) The first block of the major-10 epoch does not carry the withdrawal; the mempool keeps it.
   */
  @Test
  void theCrossingBlockCarriesOnlyWhatTheNewRulesAccept() {
    byte[] withdrawal = tx(filled(32, 0x01), true);
    byte[] plain = tx(filled(32, 0x02), false);
    Mempool mempool = heldAtNine(withdrawal, plain);

    List<RawTx> body = supplier(mempool).apply(BOUNDARY);

    assertEquals(1, body.size(), "only the plain transfer is valid at major 10");
    assertArrayEquals(Mempool.Tx.decode(plain).rawBody(), body.get(0).body());
    assertEquals(2, mempool.size(), "a forge-time decision: the mempool still holds both");
    assertEquals(9, mempool.protocolMajor(), "and keeps the rules of the tip it was judged on");
  }

  /** (+) A slot in the tip's own epoch packs the held set as before. */
  @Test
  void aSlotUnderTheHeldSetsRulesPacksEverything() {
    Mempool mempool = heldAtNine(tx(filled(32, 0x03), true), tx(filled(32, 0x04), false));

    assertEquals(2, supplier(mempool).apply(BOUNDARY - 1).size());
  }

  /** (+) Without a rules source (no block validator wired) nothing changes. */
  @Test
  void withoutARulesSourceTheHeldSetIsPackedAsBefore() {
    Mempool mempool = heldAtNine(tx(filled(32, 0x05), true), tx(filled(32, 0x06), false));

    assertEquals(2, supplier(mempool, null).apply(BOUNDARY).size());
  }

  // ── harness ───────────────────────────────────────────────────────────────────────────────────

  private static LongFunction<List<RawTx>> supplier(Mempool mempool) {
    return supplier(mempool, RULES);
  }

  private static LongFunction<List<RawTx>> supplier(
      Mempool mempool, LongFunction<BlockValidator.Rules> rules) {
    return ProducerWiring.productionForgeBodySupplier(
        mempool,
        new AtomicBoolean(),
        () -> new BlockPacker.Limits(1 << 20, 0, 0),
        () -> 9,
        null,
        null,
        new AtomicReference<>(List.of()),
        new AtomicReference<>(ForgeTelemetrySink.DIRECT),
        null,
        null,
        rules);
  }

  private static Mempool heldAtNine(byte[]... txs) {
    Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
    for (byte[] raw : txs) {
      for (Transaction.Input in : Mempool.Tx.decode(raw).transaction().readInputs()) {
        tip.put(in, UtxoEntry.ofCoin(5_000));
      }
    }
    Mempool mempool = new Mempool(tip, PARAMS, -1, 1 << 20);
    mempool.setProtocolMajor(9);
    mempool.setDRepDelegations(ignored -> false);
    mempool.setRewardAccounts(zero(Set.of(STAKER)));
    for (byte[] raw : txs) {
      Mempool.Result admitted = mempool.admit(raw);
      assertTrue(
          admitted instanceof Mempool.Accepted,
          "fixture: major 9 admits the candidate: " + admitted);
    }
    return mempool;
  }

  /** One input, one 5000-lovelace output, no fee; with a 0 withdrawal from STAKER when asked. */
  private static byte[] tx(byte[] inputId, boolean withdraws) {
    CborWriter body =
        new CborWriter()
            .writeMapHeader(withdraws ? 4 : 3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(5_000)
            .writeUInt(2)
            .writeUInt(0);
    if (withdraws) {
      byte[] account = new byte[29];
      account[0] = (byte) 0xE0;
      System.arraycopy(STAKER.hash(), 0, account, 1, 28);
      body.writeUInt(5).writeMapHeader(1).writeBytes(account).writeUInt(0);
    }
    byte[] bodyBytes = body.toByteArray();
    // A withdrawal needs the account key's signature over the tx id (UTXOW).
    byte[] wits =
        withdraws
            ? new CborWriter()
                .writeMapHeader(1)
                .writeUInt(0)
                .writeArrayHeader(1)
                .writeArrayHeader(2)
                .writeBytes(STAKER_VKEY)
                .writeBytes(Ed25519.sign(STAKER_SECRET, Blake2b.hash256(bodyBytes)))
                .toByteArray()
            : new CborWriter().writeMapHeader(0).toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(bodyBytes)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static RewardAccountView zero(Set<Credential> registered) {
    return new RewardAccountView() {
      @Override
      public Accounts lookup(Collection<Credential> credentials) {
        Set<Credential> queried = new LinkedHashSet<>();
        Map<Credential, Long> resolved = new HashMap<>();
        for (Credential c : credentials) {
          queried.add(c);
          if (registered.contains(c)) {
            resolved.put(c, 0L);
          }
        }
        return new Accounts(queried, resolved, 1L);
      }

      @Override
      public long accountsVersion() {
        return 1L;
      }
    };
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }
}
