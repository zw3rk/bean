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
package com.zw3rk.bean.network.protocols.leios.demo;

import com.zw3rk.bean.crypto.BytesKey;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Function;
import java.util.function.LongSupplier;

/**
 * BF-5: <b>admission for Leios fetch requests</b> — how many copies of one datum (an EB body, or an
 * EB's tx closure) may be requested at once across all peers, and how many reply bytes may be
 * outstanding across all Leios fetches of one node.
 *
 * <p><b>Why (LEIOS-W51 N2, N11).</b> The audited upstream fetch logic requests the same datum from
 * every offering peer ({@code Decision.hs:841-863}, same-peer dedup only at {@code :1046-1066}),
 * admits no per-job multiplicity cap ({@code Jobs.hs:220-221} TODO), has no global byte budget
 * ("the only 'global limit' falls out as this per-peer cap multiplied by the peer count", {@code
 * :865-871}), and decodes and hashes each redundant reply before discarding it. Bean's in-window
 * ladder raced up to {@code raceWidth} (default 8) sources per EB, and every one that held the EB
 * answered with the full body and closure: the same shape, bounded only by the ring. The w50
 * runtime had the cure, a hedge gate ({@code all stalled (workOwners …)}, w50 {@code
 * Runtime.hs:299-304}); this class mirrors it.
 *
 * <h2>Semantics</h2>
 *
 * <ul>
 *   <li><b>Copies.</b> An attempt that is about to request a datum first {@link #enter}s it and
 *       holds the returned {@link Copy} until it is done with the datum. The first copy is admitted
 *       at once: a single offering peer pays no added latency.
 *   <li><b>Hedge gate.</b> A further copy is admitted only while every current copy is
 *       <em>stalled</em>: it has a request outstanding for at least {@code hedgeMillis} with no
 *       reply. A copy between requests, or waiting for byte budget, is not stalled and keeps the
 *       gate shut (w50: "fresh queued/undispatched copies suppress further hedges"). A copy that
 *       ends (served, absent, failed, timed out) leaves at once, so the next waiter is admitted
 *       without waiting for a stall.
 *   <li><b>Multiplicity cap.</b> At most {@code maxCopies} copies of one datum exist at once,
 *       stalled or not (default 2: one primary, one hedge).
 *   <li><b>Byte budget.</b> Each request reserves its reply bytes ({@link Copy#request}) and gives
 *       them back when the reply arrives, times out or fails ({@link Copy#replied}), or the copy
 *       closes. A request waits while the reservation would exceed {@code maxOutstandingBytes}; a
 *       request larger than the whole budget still goes out when nothing else is outstanding, so
 *       the budget can delay a fetch but never deadlock it.
 *   <li><b>Waiting.</b> A waiter stops as soon as the datum is held locally (another copy won), the
 *       caller stops it (race cancelled, thread interrupted), or its deadline passes. A refused
 *       caller sends nothing.
 * </ul>
 *
 * <p><b>Scope.</b> One instance per {@link LeiosRelayStore} ({@link
 * LeiosRelayStore#fetchAdmission()}), the node's Leios relay that every fetch path deposits into,
 * so the cap and the budget are node-wide and two stores (tests) never share a gate.
 *
 * <p><b>Overrides</b> (lenient {@code -D} parsing, as for the other {@code cardano.bean.leios.*}
 * knobs — a malformed value keeps the default): {@value #ENABLED_PROPERTY}{@code =false} is the
 * rollback to the pre-BF-5 behaviour exactly (no gate, no budget, no redundant-reply discard);
 * {@value #MAX_COPIES_PROPERTY}, {@value #HEDGE_MILLIS_PROPERTY} and {@value
 * #MAX_OUTSTANDING_BYTES_PROPERTY} tune the three bounds. Upstream has no protocol parameter for
 * any of them (its per-peer budget is a static constant), so the defaults are Bean constants.
 */
public final class LeiosFetchAdmission {

  /** {@code false} disables the whole admission (the rollback); anything else keeps it on. */
  public static final String ENABLED_PROPERTY = "cardano.bean.leios.fetch.admission";

  /** At most this many concurrent copies of one datum, across all peers. */
  public static final String MAX_COPIES_PROPERTY = "cardano.bean.leios.fetch.maxCopies";

