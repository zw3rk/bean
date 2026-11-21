---
type: Postmortem
title: "Postmortem: an LSM compaction closing a run's shared Arena left platform-thread readers interrupted (JDK 22–25)"
---

# Postmortem: an LSM compaction closing a run's shared Arena left platform-thread readers interrupted

- **Date:** found 2026-11-20 (HC21 `MultiForkUtxoSinkPinTest` flake); fixed on master 2026-11-21 (`4a0d660c5`)
- **Severity:** latent. No production incident was traced to it. A hit closes a shared `FileChannel` or makes an
  interrupt-aware loop exit, and three platform threads (`chain-select`, `block-producer`,
  `multipeer-gate-monitor`) exit silently on an interrupt.
- **Status:** fixed in bean (reader leases). The JDK side is fixed in JDK 26 by JDK-8306324; no 25u backport was
  found (2026-11-21).
- **Components:** `storage` — `UtxoRun`, `LsmUtxoStore` (lookup, contains, scanLive, compaction, close)

## What happened

`LsmUtxoStore` keeps the live UTxO as a memtable plus sorted runs. Each run maps its files into memory through its
own `Arena.ofShared()`. A compaction reclaimed a merged-away run by closing that arena at once
(`compactSegment → closeQuietly → UtxoRun.close`), while readers could still be inside it. The store expected the
documented outcome — a reader inside the run gets an `IllegalStateException` — and retried such a read with the
fresh run list ("run reclaimed").

The retry was correct, but on JDK 22–25 a platform-thread reader was also left **interrupted**, with no
`Thread.interrupt()` call anywhere. Its next interruptible channel operation then threw
`ClosedByInterruptException`, and the JDK closed that channel. In the larger repro (macOS aarch64, 150 trials), every
interrupted reader's next `FileChannel` read threw `ClosedByInterruptException`: 83 of 83 on Temurin 25.0.3, 129 of
129 on GraalVM CE 25.0.2. HC21's pin test failed when a pinned by-address scan's table channel was closed this way.
Virtual threads are never affected.

## Root cause (JDK)

- **JDK 22, JDK-8310644** ("Make panama memory segment close use async handshakes", openjdk/jdk `159465324fc4`,
  2023-11-29): closing a shared arena no longer fails while another thread is inside one of its segments.
  Instead, it delivers the close to that thread as an asynchronous exception, the `IllegalStateException`.
  JDK 21, where the API was still a preview, refuses the close instead
  (`IllegalStateException: Session is acquired by 1 clients`).
- **JDK 22–25, `JavaThread::install_async_exception`:** after installing the asynchronous handshake, it sets the
  target thread's Java interrupt status with `java_lang_Thread::set_interrupted(threadObj(), true)`, but only when
  the target is not a virtual thread. The comment says "so it will wake up from a potential wait()/sleep()/park()";
  the code dates from `Thread.stop`.
