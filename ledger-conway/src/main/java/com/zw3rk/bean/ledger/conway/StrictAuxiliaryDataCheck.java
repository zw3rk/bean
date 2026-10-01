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
package com.zw3rk.bean.ledger.conway;

import static com.zw3rk.bean.cbor.CborSegments.bytes;
import static com.zw3rk.bean.ledger.conway.ConwayCbor.forEachMapEntry;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import com.zw3rk.bean.crypto.Blake2b;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.Set;

/** ADR-09 strict Conway auxiliary-data grammar and hash binding. */
public final class StrictAuxiliaryDataCheck {

  public static final String ID = "ADR09-auxiliary-data";

  private StrictAuxiliaryDataCheck() {}

  public static void inspect(byte[] body, byte[] auxiliaryData) {
    byte[] declared = declaredHash(body);
    if (auxiliaryData == null) {
      if (declared != null) {
        throw new CborException("auxiliary_data_hash is present but auxiliary data is absent");
      }
      return;
    }
    if (declared == null) {
      throw new CborException("auxiliary data is present but auxiliary_data_hash is absent");
    }
    inspectShape(auxiliaryData);
    if (!Arrays.equals(declared, Blake2b.hash256(auxiliaryData))) {
      throw new CborException("auxiliary_data_hash mismatch");
    }
  }

  private static byte[] declaredHash(byte[] body) {
    CborReader r =
        new CborReader(
            MemorySegment.ofArray(TxPartGrammar.normalize(body, TxPartGrammar.Part.BODY)));
    byte[][] declared = {null};
    forEachMapEntry(
        r,
        key -> {
          if (key == 7) {
            byte[] hash = bytes(r.readByteString());
            if (hash.length != 32) {
              throw new CborException("auxiliary_data_hash must be 32 bytes");
            }
            declared[0] = hash;
          } else {
            r.skipValue();
          }
        });
    return declared[0];
  }

  private static void inspectShape(byte[] auxiliaryData) {
    StrictCborReader strict =
        new StrictCborReader(
            MemorySegment.ofArray(
                TxPartGrammar.normalize(auxiliaryData, TxPartGrammar.Part.AUXILIARY_DATA)));
    switch (strict.peekMajorType()) {
      case 5 -> inspectMetadata(strict.reader());
      case 4 -> inspectLegacyArray(strict.reader());
      case 6 -> inspectTaggedMap(strict);
      default -> throw new CborException("unsupported auxiliary-data shape");
    }
    strict.requireFullyConsumed();
  }

  private static void inspectLegacyArray(CborReader r) {
    long n = r.readArrayHeader();
    if (n >= 0 && n != 2) {
      throw new CborException("legacy auxiliary-data array must contain exactly 2 fields");
    }
    inspectMetadata(r);
    inspectNativeScripts(r);
    if (n < 0 && !r.tryReadBreak()) {
      throw new CborException("indefinite auxiliary-data array contains trailing fields");
    }
  }

  private static void inspectTaggedMap(StrictCborReader strict) {
    long tag = strict.readTag();
    if (tag != 259) {
      throw new CborException("auxiliary-data map must use tag 259, found " + tag);
    }
    strict
        .intKeyedMap()
        .field(0, s -> inspectMetadata(s.reader()))
        .field(1, s -> inspectNativeScripts(s.reader()))
        .field(2, s -> inspectPlutusScripts(s.reader()))
        .field(3, s -> inspectPlutusScripts(s.reader()))
        .field(4, s -> inspectPlutusScripts(s.reader()))
        .decode();
  }

