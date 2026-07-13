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
package com.zw3rk.bean.network.protocols;

import java.util.Arrays;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Predicate;

/**
 * The opportunistic-announce fast path (task #169 / Lat-1): a lock-free, single-slot buffer holding
 * the <b>latest forged block</b>, so a ChainSync responder can roll its header forward to a peer
 * parked at our tip <em>at forge-time</em> — without waiting for the ChainDB append's {@code
 * notifyAll} → serving-thread wakeup to queue behind the settler/backpressure herd on the ChainDB
 * monitor. The producer's {@code ForgeLoop} {@link #publish}es a block the instant it is confirmed
 * on-chain; the relay's {@code ChainDbChainReader} consults {@link #headerAfter} / {@link #blockAt}
 * <em>before</em> its ChainDB read.
 *
 * <p><b>Byte-exact.</b> The buffer stores the very bytes the ChainDB stored — the era-wrapped
 * {@code ns8Header} and the {@code cardanoBlock} union arm — so a peer served from the fast path
 * receives exactly what the ChainDB serve path would send (preserving the CBOR tag-24
 * original-bytes-for- hashing invariant; there is no re-encoding here). Inputs are defensively
 * copied on {@link #publish} and the block is copied out of {@link #blockAt}, so a caller can never
 * mutate the buffered bytes.
 *
 * <p><b>Single slot, matched by parent.</b> Only the latest forge is held (a newer {@link #publish}
 * supersedes the older one). {@link #headerAfter} serves it <em>only</em> to a cursor that names
 * its <em>parent</em> (by hash; the origin for a genesis successor), so a peer at any other point
 * falls through to the ChainDB catch-up path, and a peer already at the forged block is never
 * re-served (no announce loop).
 *
 * <p><b>Reorg safety.</b> The forge publishes only after the block is confirmed on-chain (variant a
 * — nothing is announced for a block bean abandoned, so there is no header to retract), but bean's
 * own forged block can later be orphaned by a competing fork. {@link #retractIfAbsent} lets the
 * reader drop such a stale entry the moment it detects the block left our chain, so it is never
 * re-served (which would otherwise livelock a peer that rolls back to the orphan's parent).
 *
 * <p><b>Thread-safety.</b> A single {@code volatile} reference to an immutable {@link Pending}
 * carrier: {@link #publish}/{@link #retractIfAbsent} are volatile writes, {@link #headerAfter}/
 * {@link #blockAt}/{@link #pendingPoint} are volatile reads — no lock, no monitor. The producer
 * publishes; many peer-serving virtual threads read concurrently. A read observes either the whole
 * previous entry or the whole new one, never a torn mix (the carrier is immutable and swapped
 * atomically). See lode/plan/opportunistic-announce-169.md.
 */
public final class PendingHeaderBuffer {

  /**
   * The bytes the ChainDB stored for the forged block; {@code parentHash} null ⇒ genesis parent.
   */
  private record Pending(byte[] parentHash, Point point, byte[] header, byte[] block) {}

  // The latest forged block, or null when nothing is pending / it was retracted. An AtomicReference:
  // the producer writes it (set), peer-serving threads read it lock-free (get), and the reorg
  // retract clears it with an atomic compare-and-set (FOLLOW-12) so a concurrent publish is never
  // clobbered by a stale clear.
  private final AtomicReference<Pending> pending = new AtomicReference<>();

  /**
   * Publish a freshly forged block (called by the producer the instant the block is confirmed
   * on-chain). {@code parentHash} is the block's real predecessor, or {@code null} for a genesis
   * successor. {@code header} is the era-wrapped {@code ns8Header}; {@code block} is the {@code
   * cardanoBlock} union arm — the exact bytes the ChainDB stored. All arrays are defensively
   * copied. Supersedes any earlier pending entry (single slot).
   */
  public void publish(byte[] parentHash, long slot, byte[] hash, byte[] header, byte[] block) {
    this.pending.set(
        new Pending(
            parentHash == null ? null : parentHash.clone(),
            Point.at(slot, hash), // Point.at defensively copies the hash
            header.clone(),
            block.clone()));
  }