  /** How long a copy's request must go unanswered before a hedge copy may be admitted. */
  public static final String HEDGE_MILLIS_PROPERTY = "cardano.bean.leios.fetch.hedgeMillis";

  /** The node-wide budget of reply bytes outstanding across all Leios fetch requests. */
  public static final String MAX_OUTSTANDING_BYTES_PROPERTY =
      "cardano.bean.leios.fetch.maxOutstandingBytes";

  /** One primary and one hedge (the audit's recommendation). */
  public static final int MAX_COPIES_DEFAULT = 2;

  /**
   * A third of the in-window per-reply bound ({@link
   * LeiosClosurePuller#IN_WINDOW_REPLY_TIMEOUT_NANOS}, 1.5 s), so a stalled primary still leaves
   * room for a hedge inside the same rung. An absent answer (measured p50 92 ms, p90 550 ms) ends
   * its copy and needs no hedge at all.
   */
  public static final long HEDGE_MILLIS_DEFAULT = 500;

  /**
   * 16 MiB: about 25 outstanding requests at the largest reservation, above what Bean's own fetch
   * concurrency issues in honest operation (three ladder rungs × two copies, four prefetches, the
   * standing link, the repair sweep), so it binds only on a fan-out, never on the honest path.
   */
  public static final long MAX_OUTSTANDING_BYTES_DEFAULT = 16L << 20;

  /**
   * The reservation for an EB body request. A dial states no offered size, so the reservation is
   * the largest legal W41+ block message.
   */
  public static final long BODY_RESERVATION_BYTES = LeiosResourceLimits.W41_MAX_BLOCK_MESSAGE_BYTES;

  /** Longest single wait between re-checks of the held/stop conditions and stall clocks. */
  private static final long POLL_NANOS = TimeUnit.MILLISECONDS.toNanos(10);

  private static final long NOT_SENT = Long.MIN_VALUE;

  private static final System.Logger LOG = System.getLogger(LeiosFetchAdmission.class.getName());

  /** What one copy is for. */
  public enum Kind {
    /** An EB body ({@code MsgLeiosBlockRequest}). */
    BODY,
    /** An EB's tx closure ({@code MsgLeiosBlockTxsRequest}, every batch of one pull). */
    CLOSURE
  }

  /**
   * The bounds.
   *
   * @param enabled false: no gate, no budget, no discard (the pre-BF-5 behaviour)
   * @param maxCopies concurrent copies of one datum, at least 1
   * @param hedgeNanos unanswered time after which a copy counts as stalled, at least 0
   * @param maxOutstandingBytes node-wide outstanding reply bytes, at least 1
   */
  public record Config(boolean enabled, int maxCopies, long hedgeNanos, long maxOutstandingBytes) {
    public Config {
      if (maxCopies < 1) {
        throw new IllegalArgumentException("maxCopies must be at least 1: " + maxCopies);
      }
      if (hedgeNanos < 0) {
        throw new IllegalArgumentException("hedgeNanos must not be negative: " + hedgeNanos);
      }
      if (maxOutstandingBytes < 1) {
        throw new IllegalArgumentException(
            "maxOutstandingBytes must be at least 1: " + maxOutstandingBytes);
      }
    }

    /** The defaults: on, 2 copies, 500 ms hedge, 16 MiB. */
    public static Config defaults() {
      return new Config(
          true,
          MAX_COPIES_DEFAULT,
          TimeUnit.MILLISECONDS.toNanos(HEDGE_MILLIS_DEFAULT),
          MAX_OUTSTANDING_BYTES_DEFAULT);
    }

    /** The rollback: every request admitted at once, nothing counted or discarded. */
    public static Config disabled() {
      Config d = defaults();
      return new Config(false, d.maxCopies(), d.hedgeNanos(), d.maxOutstandingBytes());
    }

    /** The live system properties. */
    public static Config fromSystemProperties() {
      return fromProperties(System::getProperty);
    }

