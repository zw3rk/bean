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
package com.zw3rk.bean.cbor;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.HexFormat;

/**
 * Render CBOR bytes as a best-effort <a
 * href="https://www.rfc-editor.org/rfc/rfc8949#section-8">CBOR diagnostic notation</a> string (e.g.
 * {@code [6, [[0, h'ab']]]}) — for making a structured ledger/protocol error legible instead of a
 * meaningless {@code [B@…} array {@code toString}.
 */
public final class CborDiagnostic {

  private CborDiagnostic() {}

  private static final HexFormat HEX = HexFormat.of();

  /** The CBOR diagnostic-notation string for {@code cbor}. */
  public static String toDiagnostic(byte[] cbor) {
    return render(new CborReader(MemorySegment.ofArray(cbor)), 0);
  }

  private static String render(CborReader r, int depth) {
    if (depth > 16) {
      r.readRawItem();
      return "…";
    }
    switch (r.peekMajorType()) {
      case 0 -> {
        return Long.toString(r.readUInt());
      }
      case 2 -> {
        return "h'" + HEX.formatHex(CborSegments.bytes(r.readByteString())) + "'";
      }
      case 3 -> {
        return '"' + escape(r.readTextString()) + '"';
      }
      case 4 -> {
        long n = r.readArrayHeader();
        StringBuilder sb = new StringBuilder("[");
        boolean indef = n < 0;
        for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
          if (i > 0) sb.append(", ");
          sb.append(render(r, depth + 1));
        }
        return sb.append(']').toString();
      }
      case 5 -> {
        long n = r.readMapHeader();
        StringBuilder sb = new StringBuilder("{");
        boolean indef = n < 0;
        for (long i = 0; indef ? !r.tryReadBreak() : i < n; i++) {
          if (i > 0) sb.append(", ");
          sb.append(render(r, depth + 1)).append(": ").append(render(r, depth + 1));
        }
        return sb.append('}').toString();
      }
      case 6 -> {
        long tag = r.readTag();
        return Long.toUnsignedString(tag) + "(" + render(r, depth + 1) + ")";
      }
      default -> {
        // negative ints, bool/null/simple, floats — show the raw bytes
        return "0x" + HEX.formatHex(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
      }
    }
  }

  /**
   * Escape a decoded text string for the wrapped diagnostic rendering. An on-chain string is
   * attacker-controlled, so a raw {@code "}, {@code \} or control character would let it forge
   * structure (extra quotes, fake fields) or inject newlines/terminal escapes into a
   * diagnostic/error log (log spoofing). We escape {@code "} → {@code \"}, {@code \} → {@code \\},
   * and every C0 control (&lt; 0x20) → {@code \\uXXXX}. Printable multi-byte Unicode passes through
   * unchanged. Diagnostic-only: this text never feeds the wire or a hash.
   */
  private static String escape(String s) {
    StringBuilder sb = new StringBuilder(s.length() + 8);
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> sb.append("\\\"");
        case '\\' -> sb.append("\\\\");
        default -> {
          if (c < 0x20) {
            sb.append(String.format("\\u%04x", (int) c));
          } else {
            sb.append(c);
          }
        }
      }
    }
    return sb.toString();
  }
}