- **JDK 26, JDK-8306324** ("StopThread results in thread being marked as interrupted, leading to unexpected
  InterruptedException", openjdk/jdk `e801e51311b3`, 2025-08-02): replaced that line with `this->interrupt()`, which
  wakes the thread without setting its interrupt status. It was reported against JVMTI `StopThread`. The shared-arena
  close is a second trigger, from public API, on the current LTS.

## Minimal reproducer

`java Minimal.java` (`-Dvirtual=true` for the virtual-thread control). It exits 1 when any reader is left
interrupted.

```java
import java.lang.foreign.*;
import java.util.concurrent.CountDownLatch;

public class Minimal {
  public static void main(String[] args) throws Exception {
    boolean virtual = Boolean.getBoolean("virtual"); // -Dvirtual=true: control
    int n = 0, trials = 100;
    for (int t = 0; t < trials; t++) {
      Arena arena = Arena.ofShared();
      MemorySegment seg = arena.allocate(64L << 20);
      CountDownLatch started = new CountDownLatch(1);
      boolean[] interrupted = new boolean[1];
      Runnable reader = () -> {
        byte[] dst = new byte[4 << 20];
        started.countDown();
        try {
          while (true) MemorySegment.copy(seg, ValueLayout.JAVA_BYTE, 0, dst, 0, dst.length);
        } catch (IllegalStateException closed) { // the documented outcome of the close
          interrupted[0] = Thread.currentThread().isInterrupted(); // must be false
        }
      };
      Thread th = virtual ? Thread.ofVirtual().start(reader) : Thread.ofPlatform().start(reader);
      started.await();
      Thread.sleep(1);
      arena.close(); // nobody calls th.interrupt()
      th.join();
      if (interrupted[0]) n++;
    }
    System.out.println((virtual ? "virtual" : "platform") + " interrupted after ISE: " + n + "/" + trials);
    if (n > 0) System.exit(1);
  }
}
```

## JDK matrix (2026-11-21)

Five invocations of `Minimal.java` per row, 100 trials each. A cell gives, per invocation, how many platform-thread
readers were still interrupted after catching the `IllegalStateException`. Virtual threads were 0 in every run. The
JDKs are Temurin: Adoptium tarballs checked against their published SHA-256, or nixpkgs builds. Hosts: macOS 26
aarch64; x86_64 NixOS 26.05 on Linux 6.18.57 with `-Xmx256m`.

| JDK | macOS aarch64 | x86_64 Linux | verdict |
|---|---|---|---|
| 21.0.13 / 21.0.11 (preview FFM) | — | — | refuses the close |
| 22.0.2 | 49 55 49 23 21 | 75 80 80 71 82 | reproduces |
| 23.0.2 | 40 27 45 59 56 | 40 79 84 82 77 | reproduces |
| 24.0.2 | 23 39 36 31 35 | 80 51 69 85 75 | reproduces |
| 25.0.3 | 51 31 46 54 48 44 | 49 65 61 65 64 | reproduces |
| 25.0.4.1 | 62 66 36 52 43 | not run | reproduces |
| 25.0.5.1 | 43 46 45 52 41 | not run | reproduces |
| 26.0.2.1 | 0 0 0 0 0 (ISE 100/100) | 0 0 0 0 0 (ISE 100/100) | does not reproduce |

The larger repro (macOS only) also reproduces on GraalVM CE 25.0.2 and Zulu 25.0.3. On GraalVM it also hits 40-byte
copies (14 of 150), which the other builds did not.

## The bean fix

Merged as `4a0d660c5` (`fix/lsm-reclaim-interrupt`):

- `8df5c28f3` — the fix.
- `749a781b8` — review follow-ups.
- `d3702fbc9` and `5d36cf8c9` — the regression test.
- `a19d1c3d4` and `a8216123a` — the benchmark.

Each `UtxoRun` carries reader leases in one atomic word: a reader count plus `RETIRED` and `CLOSED` flags.
`lookup` and `contains` lease each run they probe, and `scanLive` leases every captured run for the whole merge.
`close()` only retires the run. Its arena is closed exactly once, when no reader is inside: at once if the run is
idle, otherwise by the last reader's release. The close can therefore no longer find a reader inside, so neither the
`IllegalStateException` nor the stray interrupt occurs, on any JDK. A reader that finds a run retired retries with
the fresh run list.

- **Tests:**
  - `Regression_lsm_reclaimed_run_leaves_a_reader_interrupted`: red 3 of 3 on the pre-fix tree when it runs first or
    alone in its JVM (37, 17 and 50 interrupted reads), green 30 of 30 with the fix.
  - `UtxoRunLeaseTest`: the lease rules, checked deterministically.
  - `LsmUtxoStoreLeaseTest`: scans and contains racing compaction, a close during a scan, a throwing visitor, and
    reads after close.
- **Cost** (`LsmReadBench`, CPU ns per lookup): a single reader pays nothing measurable (0.95× on Temurin 25.0.3,
  1.01× on GraalVM CE 25.0.2). With six readers it is about 1.24× on both, from contention on the shared per-run
  lease counter.

## Bean on JDK 26 without the fix

The strengthened regression, run on its own in a test JVM of each version. Classes were compiled by the JDK 25
toolchain, and a Gradle init script outside the repo set the test executable. The test JVM's
`java.runtime.version` was logged for every JDK 26 run.

| Tree | Test JVM | Result (3 runs) |
|---|---|---|
| pre-fix `a8216123a` + `5d36cf8c9`'s test | Temurin 25.0.3 | red 3 of 3: 33, 64, 70 interrupted reads |
| pre-fix `a8216123a` + `5d36cf8c9`'s test | Temurin 26.0.2.1 | green 3 of 3 |
| master `4a0d660c5` | Temurin 26.0.2.1 | green 3 of 3; `UtxoRunLeaseTest` + `LsmUtxoStoreLeaseTest` 6 of 6 |

So the pre-fix design — catch the close's `IllegalStateException` and retry with the fresh run list — returns
correct values and leaves no reader interrupted on JDK 26. The leases remain the fix for JDK 22–25, and they make
bean independent of how the JDK delivers the close. Not measured: how often the pre-fix retry path actually fired
on JDK 26.

## Exposure: platform threads that read the LSM UTxO

What a stray interrupt did to each thread before the fix. The first three rows were checked in the source. The read
paths and the other rows come from a read-only audit.

| Thread | Effect of a stray interrupt |
|---|---|
| `chain-select` (`MultiPeerFollower`) | stops silently: its idle wait returns on `InterruptedException` |
| `block-producer` (`ProducerService`) | forging stops silently: `waitForBoundary` returns |
| `multipeer-gate-monitor` (`MultiPeerBranchLedgerGate`) | exits on its `isInterrupted()` check and is never restarted |
| JVM main thread, single-peer follow (`NodeFollower`) | every later reconnect skips its backoff |
| `forge-prebuild` / `forge-prebuild-certifying` | harmless: the executor clears the interrupt between tasks |
| shutdown hook (`ServeStage`) | harmless: `ChainDb.close` clears the interrupt first |

Virtual threads — N2C/LSQ sessions, `peer-*`, `overlay-checkpoint` and the N2N responders — were never affected.
Still open: the silent `return` on `InterruptedException` in `chain-select` and `block-producer` is a weakness of
its own.

## Lessons

- A documented exception is not the whole contract. Check the side effects a JDK mechanism has on the thread it is
  delivered to; here the async-exception path came from `Thread.stop`.
- Do not close a shared resource under its readers and rely on the exception. Defer the close until the last reader
  has left, so correctness does not depend on how the JDK delivers the close.

## References

- JDK-8310644, "Make panama memory segment close use async handshakes":
  <https://bugs.openjdk.org/browse/JDK-8310644>; openjdk/jdk `159465324fc4`.
- JDK-8306324, "StopThread results in thread being marked as interrupted, leading to unexpected
  InterruptedException": <https://bugs.openjdk.org/browse/JDK-8306324>;
  <https://github.com/openjdk/jdk/commit/e801e51311b3>.
- `JavaThread::install_async_exception` in `src/hotspot/share/runtime/javaThread.cpp` at tags `jdk-25-ga` and
  `jdk-26-ga`.
- `Arena` (Java SE 25): <https://docs.oracle.com/en/java/javase/25/docs/api/java.base/java/lang/foreign/Arena.html>.
- On the cost of a shared-arena close (a JVM-wide handshake), not a correctness issue:
  <https://github.com/elastic/elasticsearch/issues/160667>.
