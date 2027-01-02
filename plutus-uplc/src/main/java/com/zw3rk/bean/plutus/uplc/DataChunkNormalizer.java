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
 *
 * <p>P1b: likewise a tag-2/3 bignum whose payload is an indefinite byte string of valid chunks but
 * longer than its canonical form (leading zero bytes are free upstream, so {@code c2 5f (58 40
 * 00x64)x230 41 01 ff}, 15 KB, is the integer 1, charged as a small integer) is replaced by the
 * canonical encoding of the same integer ({@link BuiltinCbor#encodeCborInteger}, upstream's {@code
 * encodeInteger}: a plain head inside Word64, else tag 2/3 over the minimal magnitude in 64-byte
 * chunks). The integer is read with bean's own decoder, so every consumer reads the same value.
 *
 * <p><b>Validation MUST run before normalization (L5).</b> The rewrite preserves the value and
 * every verdict only on input the {@code Data} validators already accept. On input they refuse it
 * can produce an encoding they accept: {@code d8 66 82 c2 5f 41 05 ff 80} (a tag-102 constructor
 * whose index is a bignum — refused upstream, {@code Data.hs@d42f3e6897:208-307}, and by bean's
 * validators) normalizes to {@code d8 66 82 05 80}, a valid {@code Constr 5 []}. Normalizing first
 * would turn a refused value into an accepted one. Every caller therefore normalizes bytes that a
 * validator has already accepted: the ledger validates datums, redeemers and the transaction before
 * it builds the script context ({@code PlutusDataGrammar}), and the flat decoder runs {@code
 * PlutusDataValidator.validateFlatConstant} before {@link
 * UplcAst.Const.DataValue#fromOwnedEncoded}. There is no cheap check of that order at the call
 * sites (it would mean validating twice), so it is a contract of the callers. The one unvalidated
 * caller is the textual parser ({@code UplcParser}, conformance and tools; no ledger path), whose
 * constants are not checked as Data at all.
 */
final class DataChunkNormalizer {

  private DataChunkNormalizer() {}

  /** The encoding with redundant chunking rewritten, or {@code cbor} itself when it has none. */
  static byte[] normalize(byte[] cbor) {
    if (cbor.length < 3) {
      return cbor;
    }
    // Every rewritable span in scan() begins with an indefinite byte-string head (0x5F) or a
    // tag-2/3 bignum whose payload begins with 0x5F. If 0x5F does not appear anywhere in cbor,
    // nothing can be rewritten — skip the tree walk and scratch allocations completely.
    boolean hasIndefBs = false;
    for (int i = 0, len = cbor.length; i < len; i++) {
      if (cbor[i] == (byte) 0x5F) {
        hasIndefBs = true;
        break;
      }
    }
    if (!hasIndefBs) {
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
      if ((cbor[found[i]] & 0xFF) >> 5 == 6) {
        // P1b: a tag-2/3 bignum, rewritten to the canonical encoding of the same integer.
        out.writeBytes(canonicalBignum(cbor, found[i], found[i + 1]));
      } else {
        int[] p = {found[i] + 1};
        int[] spans = chunks(cbor, p);
        ByteArrayOutputStream payload = new ByteArrayOutputStream();
        for (int j = 0; j < spans.length; j += 2) {
          payload.write(cbor, spans[j], spans[j + 1]);
        }
        out.writeBytes(BuiltinCbor.canonicalBytes(payload.toByteArray()));
      }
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
          long tag = length(b, p[0], add);
          p[0] += extra(add);
          open = 1;
          // P1b: a tag-2/3 bignum whose payload is an indefinite byte string of valid chunks
          // (each definite, at most 64 bytes) may carry any number of leading zero bytes; when
          // its canonical encoding is shorter, record it for rewriting. A payload that is not of
          // that shape is walked as usual and left untouched.
          if ((tag == 2 || tag == 3) && (b[p[0]] & 0xFF) == 0x5f) {
            int end = boundedChunksEnd(b, p[0] + 1);
            if (end > 0) {
              if (canonicalBignum(b, start, end).length < end - start) {
                if (n + 3 > found.length) {
                  found = java.util.Arrays.copyOf(found, found.length * 2);
                }
                found[n++] = start;
                found[n++] = end;
              }
              p[0] = end;
              open = 0;
            }
          }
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
   * The end offset of the indefinite byte string whose chunks start at {@code pos} when every chunk
   * is a definite byte string of at most 64 bytes (upstream's {@code decodeBoundedBytesIndef},
   * {@code Data.hs@d42f3e6897:258-266}), else {@code -1}.
   */
  private static int boundedChunksEnd(byte[] b, int pos) {
    while ((b[pos] & 0xFF) != 0xFF) {
      int cb = b[pos++] & 0xFF;
      if ((cb >> 5) != 2 || (cb & 0x1F) == 31) {
        return -1;
      }
      long len = length(b, pos, cb & 0x1F);
      if (len > 64) {
        return -1;
      }
      pos = Math.addExact(pos + extra(cb & 0x1F), (int) len);
      if (pos > b.length) {
        throw new IllegalArgumentException("truncated chunk");
      }
    }
    return pos + 1;
  }

  /**
   * The canonical (upstream {@code encodeData}) encoding of the bignum item spanning {@code [start,
   * end)}, decoded with bean's own integer decoder: the same integer every consumer reads.
   */
  private static byte[] canonicalBignum(byte[] b, int start, int end) {
    return BuiltinCbor.encodeCborInteger(
        BuiltinCbor.decodeCborInteger(java.util.Arrays.copyOfRange(b, start, end)));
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
