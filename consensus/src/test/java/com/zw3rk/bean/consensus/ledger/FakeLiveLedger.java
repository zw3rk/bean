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
package com.zw3rk.bean.consensus.ledger;

import com.zw3rk.bean.consensus.HeaderValidator;
import com.zw3rk.bean.consensus.runtime.PreDecodedBlock;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.TickedLedgerView;
import com.zw3rk.bean.ledger.conway.VoteDelegationState;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Function;

/**
 * A small in-memory {@link LiveLedger} for testing the contract kit itself. Its "state" at slot
 * {@code s} is just {@code s}: every component (header, UTxO handle, treasury, parameters) answers
 * for the slot it was captured at, so a torn view is visible as components that disagree.
 *
 * <p>{@link Mode#CORRECT} passes the kit. The other modes are deliberate defects the kit must
 * catch.
 */
final class FakeLiveLedger implements LiveLedger {

  enum Mode {
    /** Immutable views captured from one volatile record. */
    CORRECT,
    /** Views read their components from live fields when asked: they tear when the tip moves. */
    TORN,
    /** {@code atTip()} takes the ordering lock: the mempool deadlock M1 forbids. */
    LOCKING_AT_TIP,
    /** {@code rollbackTo} pops frames before it checks the target: a partial pop. */
    PARTIAL_ROLLBACK
  }

  private static final SettledStore NO_STORE =
      new SettledStore() {
        @Override
        public UtxoLookup lookup(byte[] txId, long ix) {
          throw new UnsupportedOperationException();
        }

        @Override
        public void put(byte[] txId, long ix, byte[] value, long slot) {
          throw new UnsupportedOperationException();
        }

        @Override
        public void delete(byte[] txId, long ix, long slot) {
          throw new UnsupportedOperationException();
        }

        @Override
        public UtxoRun flush(long slot) {
          throw new UnsupportedOperationException();
        }

        @Override
        public long highestFlushedSlot() {
          return 0;
        }
      };

  final ReentrantLock orderingLock = new ReentrantLock();
  private final Mode mode;
  private final int k;

  /** Slots of the retained chain, oldest first: the floor, then up to k frames. */
  private final List<Long> chain = new ArrayList<>();

  private final Map<Long, Tip> retained = new ConcurrentHashMap<>();
  private volatile Tip tip;

  // Live component slots, written one after the other inside apply/rollback (TORN reads them).
  private volatile long liveHeaderSlot;
  private volatile long liveUtxoSlot;

  FakeLiveLedger(Mode mode, int k) {
    this.mode = mode;
    this.k = k;
    publish(0);
    chain.add(0L);
  }

  // ---- the chain ----

  private static LedgerPoint pointAt(long slot) {
    return new LedgerPoint(slot, ByteBuffer.allocate(32).putLong(slot).array());
  }

  private static Tip tipAt(long slot) {
    HeaderState h =
        new HeaderState(
            new PraosNonces(
                Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL),
            slot / 10,
            slot,
            new byte[32],
            Map.of(),
            10,
            HeaderValidator.LeiosPredecessor.UNKNOWN);
    // S4b: the fake serves its epoch's η as live with the next epoch frozen, so the kit's
    // concurrent run exercises a present epochNonceFor without a header monitor.
    Tip.EpochNonces nonces =
        new Tip.EpochNonces(slot / 10, new byte[32], new byte[32], true);
    return new Tip(
        pointAt(slot), slot, slot / 10, 10, h, slot, OptionalLong.of(slot * 100), true, nonces);
  }

  private void publish(long slot) {
    Tip t = tipAt(slot);
    retained.put(slot, t);
    liveHeaderSlot = slot;
    Thread.onSpinWait(); // the window in which a live read of two components can tear
    liveUtxoSlot = slot;
    tip = t;
  }

  @Override
  public Applied apply(PreDecodedBlock block) {
    orderingLock.lock();
    try {
      long slot = block.point().slot();
      if (slot <= chain.get(chain.size() - 1)) {
        throw new IllegalArgumentException("block " + slot + " does not extend the tip");
      }
      chain.add(slot);
      if (chain.size() > k + 1) {
        retained.remove(chain.remove(0));
      }
      publish(slot);
      return new Applied(tip);
    } finally {
      orderingLock.unlock();
    }
  }

  @Override
  public Applied applyCertified(PreDecodedBlock block, List<byte[]> closure) {
    return apply(block);
  }

  @Override
  public boolean canRollbackTo(LedgerPoint p) {
    orderingLock.lock();
    try {
      return chain.contains(p.slot()) && pointAt(p.slot()).equals(p);
    } finally {
      orderingLock.unlock();
    }
  }

