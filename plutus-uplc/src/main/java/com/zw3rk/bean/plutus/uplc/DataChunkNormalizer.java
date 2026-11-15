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
package com.zw3rk.bean.plutus.uplc;

import java.io.ByteArrayOutputStream;

/**
 * P1: rewrites the redundantly chunked byte strings of a {@code Data} encoding once, where a value
 * enters evaluation, so no later operation re-walks them.
 *
 * <p>Upstream decodes a {@code Data} value once into a tree; a byte-string leaf is then its decoded
 * bytes, whatever chunking the encoding used ({@code PlutusCore/Data.hs}, plutus
 * d42f3e6897:258-274: an indefinite byte string of chunks of at most 64 bytes). Every charge on
 * such a leaf counts its decoded length ({@code ExMemoryUsage.hs} :237-257). Bean keeps a value as
 * its encoding, so an indefinite byte string of many empty or short chunks (e.g. 16,000 empty
 * chunks: 16 KB encoded, 0 bytes decoded) made every compare, decode, skip or serialise of the leaf
 * walk all its chunks — work proportional to the encoded length, charged as for an empty string.
 *
 * <p>The rewrite changes only such byte strings: an indefinite byte string whose chunks are all
 * definite and at most 64 bytes long, and that has more chunks than its canonical form (an empty
 * chunk, or a chunk shorter than 64 bytes followed by another), is replaced by the canonical
 * encoding of the same bytes (one definite string up to 64 bytes, else 64-byte chunks). Every other
 * byte — heads, integers, other strings, a chunk longer than 64 bytes, any trailing bytes after the
 * item — is copied unchanged, so validity, the decoded value, every measure and every charge are
 * exactly those of the original. Anything the scan cannot parse is left untouched (the original
 * bytes fail later exactly as before).
 */
final class DataChunkNormalizer {

  private DataChunkNormalizer() {}

  /** The encoding with redundant chunking rewritten, or {@code cbor} itself when it has none. */
  static byte[] normalize(byte[] cbor) {
    if (cbor.length < 3) {
      return cbor;
    }
    int[] found;
    try {
      found = scan(cbor);
    } catch (RuntimeException unparsable) {
      return cbor;
    }
    if (found.length == 1) {
      return cbor; // only the end marker: nothing to rewrite
    }
    // found = [start0, end0, start1, end1, ..., itemEnd]: copy the gaps, rewrite each span.
    ByteArrayOutputStream out = new ByteArrayOutputStream(Math.min(cbor.length, 1 << 16));
    int at = 0;
    for (int i = 0; i + 1 < found.length; i += 2) {
      out.write(cbor, at, found[i] - at);
      int[] p = {found[i] + 1};
      int[] spans = chunks(cbor, p);
      ByteArrayOutputStream payload = new ByteArrayOutputStream();
      for (int j = 0; j < spans.length; j += 2) {
        payload.write(cbor, spans[j], spans[j + 1]);
      }
      out.writeBytes(BuiltinCbor.canonicalBytes(payload.toByteArray()));
      at = found[i + 1];
    }
    out.write(cbor, at, cbor.length - at); // the rest of the item and any trailing bytes, verbatim
    return out.toByteArray();
  }

