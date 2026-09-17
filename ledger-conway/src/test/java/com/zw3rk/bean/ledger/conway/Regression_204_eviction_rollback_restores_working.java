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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * #204 — when {@code admitWithEviction} fails part-way through, the mempool's <b>working UTxO
 * overlay</b> must be restored, not merely its held map.
 *
 * <p>This test lives in the mempool's own package for one reason: only the package-private {@link
 * Mempool#resolvesInWorking} seam can actually tell the two states apart, and every observable
 * alternative turned out to be indistinguishable.
 *
 * <p><b>Why the obvious assertions do not work.</b> Asserting the held set is unchanged only covers
 * the held map. Retrying the candidate and checking the rejection <em>reason</em> looks decisive
 * but is not: a retry under capacity pressure builds a <em>fresh</em> scratch from {@code
 * validationBase} before validating, so it reaches the same drain verdict whether or not {@code
 * working} was restored.
 *
 * <p><b>What does discriminate.</b> The eviction path evicts the held transaction to make room, so
 * its scratch is {@code validationBase} with <em>nothing</em> replayed — and in that state the
 * evicted transaction's input is unspent and still resolves. The correct {@code working} is {@code
 * validationBase} <em>plus</em> the held transaction's delta, where that same input has been
 * consumed. One input, opposite answers:
 *
 * <pre>
 *   restored working  → resolvesInWorking(heldInput) == false   (spent by the held tx)
 *   stranded scratch  → resolvesInWorking(heldInput) == true    (the eviction never committed)
 * </pre>
 *
 * <p><b>Teeth:</b> delete the {@code this.working = savedWorking} restore in {@code
 * admitWithEviction}'s {@code catch (RuntimeException)} and this test fails.
 */
final class Regression_204_eviction_rollback_restores_working {

  private static final byte[] SEED = filled(32, 0x11);
  private static final long INPUT_COIN = 1_000_000L;
  private static final long FEE = 100_000L;
  private static final long FUNDED = 500_000L;

  @Test
  @DisplayName("a throwing reward-account view during eviction restores the working overlay")
  void throwingViewDuringEvictionRestoresTheWorkingOverlay() {
    CountingView view = new CountingView(signerStateWith(FUNDED));
    byte[] first = signedWithdrawal(0x05, FUNDED);
    byte[] second = signedWithdrawal(0x06, 0L);

    // Capacity admits exactly one of the two, so admitting `second` must go through the eviction
    // path — evicting `first`, whose delta is precisely what distinguishes working from scratch.
    Mempool mempool =
        new Mempool(
            baseWith(input(0x05), input(0x06)),
            new ProtocolParams(0, 0, 0, 0, 16_384),
            0,
            first.length + second.length - 1);
    mempool.setRewardAccounts(view);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(first));

    // The invariant the eviction rollback must preserve: `first` spent input 0x05, so the working
    // overlay no longer resolves it. (A scratch built for evicting `first` would.)
    assertFalse(
        mempool.resolvesInWorking(input(0x05)),
        "precondition: the held transaction's input is spent in the working overlay");

    List<Mempool.Tx> heldBefore = mempool.snapshot();
    assertEquals(1, heldBefore.size());
    byte[] heldIdBefore = heldBefore.get(0).transaction().txId();

    // The eviction path installs its scratch overlay BEFORE resolving reward accounts, so a throw
    // here strands the mempool on that scratch unless the failure path restores it.
    view.throwNext = true;
    assertInstanceOf(
        Mempool.Rejected.class, mempool.admit(second), "an unresolvable candidate is rejected");

    // THE assertion. In the stranded-scratch state this is `true`, because that scratch replayed
    // nothing (`first` was the eviction victim) and input 0x05 is therefore unspent in it.
    assertFalse(
        mempool.resolvesInWorking(input(0x05)),
        "the working overlay must be the one that still reflects the held transaction's spend —"
            + " a `true` here means the eviction scratch survived a rejection that promised to"
            + " change nothing");

    assertEquals(1, mempool.size(), "the held set is exactly as it was");
    assertArrayEquals(
        heldIdBefore,
        mempool.snapshot().get(0).transaction().txId(),
        "and it is the SAME transaction — a rejection must be state-preserving");

    // With the view healthy again the mempool is fully functional: `second` withdraws 0 from an
    // account holding FUNDED, so it is rejected on the DRAIN RULE, not on lost state.
    view.throwNext = false;
    Mempool.Rejected retry = assertInstanceOf(Mempool.Rejected.class, mempool.admit(second));
    assertTrue(
        retry.reason().contains("drain") || retry.reason().contains("account"),
        "and the rule still runs normally afterwards: " + retry.reason());
  }

  // ---- fixtures --------------------------------------------------------------

  /** A view that can be made to throw exactly once, at the moment the pass opens. */
  private static final class CountingView implements RewardAccountView {
    private final LedgerState delegate;
    boolean throwNext;

    CountingView(LedgerState delegate) {
      this.delegate = delegate;
    }

    @Override
    public Accounts lookup(Collection<Credential> credentials) {
      if (throwNext) {
        throw new IllegalStateException("reward-account resolution failed");
      }
      return delegate.lookup(credentials);
    }

    @Override
    public long accountsVersion() {
      return delegate.accountsVersion();
    }
  }

  private static LedgerState signerStateWith(long balance) {
    LedgerState ls = new LedgerState();
    Credential c = Credential.keyHash(signerHash());
    ls.seedDelegations(Map.of(c, new byte[28]));
    if (balance != 0L) {
      ls.seedRewards(Map.of(c, balance));
    }
    return ls;
  }

  private static byte[] signedWithdrawal(int inputByte, long declared) {
    byte[] body = withdrawalBody(inputByte, declared);
    byte[] bodyId = Blake2b.hash256(body);
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(Ed25519.derivePublicKey(SEED))
            .writeBytes(Ed25519.sign(SEED, bodyId))
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(witnesses)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static byte[] withdrawalBody(int inputByte, long declared) {
    CborWriter body = new CborWriter();
    body.writeMapHeader(4);
    body.writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(txId(inputByte))
        .writeUInt(0);
    byte[] outAddr = new byte[29];
    outAddr[0] = 0x60;
    body.writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(outAddr)
        .writeUInt(1)
        .writeUInt(INPUT_COIN + declared - FEE);
    body.writeUInt(2).writeUInt(FEE);
    body.writeUInt(5).writeMapHeader(1).writeBytes(signerRewardAccount()).writeUInt(declared);
    return body.toByteArray();
  }

  private static byte[] signerHash() {
    return Blake2b.hash224(Ed25519.derivePublicKey(SEED));
  }

  /** {@code 0xE0 || stake key hash} — a testnet key-hash reward account. */
  private static byte[] signerRewardAccount() {
    byte[] addr = new byte[29];
    addr[0] = (byte) 0xE0;
    System.arraycopy(signerHash(), 0, addr, 1, 28);
    return addr;
  }

  private static Map<Transaction.Input, UtxoEntry> baseWith(Transaction.Input... inputs) {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (Transaction.Input in : inputs) {
      base.put(in, new UtxoEntry(INPUT_COIN, null, MultiAsset.EMPTY));
    }
    return base;
  }

  private static Transaction.Input input(int b) {
    return new Transaction.Input(txId(b), 0);
  }

  private static byte[] txId(int b) {
    return filled(32, b);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
