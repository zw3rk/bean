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

import com.zw3rk.bean.network.mux.NodeFatal;

/**
 * The <b>consensus carrier-isolation seam</b> (#20). bean runs its hundreds of network
 * mini-protocols — ChainSync, BlockFetch, KeepAlive, N2C serve and, above all, the best-effort
 * TxSubmission2 tx-diffusion serve/ingest — on <em>virtual threads</em>, which all share ONE
 * bounded carrier pool (the default {@code ForkJoinPool}, parallelism = CPU count). That is the
 * right home for I/O-bound protocol work. But it is the WRONG home for the CPU-bound
 * <em>consensus</em> work whose continuous progress the whole node depends on: forging a block and
 * adopting/validating the best cross-peer chain. When a tx flood saturates every carrier with
 * diffusion work, a consensus loop scheduled as a virtual thread cannot get a carrier to run on —
 * its unpark queues behind the flood — and the adopted tip freezes even though the block bytes have
 * already arrived (the transport-priority fix, #21) and best-effort serving is being shed (the
 * liveness watchdog, #23). #21 delivers the DATA first and #23 sheds the load reactively; this seam
 * closes the remaining gap by guaranteeing the consensus loop gets CARRIER TIME to PROCESS that
 * data, proactively and unconditionally.
 *
 * <p><b>Why a dedicated PLATFORM thread, not a subset carrier pool.</b> Java 25 has no stable
 * public API to pin a chosen subset of virtual threads to their own carrier pool (the
 * per-virtual-thread scheduler is not a stable API). So carrier isolation is achieved the way the
 * JVM makes reliable: run the CPU-bound consensus loop on a dedicated <em>platform</em> thread. A
 * platform thread is scheduled directly by the OS (~1–5 ms granularity) and is <em>structurally
 * immune</em> to starvation by the virtual-thread carrier pool — no amount of diffusion load on the
 * carriers can deny it a run. This is not a new idea in bean: the block-producer loop already runs
 * on exactly such a dedicated platform thread for exactly this reason (see {@code
 * ProducerService#runConsolidated} — the #65/#104 wake-jitter fix: "on a virtual thread the unpark
 * queues behind bean's hundreds of other VTs waiting for a carrier"). This seam generalises that
 * proven pattern and extends it to the second consensus driver — the continuous chain-selection /
 * adoption ticker in {@link MultiPeerFollower#startSelectionTicker}.
 *
 * <p><b>Why per-driver dedicated threads, not a shared bounded work-stealing pool.</b> bean's
 * consensus work is not a stream of many short tasks that would benefit from work-stealing; it is a
 * small, fixed set of long-lived singleton LOOPS (the forge loop; the adoption ticker). A dedicated
 * thread per loop cannot oversubscribe the CPU (there are only a couple of them) and needs no
 * queue, no sizing heuristic, and no shutdown draining of in-flight tasks — the loop's own {@code
 * running} predicate is its lifecycle. A pool would add machinery for no benefit and a
 * shutdown-ordering hazard. So the right shape for bean is: <em>each consensus loop gets its own
 * dedicated platform carrier</em>, which is what this seam hands out.
 *
 * <p><b>Safety.</b> Moving a loop from a virtual to a platform thread is a <em>scheduler-only</em>
 * change: it alters nothing about the loop's synchronization. Java monitors, {@code synchronized}
 * blocks, {@code wait}/{@code notify} and blocking {@code Future.get} behave identically on a
 * platform thread and a virtual one (same Java Memory Model, same monitor semantics), so a loop
 * that does not deadlock on a virtual thread does not deadlock on a platform thread. The
 * <em>only</em> behavioural differences are the two we want: (1) OS scheduling instead of
 * carrier-pool scheduling (the whole point), and (2) a blocked loop consumes one OS thread instead
 * of parking a virtual thread — negligible, because these loops are few and singleton. The
 * consensus loop must therefore still hand any blocking, unbounded <em>network</em> I/O off to a
 * virtual-thread pool (as {@code MultiPeerFollower}'s reorg fetch already does via {@code
 * withinBudget} + a bounded time budget), so the dedicated carrier is never tied up on a hung
 * socket read.
 *
 * <p>Stateless by design — no instance state, no shared mutable field, no global scheduler to
 * thread through the composition root. Each call independently starts a fresh dedicated carrier.
 * This keeps the seam a pure, side-effect-free factory (per the project's functional-style default)
 * that any consensus driver can call.
 */
final class ConsensusScheduler {

  private ConsensusScheduler() {}

  /**
   * Start {@code loopBody} on a fresh, dedicated <b>platform</b> thread — a consensus carrier the
   * virtual-thread pool can never starve. The thread is a <em>daemon</em> so it never blocks JVM
   * exit (the loop's own {@code running} predicate governs its lifetime, exactly as the
   * pre-existing virtual-thread ticker did), and it is named for observability in thread dumps.
   *
   * @param name the thread name (e.g. {@code "chain-select"}), surfaced in stack/thread dumps
   * @param loopBody the consensus loop to run; it is responsible for its own termination (typically
   *     a {@code while (running) { … }} that exits when the node stops)
   * @return the started platform thread, so the caller can {@code interrupt}/{@code join} it at
   *     shutdown just as it did the former virtual-thread ticker
   */
  static Thread startDedicatedLoop(String name, Runnable loopBody) {
    // WS78: a consensus loop is node-wide. Whatever its body does not handle (an Error, or an
    // exception its contract does not catch) halts the node rather than leaving it running without
    // the loop (WS77: chain-select died silently on a StackOverflowError).
    return Thread.ofPlatform()
        .name(name)
        .daemon()
        .uncaughtExceptionHandler(NodeFatal.HANDLER)
        .start(loopBody);
  }
}