  /**
   * Walk the first item iteratively (an explicit stack, so a deep value cannot overflow the
   * caller's thread) and return the {@code [start, end)} spans of its rewritable byte strings,
   * followed by the item's end offset. Throws on anything it cannot parse.
   */
  private static int[] scan(byte[] b) {
    long[] remaining = new long[16]; // items left per open container; -1 = until a break
    int depth = 0;
    remaining[0] = 1;
    int[] found = new int[8];
    int n = 0;
    int[] p = {0};
    while (true) {
      // Close every finished container.
      while (depth >= 0
          && (remaining[depth] == 0 || (remaining[depth] < 0 && (b[p[0]] & 0xFF) == 0xFF))) {
        if (remaining[depth] < 0) {
          p[0]++; // the break
        }
        depth--;
      }
      if (depth < 0) {
        break;
      }
      if (remaining[depth] > 0) {
        remaining[depth]--;
      }
      int start = p[0];
      int ib = b[p[0]++] & 0xFF;
      int major = ib >> 5;
      int add = ib & 0x1F;
      long open = 0; // items of a container just opened (-1: indefinite)
      switch (major) {
        case 0, 1 -> p[0] += extra(add);
        case 2 -> {
          if (add != 31) {
            long len = length(b, p[0], add);
            p[0] = Math.addExact(p[0] + extra(add), Math.toIntExact(len));
          } else if (chunks(b, p) != null) {
            if (n + 3 > found.length) {
              found = java.util.Arrays.copyOf(found, found.length * 2);
            }
            found[n++] = start;
            found[n++] = p[0];
          }
        }
        case 4, 5 -> {
          if (add == 31) {
            open = -1;
          } else {
            long len = length(b, p[0], add);
            p[0] += extra(add);
            open = major == 5 ? Math.multiplyExact(len, 2) : len;
          }
        }
        case 6 -> {
          p[0] += extra(add);
          open = 1;
        }
        default -> throw new IllegalArgumentException("not a Data shape");
      }
      if (open != 0) {
        if (++depth > BuiltinCbor.MAX_DATA_DEPTH) {
          throw new IllegalArgumentException("nesting");
        }
        if (depth == remaining.length) {
          remaining = java.util.Arrays.copyOf(remaining, remaining.length * 2);
        }
        remaining[depth] = open;
      }
      if (p[0] > b.length) {
        throw new IllegalArgumentException("truncated");
      }
    }
    found = java.util.Arrays.copyOf(found, n + 1);
    found[n] = p[0];
    return found;
  }

  /**
   * The indefinite byte string whose head was just read: advances past its break and returns its
   * chunk payload spans {@code [offset, length, ...]} when it is rewritable (all chunks definite,
   * each at most 64 bytes, more chunks than the canonical form), else {@code null}.
   */
  private static int[] chunks(byte[] b, int[] p) {
    int count = 0;
    int total = 0;
    boolean redundant = false;
    boolean valid = true;
    boolean prevShort = false;
    int[] spans = new int[16];
    while ((b[p[0]] & 0xFF) != 0xFF) {
      int cb = b[p[0]++] & 0xFF;
      if ((cb >> 5) != 2 || (cb & 0x1F) == 31) {
        throw new IllegalArgumentException("not a byte-string chunk");
      }
      long len = length(b, p[0], cb & 0x1F);
      int body = p[0] + extra(cb & 0x1F);
      int end = Math.addExact(body, Math.toIntExact(len));
      if (end > b.length) {
        throw new IllegalArgumentException("truncated chunk");
      }
      if (len > 64) {
        valid = false;
      }
      if (len == 0 || prevShort) {
        redundant = true;
      }
      prevShort = len < 64;
      if (2 * count + 2 > spans.length) {
        spans = java.util.Arrays.copyOf(spans, spans.length * 2);
      }
      spans[2 * count] = body;
      spans[2 * count + 1] = (int) len;
      count++;
      total = Math.addExact(total, (int) len);
      p[0] = end;
    }
    p[0]++; // the break
    if (count == 1 && total <= 64) {
      redundant = true; // canonical form is a single definite string
    }
    if (count == 0) {
      redundant = true; // canonical form of the empty string is 0x40
    }
    return valid && redundant ? java.util.Arrays.copyOf(spans, 2 * count) : null;
  }

  /** The bytes after a head byte for additional info {@code add} (0 for an immediate value). */
  private static int extra(int add) {
    if (add < 24) {
      return 0;
    }
    return switch (add) {
      case 24 -> 1;
      case 25 -> 2;
      case 26 -> 4;
      case 27 -> 8;
      default -> throw new IllegalArgumentException("not a definite length: " + add);
    };
  }

  /** The length or value encoded by additional info {@code add} at {@code pos}. */
  private static long length(byte[] b, int pos, int add) {
    if (add < 24) {
      return add;
    }
    int n = extra(add);
    if (pos + n > b.length) {
      throw new IllegalArgumentException("truncated head");
    }
    long v = 0;
    for (int i = 0; i < n; i++) {
      v = (v << 8) | (b[pos + i] & 0xFF);
    }
    if (v < 0) {
      throw new IllegalArgumentException("length out of range");
    }
    return v;
  }
}