  /**
   * The forged header, if the pending block extends {@code cursor} — i.e. {@code cursor} names the
   * pending block's parent (by hash; the {@linkplain Point#ORIGIN origin} for a genesis successor).
   * Empty otherwise (nothing pending, or the cursor is not the parent), so the caller falls through
   * to its ChainDB read. A lock-free volatile read.
   */
  public Optional<ChainReader.ServedHeader> headerAfter(Point cursor) {
    Pending p = pending.get();
    if (p == null) {
      return Optional.empty();
    }
    boolean extendsCursor =
        cursor.isOrigin()
            ? p.parentHash() == null
            : p.parentHash() != null && Arrays.equals(cursor.hash(), p.parentHash());
    return extendsCursor
        ? Optional.of(new ChainReader.ServedHeader(p.point(), p.header()))
        : Optional.empty();
  }

  /**
   * The forged block bytes, if {@code point} is exactly the pending block's point (for the
   * subsequent BlockFetch). Returns a copy so the buffered bytes cannot be mutated. Empty otherwise
   * (nothing pending, or a different point). A lock-free volatile read.
   *
   * <p>Prefer {@link #blockAtBorrowed} on the hot BlockFetch serve path, where the caller only
   * serialises the bytes to the wire (read-only) and the per-hit clone this method pays is pure
   * waste — see PERF-13.
   */
  public Optional<byte[]> blockAt(Point point) {
    Pending p = pending.get();
    return p != null && p.point().equals(point) ? Optional.of(p.block().clone()) : Optional.empty();
  }

  /**
   * PERF-13: the forged block bytes for the subsequent BlockFetch, <b>borrowed — not copied</b>. If
   * {@code point} is exactly the pending block's point, returns the buffer's own array by reference;
   * empty otherwise. A lock-free volatile read.
   *
   * <p><b>Borrow contract (trust boundary).</b> The returned array is the live buffered reference,
   * so the caller MUST treat it as strictly read-only — serialise it to the wire, never mutate it.
   * This is safe by construction: {@link #publish} stores defensively-copied bytes and the single
   * producer only ever <em>supersedes the whole immutable carrier atomically</em> (never mutates a
   * published array in place), so a borrowed array is never rewritten under a reader. At the tip N
   * peers pull the just-forged block at the most latency-critical instant; each per-hit clone
   * (which {@link #blockAt} pays) is a full-body copy off the serve path here. The relay's serve
   * boundary already hands out the settled store's block bytes by reference on the fall-through
   * path, so borrowing here is consistent with it. A caller that cannot honour read-only must use
   * {@link #blockAt}.
   */
  public Optional<byte[]> blockAtBorrowed(Point point) {
    Pending p = pending.get();
    return p != null && p.point().equals(point) ? Optional.of(p.block()) : Optional.empty();
  }

  /**
   * Drop the pending entry when {@code absentFromChain} reports its block is no longer on our chain
   * — i.e. a reorg orphaned it. Called by the reader on the (cold) rollback path, so a stale entry
   * is never re-served after a fork drops bean's own forged block. A no-op when nothing is pending
   * or the block is still on chain.
   */
  public void retractIfAbsent(Predicate<byte[]> absentFromChain) {
    Pending p = pending.get();
    if (p != null && absentFromChain.test(p.point().hash())) {
      // FOLLOW-12: ATOMIC compare-and-clear on the exact carrier we tested. The previous {@code if
      // (pending == p) pending = null;} was a check-then-act on a plain volatile: a publish of a
      // NEWER forge landing between the check and the null write would be silently clobbered (the
      // block loses its fast-path announce). compareAndSet clears only if the reference is still the
      // carrier we examined — a concurrent publish makes the CAS fail, leaving the newer entry intact.
      pending.compareAndSet(p, null);
    }
  }

  /** The point of the pending forged block, or empty when nothing is pending (test/inspection). */
  public Optional<Point> pendingPoint() {
    Pending p = pending.get();
    return p == null ? Optional.empty() : Optional.of(p.point());
  }
}
