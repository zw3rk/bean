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
package com.zw3rk.bean.node.localclient;

/**
 * Default-off phase timers for the tag-8 ({@code DebugEpochState}) serve paths.
 *
 * <p>R4/B2 instrumentation: the mainnet tag-8 reply is GB-scale, so its B3 measurement needs a
 * phase breakdown (gather vs UTxO scan vs finish/emit) plus the entry count and section bytes.
 * The timers are off unless {@code -Dcardano.bean.n2c.tag8timings=true} is set: when off, a
 * serve takes one extra object allocation and no time calls, and nothing is logged. When on, the
 * measurement is kept (see {@link #lastMeasurement}) and one line is logged per serve.
 */
public final class DebugEpochStateTimings {

  /** The system property that enables the tag-8 phase timers (default off). */
  static final String PROPERTY = "cardano.bean.n2c.tag8timings";

  /**
   * One serve's phase breakdown. {@code scanNanos} covers the UTxO scan (spool on the streamed
   * path; scan-plus-section on the materialised path); {@code finishNanos} covers everything
   * after the scan (section assembly on the materialised path; prefix/suffix assembly plus the
   * egress emit on the streamed path). {@code entries} is -1 when the path does not count them
   * (the materialised path). {@code bytes} is the section bytes the cap guards.
   */
  public record Measurement(
      String path,
      long gatherNanos,
      long scanNanos,
      long finishNanos,
      long entries,
      long bytes) {}

  private static volatile Measurement lastMeasurement;

  private DebugEpochStateTimings() {}

  /** Whether the timers are enabled (read live, so tests can flip the property). */
  static boolean enabled() {
    return Boolean.getBoolean(PROPERTY);
  }

  /** The last recorded measurement, or null when no enabled serve has finished yet. */
  static Measurement lastMeasurement() {
    return lastMeasurement;
  }

  /** A serve in progress. Cheap when disabled (no time calls, no log); records on finish. */
  public static final class Sample {
    private final String path;
    private final boolean on;
    private final long t0 = System.nanoTime();
    private long tGather = t0;
    private long tScan = t0;

    private Sample(String path, boolean on) {
      this.path = path;
      this.on = on;
    }

    /** Mark the end of the gather phase (inputs bound from held state). */
    public void gathered() {
      if (on) {
        tGather = System.nanoTime();
      }
    }

    /** Mark the end of the UTxO scan phase, with the entries the scan visited. */
    public void scanned(long entries) {
      if (on) {
        tScan = System.nanoTime();
        pendingEntries = entries;
      }
    }

    private long pendingEntries = -1;

    /**
     * Record the measurement and log one line. Call once per serve, with the section bytes the
     * cap guards.
     */
    public void finish(long bytes) {
      if (!on) {
        return;
      }
      long now = System.nanoTime();
      Measurement m =
          new Measurement(path, tGather - t0, tScan - tGather, now - tScan, pendingEntries, bytes);
      lastMeasurement = m;
      System.getLogger(DebugEpochStateTimings.class.getName())
          .log(
              System.Logger.Level.INFO,
              "tag8 timings path="
                  + m.path()
                  + " gatherMs="
                  + m.gatherNanos() / 1_000_000
                  + " scanMs="
                  + m.scanNanos() / 1_000_000
                  + " finishMs="
                  + m.finishNanos() / 1_000_000
                  + " entries="
                  + m.entries()
                  + " bytes="
                  + m.bytes());
    }
  }

  /** Start a sample for one serve on {@code path} ({@code "serve"} or {@code "serveStreamed"}). */
  public static Sample start(String path) {
    return new Sample(path, enabled());
  }
}