  private static void inspectMetadata(CborReader r) {
    Set<Long> labels = new HashSet<>();
    long n = r.readMapHeader();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      long label = r.readUInt();
      if (!labels.add(label)) {
        throw new CborException(
            "duplicate auxiliary metadata label " + Long.toUnsignedString(label));
      }
      inspectMetadatum(r);
    }
  }

  private static void inspectMetadatum(CborReader r) {
    Deque<long[]> stack = new ArrayDeque<>();
    stack.push(new long[] {1, 0});
    while (!stack.isEmpty()) {
      long[] top = stack.peek();
      if (top[0] == 0) {
        stack.pop();
        continue;
      }
      boolean map = top[1] == 1;
      if (top[0] < 0) {
        if (r.tryReadBreak()) {
          stack.pop();
          continue;
        }
      } else {
        top[0]--;
      }
      if (map) {
        stack.push(new long[] {1, 0});
      }
      switch (r.peekMajorType()) {
        case 0, 1 -> r.readBigInteger();
        case 2 -> requireMetadatumSize(r.readByteString().byteSize(), "byte string");
        case 3 -> inspectText(bytes(r.readRawItem()));
        case 4 -> stack.push(new long[] {r.readArrayHeader(), 0});
        case 5 -> stack.push(new long[] {r.readMapHeader(), 1});
        default -> throw new CborException("unsupported token in transaction metadatum");
      }
    }
  }

  private static void requireMetadatumSize(long size, String kind) {
    if (size > 64) {
      throw new CborException("metadatum " + kind + " exceeds 64 bytes");
    }
  }

  private static void inspectText(byte[] encoded) {
    if ((encoded[0] & 0xff) == 0x7f) {
      int offset = 1;
      long size = 0;
      while (offset < encoded.length && (encoded[offset] & 0xff) != 0xff) {
        int[] chunk = textChunk(encoded, offset);
        size += chunk[1] - chunk[0];
        validateUtf8(encoded, chunk[0], chunk[1]);
        offset = chunk[1];
      }
      if (offset != encoded.length - 1) {
        throw new CborException("malformed indefinite transaction-metadatum text");
      }
      requireMetadatumSize(size, "text string");
      return;
    }
    int[] chunk = textChunk(encoded, 0);
    if (chunk[1] != encoded.length) {
      throw new CborException("trailing bytes in transaction-metadatum text");
    }
    validateUtf8(encoded, chunk[0], chunk[1]);
    requireMetadatumSize(chunk[1] - chunk[0], "text string");
  }

  private static int[] textChunk(byte[] encoded, int offset) {
    int initial = encoded[offset] & 0xff;
    if ((initial >>> 5) != 3 || (initial & 0x1f) == 31) {
      throw new CborException("invalid transaction-metadatum text chunk");
    }
    int additional = initial & 0x1f;
    int argumentBytes = additional < 24 ? 0 : 1 << (additional - 24);
    if (additional > 27 || offset + 1 + argumentBytes > encoded.length) {
      throw new CborException("invalid transaction-metadatum text length");
    }
    long length = additional < 24 ? additional : 0;
    for (int i = 0; i < argumentBytes; i++) {
      length = (length << 8) | (encoded[offset + 1 + i] & 0xffL);
    }
    int payload = offset + 1 + argumentBytes;
    if (length < 0 || length > encoded.length - payload) {
      throw new CborException("transaction-metadatum text length exceeds its input");
    }
    return new int[] {payload, payload + (int) length};
  }

  private static void validateUtf8(byte[] encoded, int start, int end) {
    try {
      StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(encoded, start, end - start));
    } catch (CharacterCodingException invalid) {
      throw new CborException("transaction-metadatum text is not valid UTF-8", invalid);
    }
  }

  private static void inspectNativeScripts(CborReader r) {
    inspectArray(
        r,
        () -> {
          byte[] raw = bytes(r.readRawItem());
          StrictCborReader script = new StrictCborReader(MemorySegment.ofArray(raw));
          NativeScript.decode(script.reader());
          script.requireFullyConsumed();
        });
  }

  private static void inspectPlutusScripts(CborReader r) {
    inspectArray(r, r::readByteString);
  }

  private static void inspectArray(CborReader r, Runnable inspectItem) {
    long n = r.readArrayHeader();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      inspectItem.run();
    }
  }
}
