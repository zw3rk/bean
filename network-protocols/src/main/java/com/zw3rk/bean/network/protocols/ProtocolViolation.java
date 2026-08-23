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

import java.time.Instant;
import java.util.Objects;

/**
 * A single peer protocol violation / adversarial action, attributed to its source so it can be
 * logged, counted, and acted on (the peer de-peered). Immutable value type.
 *
 * @param peer the peer's identity — a connection label such as {@code "in /1.2.3.4:3001"} for an
 *     N2N socket, or the issuing pool's vkey-hash hex for a header-crypto failure. Free-form so the
 *     most specific identifier each call site holds is preserved.
 * @param type the violation class (the stable bucket for per-type metrics)
 * @param detail a human-readable specifics string (the exception message, the offending field, …)
 * @param at when the violation was observed
 */
public record ProtocolViolation(String peer, ProtocolViolationType type, String detail, Instant at) {

  /** Validates non-null fields; the timestamp is taken as given (use the 3-arg form to stamp now). */
  public ProtocolViolation {
    Objects.requireNonNull(peer, "peer");
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(detail, "detail");
    Objects.requireNonNull(at, "at");
  }

  /** As above, stamping {@code at} with the current instant — the usual call-site form. */
  public ProtocolViolation(String peer, ProtocolViolationType type, String detail) {
    this(peer, type, detail, Instant.now());
  }

  /**
   * The canonical, greppable one-line rendering shared across the whole protocol surface:
   *
   * <pre>[violation] peer=&lt;id&gt; type=&lt;TYPE&gt; detail=&lt;…&gt;</pre>
   */
  public String logLine() {
    return "[violation] peer=" + sanitize(peer) + " type=" + type + " detail=" + sanitize(detail);
  }

  /**
   * L-16: {@code peer} and {@code detail} are peer-controlled and land in a one-line log record, so
   * a crafted value containing CR/LF (or other control characters) could forge additional log lines
   * — a classic log-injection. Collapse every ISO control character to a single space so the
   * rendering stays exactly one line and cannot spoof a second [violation] entry. {@code null} is
   * rendered as the literal "null" (matching prior concatenation).
   */
  private static String sanitize(String s) {
    if (s == null) {
      return "null";
    }
    StringBuilder b = new StringBuilder(s.length());
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      b.append(Character.isISOControl(c) ? ' ' : c);
    }
    return b.toString();
  }
}
