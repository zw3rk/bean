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
package com.zw3rk.bean.consensus;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The operator posture of the header VRF-key binding (#202 / K-VRFBIND), set with {@code
 * -Dcardano.bean.peer.vrfKeyBinding=enforce|monitor|off} and resolved once where the node is
 * composed ({@link #parse}). One instance carries the mode and the process's monitor mismatch
 * counter, and is handed to every validator; there is no global.
 *
 * <ul>
 *   <li>{@link Mode#ENFORCE} (default) — a header whose VRF key does not hash to the registered one
 *       is refused before the proof check (upstream {@code VRFKeyWrongVRFKey}).
 *   <li>{@link Mode#MONITOR} — the same comparison runs; a mismatch writes a {@code [hdr-diag]}
 *       line marked monitor-only, raises {@link #monitorMismatches()}, and validation continues
 *       with the proof still verified against the key in the header.
 *   <li>{@link Mode#OFF} — the comparison does not run.
 * </ul>
 *
 * The switch exists because the check depends on bean's own pool distribution: a registered hash
 * that is stale, or takes effect at the wrong epoch after a pool re-registers a new VRF key, would
 * make bean refuse a canonical header.
 */
public final class VrfKeyBinding {

  /** The system property that selects the mode. */
  public static final String PROPERTY = "cardano.bean.peer.vrfKeyBinding";

  public enum Mode {
    ENFORCE,
    MONITOR,
    OFF
  }

  /** Monitor lines printed per window; the counter is never limited, only the printing. */
  private static final int MAX_LINES_PER_WINDOW = 60;

  private static final long WINDOW_MILLIS = 60_000;

  private final Mode mode;
  private final AtomicLong monitorMismatches = new AtomicLong();
  private final AtomicLong windowStartMillis = new AtomicLong();
  private final AtomicLong printedThisWindow = new AtomicLong();

  public VrfKeyBinding(Mode mode) {
    this.mode = java.util.Objects.requireNonNull(mode, "mode");
  }

  /**
   * Resolve the property value: {@code null} or blank is the default ({@link Mode#ENFORCE}); any
   * value other than {@code enforce}, {@code monitor} or {@code off} (case-insensitive) throws, so
   * a typo fails the boot instead of silently running a different posture.
   *
   * @throws IllegalArgumentException for an unrecognised value
   */
  public static VrfKeyBinding parse(String raw) {
    if (raw == null || raw.isBlank()) {
      return new VrfKeyBinding(Mode.ENFORCE);
    }
    return switch (raw.trim().toLowerCase(Locale.ROOT)) {
      case "enforce" -> new VrfKeyBinding(Mode.ENFORCE);
      case "monitor" -> new VrfKeyBinding(Mode.MONITOR);
      case "off" -> new VrfKeyBinding(Mode.OFF);
      default ->
          throw new IllegalArgumentException(
              "-D"
                  + PROPERTY
                  + "="
                  + raw
                  + " is not one of enforce|monitor|off; refusing to boot rather than run an"
                  + " unintended header VRF-key binding posture");
    };
  }

  public Mode mode() {
    return mode;
  }

  /** Mismatches seen in {@link Mode#MONITOR} (cumulative; exported on /metrics). */
  public long monitorMismatches() {
    return monitorMismatches.get();
  }

  /** Count one monitor-mode mismatch; true when its line may be printed now (rate budget). */
  boolean recordMonitorMismatch() {
    monitorMismatches.incrementAndGet();
    long now = System.currentTimeMillis();
    long start = windowStartMillis.get();
    if (now - start >= WINDOW_MILLIS && windowStartMillis.compareAndSet(start, now)) {
      printedThisWindow.set(0);
    }
    return printedThisWindow.incrementAndGet() <= MAX_LINES_PER_WINDOW;
  }
}
