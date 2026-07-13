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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression for PERF-14: the {@link NodeFollower} follow loop must not write its per-adopted-block
 * {@code System.out.printf} <b>synchronously on the follow thread</b> — the write is routed through
 * an async drain (the same off-thread mechanism the forge path adopted in #141/#165/#178), so the
 * follow thread carries only the ChainDB append + apply, never the format + auto-flushed I/O per
 * block.
 *
 * <p>{@link NodeFollower#emitFollowedBlockLog} and {@link NodeFollower#emitReorgAdoptedLog} submit
 * the line to a {@link ForgeTelemetrySink}; the primitives are captured on the follow thread and
 * only the I/O runs in the submitted task. This pins: (a) with a recording sink that never runs the
 * task, nothing lands on {@code System.out} during the call (the write is off the follow path); and
 * (b) running the deferred task lands the exact same line. {@link ForgeTelemetrySink#DIRECT}
 * preserves the inline behaviour for un-wired / test callers.
 *
 * <p>RED against an inline {@code System.out.printf} per block (the line lands during the call);
 * GREEN once the write is routed through the sink.
 */
final class Regression_perf14_follow_log_off_thread {

  /** A {@link ForgeTelemetrySink} that captures submitted tasks WITHOUT running them. */
  private static final class RecordingSink implements ForgeTelemetrySink {
    final List<Runnable> tasks = Collections.synchronizedList(new ArrayList<>());

    @Override
    public void submit(Runnable task) {
      tasks.add(task); // deferred: never executed inline on the (follow) thread
    }
  }

  /** Run {@code body} with {@code System.out} captured, restoring it afterwards. */
  private static String captureOut(Runnable body) {
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    PrintStream saved = System.out;
    try {
      System.setOut(new PrintStream(buf, true, StandardCharsets.UTF_8));
      body.run();
    } finally {
      System.setOut(saved);
    }
    return buf.toString(StandardCharsets.UTF_8);
  }

  @Test
  void followedBlockLog_isDeferred_nothingWrittenDuringTheCall() {
    RecordingSink sink = new RecordingSink();
    String outDuringCall =
        captureOut(() -> NodeFollower.emitFollowedBlockLog(sink, 12345L, 67890L, 4096));

    // The synchronized System.out.printf did NOT run inline on the follow thread — the whole point.
    assertEquals("", outDuringCall, "the follow log must not be written inline on the follow thread");
    assertEquals(1, sink.tasks.size(), "exactly one deferred telemetry task submitted");

    // Running the deferred task NOW lands the same line (deferred, not dropped).
    String deferred = captureOut(() -> sink.tasks.get(0).run());
    assertTrue(deferred.contains("followed block 12345"), "the deferred task writes the block no");
    assertTrue(deferred.contains("slot 67890"), "the deferred line carries the slot");
    assertTrue(deferred.contains("4096 bytes"), "the deferred line carries the block size");
  }

  @Test
  void reorgAdoptedLog_isDeferred_nothingWrittenDuringTheCall() {
    RecordingSink sink = new RecordingSink();
    String outDuringCall = captureOut(() -> NodeFollower.emitReorgAdoptedLog(sink, 777L, 888L));

    assertEquals("", outDuringCall, "the #170 reorg-adopt line must not be written inline either");
    assertEquals(1, sink.tasks.size(), "exactly one deferred telemetry task submitted");

    String deferred = captureOut(() -> sink.tasks.get(0).run());
    assertTrue(deferred.contains("reorg"), "the deferred task writes the reorg-adopt line");
    assertTrue(deferred.contains("777"), "the deferred line carries the block no");
    assertTrue(deferred.contains("888"), "the deferred line carries the slot");
  }

  @Test
  void directSink_preservesTheInlineWrite_forUnwiredPaths() {
    // The un-wired default (tests / sole-follower) keeps the exact inline behaviour: DIRECT runs the
    // task on the calling thread, so the line lands immediately.
    String out =
        captureOut(
            () -> NodeFollower.emitFollowedBlockLog(ForgeTelemetrySink.DIRECT, 5L, 9L, 100));
    assertTrue(out.contains("followed block 5"), "DIRECT writes inline (un-wired default)");
    assertTrue(out.contains("slot 9"), "DIRECT inline line carries the slot");
  }
}