    /**
     * The testable form. A missing or malformed value keeps its default (a typo costs the override,
     * never the node), and says so in the log.
     */
    public static Config fromProperties(Function<String, String> property) {
      String enabled = property.apply(ENABLED_PROPERTY);
      boolean on = enabled == null || !"false".equalsIgnoreCase(enabled.trim());
      int copies =
          (int) parse(property, MAX_COPIES_PROPERTY, 1, Integer.MAX_VALUE, MAX_COPIES_DEFAULT);
      long hedgeMillis =
          parse(
              property,
              HEDGE_MILLIS_PROPERTY,
              0,
              Long.MAX_VALUE / 1_000_000L,
              HEDGE_MILLIS_DEFAULT);
      long bytes =
          parse(
              property,
              MAX_OUTSTANDING_BYTES_PROPERTY,
              1,
              Long.MAX_VALUE,
              MAX_OUTSTANDING_BYTES_DEFAULT);
      return new Config(on, copies, TimeUnit.MILLISECONDS.toNanos(hedgeMillis), bytes);
    }

    private static long parse(
        Function<String, String> property, String name, long min, long max, long fallback) {
      String raw = property.apply(name);
      if (raw == null) {
        return fallback;
      }
      try {
        long parsed = Long.parseLong(raw.trim());
        if (parsed >= min && parsed <= max) {
          return parsed;
        }
      } catch (NumberFormatException malformed) {
        // fall through to the default
      }
      LOG.log(
          System.Logger.Level.WARNING,
          "-D" + name + "=" + raw + " is not in [" + min + ", " + max + "] — keeping " + fallback);
      return fallback;
    }
  }

  /** The admission counters. One set per instance, and one process-wide set for /metrics. */
  public static final class Counters {
    private final AtomicLong admitted = new AtomicLong();
    private final AtomicLong hedges = new AtomicLong();
    private final AtomicLong cappedMultiplicity = new AtomicLong();
    private final AtomicLong cappedBytes = new AtomicLong();
    private final AtomicLong redundantDiscarded = new AtomicLong();
    private final AtomicLong heldWhileWaiting = new AtomicLong();
    private final AtomicLong deferred = new AtomicLong();
    private final AtomicLong outstandingBytes = new AtomicLong();

    /** Copies admitted, primaries and hedges. */
    public long admitted() {
      return admitted.get();
    }

    /** Copies admitted next to an existing copy, because every existing copy had stalled. */
    public long hedges() {
      return hedges.get();
    }

    /** Copies held back at least once by the hedge gate or the multiplicity cap. */
    public long cappedMultiplicity() {
      return cappedMultiplicity.get();
    }

    /** Requests held back at least once by the node-wide byte budget. */
    public long cappedBytes() {
      return cappedBytes.get();
    }

    /** Replies dropped undecoded because their datum was already held. */
    public long redundantDiscarded() {
      return redundantDiscarded.get();
    }

    /** Waiters that stopped because another copy acquired the datum first. */
    public long heldWhileWaiting() {
      return heldWhileWaiting.get();
    }

    /** Copies or requests refused at their deadline or stopped while waiting; nothing was sent. */
    public long deferred() {
      return deferred.get();
    }

    /** Reply bytes reserved by requests now outstanding. */
    public long outstandingBytes() {
      return outstandingBytes.get();
    }
  }

  private static final Counters TOTALS = new Counters();

  /** The process-wide counters (every instance), for /metrics. */
  public static Counters totals() {
    return TOTALS;
  }

  private record Key(Kind kind, long slot, BytesKey ebHash) {}

  private final Config config;
  private final LongSupplier nanoClock;
  private final Counters counters = new Counters();
  private final ReentrantLock lock = new ReentrantLock();
  private final Condition changed = lock.newCondition();
  private final Map<Key, List<Copy>> owners = new HashMap<>(); // guarded by lock
  private long outstandingBytes; // guarded by lock

  /** Production: the live system properties, the system clock. */
  public static LeiosFetchAdmission fromSystemProperties() {
    return new LeiosFetchAdmission(Config.fromSystemProperties(), System::nanoTime);
  }

  /** Explicit bounds and clock (tests). */
  public LeiosFetchAdmission(Config config, LongSupplier nanoClock) {
    this.config = java.util.Objects.requireNonNull(config, "config");
    this.nanoClock = java.util.Objects.requireNonNull(nanoClock, "nanoClock");
  }

  /** The bounds in force. */
  public Config config() {
    return config;
  }