  @Override
  public void rollbackTo(LedgerPoint p) throws RollbackBeyondRetention {
    orderingLock.lock();
    try {
      if (mode == Mode.PARTIAL_ROLLBACK) {
        // Defect: pop first, check after.
        while (chain.size() > 1 && chain.get(chain.size() - 1) > p.slot()) {
          retained.remove(chain.remove(chain.size() - 1));
        }
        publish(chain.get(chain.size() - 1));
        if (!canRollbackTo(p)) {
          throw new RollbackBeyondRetention("below the floor: " + p);
        }
        return;
      }
      if (!canRollbackTo(p)) {
        throw new RollbackBeyondRetention("below the floor or off the chain: " + p);
      }
      while (chain.get(chain.size() - 1) > p.slot()) {
        retained.remove(chain.remove(chain.size() - 1));
      }
      publish(p.slot());
    } finally {
      orderingLock.unlock();
    }
  }

  // ---- reads ----

  @Override
  public Tip tip() {
    return tip;
  }

  @Override
  public LedgerView atTip() {
    if (mode == Mode.LOCKING_AT_TIP) {
      orderingLock.lock();
      try {
        return new FakeView(tip);
      } finally {
        orderingLock.unlock();
      }
    }
    return new FakeView(tip);
  }

  @Override
  public Optional<LedgerView> viewAt(LedgerPoint p) {
    orderingLock.lock(); // R2: a past capture runs under the ordering lock
    try {
      Tip t = retained.get(p.slot());
      if (t == null || !t.point().equals(p)) {
        return Optional.empty();
      }
      return Optional.of(new FakeView(t));
    } finally {
      orderingLock.unlock();
    }
  }

  @Override
  public BranchOverlay overlay(LedgerView anchor) {
    throw new UnsupportedOperationException("not part of the S1 contract");
  }

  @Override
  public Optional<PoolDistribution> leiosCommitteeDistributionForEpoch(long epoch) {
    return Optional.empty();
  }

  @Override
  public Set<String> poolsChangedAtBoundary(long epoch) {
    return Set.of();
  }

  @Override
  public long currentEpoch() {
    return tip.epoch();
  }

  @Override
  public Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
    return Optional.empty();
  }

  @Override
  public Optional<TickedLedgerView> tickedView(TickedLedgerView.Request request) {
    return Optional.empty();
  }

  @Override
  public RewardAccountView.Accounts lookup(Collection<Credential> credentials) {
    throw new UnsupportedOperationException();
  }

  @Override
  public long accountsVersion() {
    return tip.accountsVersion();
  }

  /** The view: CORRECT captures one {@link Tip}; TORN reads live fields at each call. */
  private final class FakeView implements LedgerView {
    private final Tip at;
    private final LedgerHandle handle;
    private volatile boolean closed;

    FakeView(Tip at) {
      this.at = at;
      this.handle = LedgerHandle.base(NO_STORE).apply(Map.of(), at.point().slot());
    }

    private void open() {
      if (closed) {
        throw new IllegalStateException("view closed");
      }
    }

    private boolean torn() {
      return mode == Mode.TORN;
    }

    @Override
    public LedgerPoint point() {
      return at.point();
    }

    @Override
    public long epoch() {
      open();
      return at.epoch();
    }

    @Override
    public HeaderState header() {
      open();
      return torn() ? tipAt(liveHeaderSlot).header() : at.header();
    }

    @Override
    public RewardAccountView.Accounts accounts(Collection<Credential> credentials) {
      throw new UnsupportedOperationException();
    }

    @Override
    public CertState certState(Collection<Credential> credentials, Collection<String> poolIds) {
      throw new UnsupportedOperationException();
    }

    @Override
    public GovState govState() {
      throw new UnsupportedOperationException();
    }

    @Override
    public VoteDelegationState voteDelegation() {
      throw new UnsupportedOperationException();
    }

    @Override
    public ConstitutionalCommitteeState committee() {
      throw new UnsupportedOperationException();
    }

    @Override
    public byte[] protocolParams() {
      open();
      return ByteBuffer.allocate(8).putLong(torn() ? liveUtxoSlot : at.point().slot()).array();
    }

    @Override
    public OptionalLong treasury() {
      open();
      return torn() ? OptionalLong.of(liveUtxoSlot * 100) : at.treasury();
    }

    @Override
    public LedgerHandle utxo() {
      open();
      return torn() ? LedgerHandle.base(NO_STORE).apply(Map.of(), liveUtxoSlot) : handle;
    }

    @Override
    public <R> R readCore(Function<LedgerState, R> read) {
      throw new UnsupportedOperationException("the fake has no core ledger state");
    }

    @Override
    public byte[] digest() {
      open();
      return ByteBuffer.allocate(8).putLong(at.point().slot()).array();
    }

    @Override
    public void close() {
      closed = true;
    }
  }

  /**
   * The slots the components of {@code v} answer for, read now (header, UTxO, params, treasury).
   */
  static List<Long> componentSlots(LedgerView v) {
    return List.of(
        v.header().lastFoldedSlot(),
        v.utxo().slot(),
        ByteBuffer.wrap(v.protocolParams()).getLong(),
        v.treasury().getAsLong() / 100);
  }
}
