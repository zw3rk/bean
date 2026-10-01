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
import static com.zw3rk.bean.cbor.StrictCborReader.forEachItem;
import static com.zw3rk.bean.ledger.conway.ConwayCbor.forEachMapEntry;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import java.lang.foreign.MemorySegment;
import java.util.zip.CRC32;

/** ADR-09 strict Conway TxOut field and address validation, behind {@link StrictWireValidation}. */
public final class StrictTxOutWireCheck {

  public static final String ID = "ADR09-txout-address-value";

  private StrictTxOutWireCheck() {}

  public static void inspect(byte[] body) {
    CborReader r =
        new CborReader(
            MemorySegment.ofArray(TxPartGrammar.normalize(body, TxPartGrammar.Part.BODY)));
    forEachMapEntry(
        r,
        key -> {
          switch (key) {
            case 1 -> forEachItem(r, () -> inspectOutput(r));
            case 16 -> inspectOutput(r);
            default -> r.skipValue();
          }
        });
  }

  private static void inspectOutput(CborReader r) {
    if (r.peekMajorType() == 5) {
      new StrictCborReader(r)
          .intKeyedMap()
          .required(0, s -> inspectAddress(s.readByteStringBytes()))
          .required(1, StrictCborReader::skipValue)
          .field(2, StrictCborReader::skipValue)
          .field(3, StrictCborReader::skipValue)
          .decode();
      return;
    }

    long n = r.readArrayHeader();
    if (n >= 0 && n != 2 && n != 3) {
      throw new CborException("legacy TxOut must contain 2 or 3 fields, found " + n);
    }
    inspectAddress(bytes(r.readByteString()));
    r.skipValue();
    if (n == 3 || (n < 0 && !r.tryReadBreak())) {
      r.skipValue();
      if (n < 0 && !r.tryReadBreak()) {
        throw new CborException("indefinite legacy TxOut contains more than 3 fields");
      }
    }
  }

  static void inspectAddress(byte[] address) {
    if (address.length == 0) {
      throw new CborException("TxOut address is empty");
    }
    int header = address[0] & 0xff;
    if (header == 0x82) {
      inspectBootstrapAddress(address);
      return;
    }
    if ((header & 0x8e) != 0) {
      throw new CborException("invalid Shelley address header 0x" + Integer.toHexString(header));
    }
    switch (header >>> 4) {
      case 0, 1, 2, 3 -> requireLength(address, 57, "base");
      case 4, 5 -> inspectPointerAddress(address);
      case 6, 7 -> requireLength(address, 29, "enterprise");
      default -> throw new CborException("unsupported TxOut address header");
    }
  }

  private static void requireLength(byte[] address, int expected, String kind) {
    if (address.length != expected) {
      throw new CborException(
          kind + " Shelley address must be " + expected + " bytes, found " + address.length);
    }
  }

  private static void inspectPointerAddress(byte[] address) {
    if (address.length < 32) {
      throw new CborException("pointer Shelley address is too short: " + address.length);
    }
    int offset = 29;
    offset = readVariable(address, offset, 5, 0xf0, "slot");
    offset = readVariable(address, offset, 3, 0xfc, "transaction index");
    offset = readVariable(address, offset, 3, 0xfc, "certificate index");
    if (offset != address.length) {
      throw new CborException("trailing bytes in pointer Shelley address");
    }
  }

  private static int readVariable(
      byte[] address, int offset, int maximumBytes, int firstByteMask, String field) {
    int first = offset;
    for (int count = 1; count <= maximumBytes; count++) {
      if (offset >= address.length) {
        throw new CborException("truncated pointer " + field);
      }
      int b = address[offset++] & 0xff;
      if ((b & 0x80) == 0) {
        if (count == maximumBytes && ((address[first] & 0xff) & firstByteMask) != 0x80) {
          throw new CborException("pointer " + field + " exceeds its wire domain");
        }
        return offset;
      }
    }
    throw new CborException("pointer " + field + " uses too many bytes");
  }

  private static void inspectBootstrapAddress(byte[] address) {
    StrictCborReader outer = new StrictCborReader(MemorySegment.ofArray(address));
    outer.readArrayHeaderExact(2);
    byte[] protectedBody = bytes(outer.readCborInCbor());
    long expectedCrc = outer.readUInt();
    if (Long.compareUnsigned(expectedCrc, 0xffff_ffffL) > 0) {
      throw new CborException("bootstrap address CRC exceeds uint32");
    }
    outer.requireFullyConsumed();

    CRC32 crc = new CRC32();
    crc.update(protectedBody);
    if (crc.getValue() != expectedCrc) {
      throw new CborException("bootstrap address CRC mismatch");
    }

    StrictCborReader inner = new StrictCborReader(MemorySegment.ofArray(protectedBody));
    inner.readArrayHeaderExact(3);
    if (inner.readByteString().byteSize() != 28) {
      throw new CborException("bootstrap address root must be 28 bytes");
    }
    inspectBootstrapAttributes(inner.reader());
    long type = inner.readUInt();
    if (type != 0 && type != 2) {
      throw new CborException("unknown bootstrap address type " + Long.toUnsignedString(type));
    }
    inner.requireFullyConsumed();
  }

  private static void inspectBootstrapAttributes(CborReader r) {
    long n = r.readMapHeader();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      if (Long.compareUnsigned(key, 0xffL) > 0) {
        throw new CborException("bootstrap address attribute key exceeds uint8");
      }
      r.readByteString();
    }
  }
}