  /** Whether admission is on (off: every call admits at once and nothing is discarded). */
  public boolean enabled() {
    return config.enabled();
  }

  /** This instance's counters. */
  public Counters counters() {
    return counters;
  }

  /** The deadline {@code timeoutNanos} from now on this instance's clock (saturating). */
  public long deadlineAfter(long timeoutNanos) {
    long now = nanoClock.getAsLong();
    long timeout = Math.max(0, timeoutNanos);
    return now > Long.MAX_VALUE - timeout ? Long.MAX_VALUE : now + timeout;
  }

  /**
   * The stop condition for a caller without one of its own: its thread was interrupted (a race
   * loser being torn down, or shutdown).
   */
  public static BooleanSupplier interrupted() {
    return () -> Thread.currentThread().isInterrupted();
  }

  /**
   * Admit one copy of {@code (kind, point)}, waiting under the hedge gate and the multiplicity cap
   * until {@code deadlineNanos} (on this instance's clock).
   *
   * @param held true once the datum is held locally; checked outside the lock, before every wait
   * @param stop true once the caller no longer wants the datum (race lost, thread stopping)
   * @return the copy, to be closed when the attempt is done with the datum; {@code null} when it
   *     was not admitted — {@code held} turned true, {@code stop} did, the thread was interrupted
   *     (its flag is kept), or the deadline passed. Nothing may be requested without a copy.
   */
  public Copy enter(
      Kind kind, DemoPoint point, long deadlineNanos, BooleanSupplier held, BooleanSupplier stop) {
    if (!config.enabled()) {
      return new Copy(null);
    }
    Key key = new Key(kind, point.slot(), BytesKey.of(point.ebHash()));
    boolean waited = false;
    while (true) {
      if (held.getAsBoolean()) {
        if (waited) {
          bump(c -> c.heldWhileWaiting);
        }
        return null;
      }
      if (stop.getAsBoolean() || Thread.currentThread().isInterrupted()) {
        bump(c -> c.deferred);
        return null;
      }
      lock.lock();
      try {
        long now = nanoClock.getAsLong();
        List<Copy> current = owners.get(key);
        int n = current == null ? 0 : current.size();
        if (n == 0 || (n < config.maxCopies() && allStalled(current, now))) {
          Copy copy = new Copy(key);
          owners.computeIfAbsent(key, k -> new ArrayList<>(config.maxCopies())).add(copy);
          bump(c -> c.admitted);
          if (n > 0) {
            bump(c -> c.hedges);
          }
          return copy;
        }
        if (!waited) {
          bump(c -> c.cappedMultiplicity);
          waited = true;
        }
        long remaining = deadlineNanos - now;
        if (remaining <= 0) {
          bump(c -> c.deferred);
          return null;
        }
        changed.awaitNanos(Math.min(remaining, Math.min(POLL_NANOS, untilStall(current, now))));
      } catch (InterruptedException stopped) {
        Thread.currentThread().interrupt(); // the caller's teardown; keep the flag for it
        bump(c -> c.deferred);
        return null;
      } finally {
        lock.unlock();
      }
    }
  }

  /** Every copy has a request outstanding for at least the hedge time. Under the lock. */
  private boolean allStalled(List<Copy> copies, long now) {
    for (Copy copy : copies) {
      if (copy.sentNanos == NOT_SENT || now - copy.sentNanos < config.hedgeNanos()) {
        return false;
      }
    }
    return true;
  }

  /** How long until the youngest outstanding request turns stalled (a bound on the wait). */
  private long untilStall(List<Copy> copies, long now) {
    long until = Long.MAX_VALUE;
    for (Copy copy : copies) {
      if (copy.sentNanos != NOT_SENT) {
        until = Math.min(until, Math.max(1, copy.sentNanos + config.hedgeNanos() - now));
      }
    }
    return until;
  }

  /** A reply arrived for a datum the store already holds and was dropped undecoded. */
  public void redundantDiscarded() {
    bump(c -> c.redundantDiscarded);
  }

  private void bump(Function<Counters, AtomicLong> field) {
    field.apply(counters).incrementAndGet();
    field.apply(TOTALS).incrementAndGet();
  }

  /** One status line (ops/tests). */
  public String status() {
    lock.lock();
    int copies = 0;
    try {
      for (List<Copy> c : owners.values()) {
        copies += c.size();
      }
    } finally {
      lock.unlock();
    }
    return "fetch-admission: on="
        + config.enabled()
        + " maxCopies="
        + config.maxCopies()
        + " hedgeMs="
        + TimeUnit.NANOSECONDS.toMillis(config.hedgeNanos())
        + " budget="
        + config.maxOutstandingBytes()
        + " copies="
        + copies
        + " outstanding="
        + counters.outstandingBytes()
        + " admitted="
        + counters.admitted()
        + " hedges="
        + counters.hedges()
        + " capped-copies="
        + counters.cappedMultiplicity()
        + " capped-bytes="
        + counters.cappedBytes()
        + " redundant="
        + counters.redundantDiscarded()
        + " held-waiting="
        + counters.heldWhileWaiting()
        + " deferred="
        + counters.deferred();
  }

  /**
   * One attempt's claim on one datum. Confined to the attempt's thread; {@link #close} is
   * idempotent. With admission off it is a no-op claim that admits every request at once.
   */
  public final class Copy implements AutoCloseable {
    private final Key key; // null: admission off, nothing tracked
    private long reservedBytes; // guarded by lock
    private long sentNanos = NOT_SENT; // guarded by lock
    private boolean closed; // guarded by lock

    private Copy(Key key) {
      this.key = key;
    }

    /**
     * Reserve {@code bytes} of the node-wide reply budget for the request about to go out, and
     * start its stall clock. Waits while the budget is full, until {@code deadlineNanos}.
     *
     * @return true when the request may be sent; false when it may not (deadline, stop, interrupt,
     *     or a closed copy) — send nothing
     */
    public boolean request(long bytes, long deadlineNanos, BooleanSupplier stop) {
      if (key == null) {
        return true;
      }
      long want = Math.max(0, bytes);
      boolean waited = false;
      lock.lock();
      try {
        releaseReservation(); // a previous request this copy never reported answered
        while (true) {
          if (closed) {
            return false;
          }
          long now = nanoClock.getAsLong();
          if (outstandingBytes == 0 || outstandingBytes + want <= config.maxOutstandingBytes()) {
            outstandingBytes += want;
            reservedBytes = want;
            sentNanos = now;
            counters.outstandingBytes.addAndGet(want);
            TOTALS.outstandingBytes.addAndGet(want);
            return true;
          }
          if (!waited) {
            bump(c -> c.cappedBytes);
            waited = true;
          }
          long remaining = deadlineNanos - now;
          if (remaining <= 0 || stop.getAsBoolean()) {
            bump(c -> c.deferred);
            return false;
          }
          changed.awaitNanos(Math.min(remaining, POLL_NANOS));
        }
      } catch (InterruptedException stopped) {
        Thread.currentThread().interrupt();
        bump(c -> c.deferred);
        return false;
      } finally {
        lock.unlock();
      }
    }

    /** The request's reply arrived, timed out or failed: give its bytes back, stop its clock. */
    public void replied() {
      if (key == null) {
        return;
      }
      lock.lock();
      try {
        releaseReservation();
      } finally {
        lock.unlock();
      }
    }

    /** The attempt is done with the datum: leave, releasing any reservation. Idempotent. */
    @Override
    public void close() {
      if (key == null) {
        return;
      }
      lock.lock();
      try {
        if (closed) {
          return;
        }
        closed = true;
        releaseReservation();
        List<Copy> copies = owners.get(key);
        if (copies != null) {
          copies.remove(this);
          if (copies.isEmpty()) {
            owners.remove(key);
          }
        }
        changed.signalAll();
      } finally {
        lock.unlock();
      }
    }

    /** Under the lock. */
    private void releaseReservation() {
      if (sentNanos == NOT_SENT && reservedBytes == 0) {
        return;
      }
      outstandingBytes -= reservedBytes;
      counters.outstandingBytes.addAndGet(-reservedBytes);
      TOTALS.outstandingBytes.addAndGet(-reservedBytes);
      reservedBytes = 0;
      sentNanos = NOT_SENT;
      changed.signalAll();
    }
  }
}
