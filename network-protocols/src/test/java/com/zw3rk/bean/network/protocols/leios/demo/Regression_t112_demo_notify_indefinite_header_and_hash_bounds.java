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
package com.zw3rk.bean.network.protocols.leios.demo;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * T112 (S7-R7-C2): {@code readAnnouncedEb} must accept an indefinite 12-field {@code header_body}
 * (which W41 rules accept) instead of classifying every indefinite body as pre-Leios, and must
 * validate the extracted {@code ebHash} length (32 bytes) and {@code ebSize} Word32 range on both
 * the definite and indefinite paths.
 */
final class Regression_t112_demo_notify_indefinite_header_and_hash_bounds {

  private static byte[] hash(int seed) {
    byte[] b = new byte[32];
    Arrays.fill(b, (byte) seed);
    return b;
  }

  /** Encode the announcement item: nil, or {@code [ebHash, ebSize]}. */
  private static byte[] announcementItem(byte[] ebHash, Long ebSize) {
    CborWriter w = new CborWriter();
    if (ebHash == null) {
      w.writeNull();
    } else {
      w.writeArrayHeader(2).writeBytes(ebHash).writeUInt(ebSize);
    }
    return w.toByteArray();
  }

  /**
   * A {@code header_body}: the 10 Praos placeholder fields, then (for the 12-field Leios shape)
   * {@code leios_certified} and the announcement item — definite or indefinite.
   */
  private static byte[] headerBody(boolean indefinite, byte[] announcement) {
    CborWriter w = new CborWriter();
    if (indefinite) {
      w.beginIndefiniteArray();
    } else {
      w.writeArrayHeader(announcement == null ? 10 : 12);
    }
    for (int i = 0; i < 10; i++) {
      w.writeUInt(i);
    }
    if (announcement != null) {
      w.writeBool(true); // leios_certified
      w.writeEncoded(announcement);
    }
    if (indefinite) {
      w.writeBreak();
    }
    return w.toByteArray();
  }

  /** The era-tagged {@code [eraIdx, #6.24(header)]} bytes {@code readAnnouncedEb} consumes. */
  private static byte[] ns8Header(byte[] headerBody) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeEncoded(headerBody)
            .writeBytes(new byte[0])
            .toByteArray();
    return new CborWriter().writeArrayHeader(2).writeUInt(8).writeCborInCbor(header).toByteArray();
  }

  private static DemoLeiosNotify.Announcement read(byte[] ns8) {
    try {
      Method m = DemoLeiosNotify.class.getDeclaredMethod("readAnnouncedEb", byte[].class);
      m.setAccessible(true);
      return (DemoLeiosNotify.Announcement) m.invoke(null, (Object) ns8);
    } catch (InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException re) {
        throw re;
      }
      if (cause instanceof Error er) {
        throw er;
      }
      throw new RuntimeException(cause);
    } catch (ReflectiveOperationException e) {
      throw new RuntimeException(e);
    }
  }

  @Test
  void indefiniteTwelveFieldAnnouncesEb() {
    DemoLeiosNotify.Announcement a =
        read(ns8Header(headerBody(true, announcementItem(hash(7), 9999L))));
    assertTrue(a.isPresent());
    assertArrayEquals(hash(7), a.ebHash());
    assertEquals(9999L, a.ebSize());
  }

  @Test
  void indefiniteTenFieldPreLeiosIsNone() {
    assertFalse(read(ns8Header(headerBody(true, null))).isPresent());
  }

  @Test
  void indefiniteNilAnnouncementIsNone() {
    assertFalse(read(ns8Header(headerBody(true, announcementItem(null, null)))).isPresent());
  }

  @Test
  void definiteTenFieldPreLeiosIsNone() {
    assertFalse(read(ns8Header(headerBody(false, null))).isPresent());
  }

  @Test
  void definiteTwelveFieldAnnouncesEb() {
    DemoLeiosNotify.Announcement a =
        read(ns8Header(headerBody(false, announcementItem(hash(3), 42L))));
    assertTrue(a.isPresent());
    assertArrayEquals(hash(3), a.ebHash());
    assertEquals(42L, a.ebSize());
  }

  @Test
  void shortHashIsRejectedOnBothPaths() {
    byte[] shortHash = new byte[31];
    assertThrows(
        IllegalArgumentException.class,
        () -> read(ns8Header(headerBody(false, announcementItem(shortHash, 1L)))));
    assertThrows(
        IllegalArgumentException.class,
        () -> read(ns8Header(headerBody(true, announcementItem(shortHash, 1L)))));
  }

  @Test
  void oversizedEbSizeIsRejectedOnBothPaths() {
    long tooBig = 0x1_0000_0000L; // one past the Word32 range
    assertThrows(
        IllegalStateException.class,
        () -> read(ns8Header(headerBody(false, announcementItem(hash(1), tooBig)))));
    assertThrows(
        IllegalStateException.class,
        () -> read(ns8Header(headerBody(true, announcementItem(hash(1), tooBig)))));
  }

  @Test
  void indefiniteBodyMissingBreakIsMalformed() {
    // An indefinite 12-field body without the closing break is malformed CBOR.
    CborWriter w = new CborWriter().beginIndefiniteArray();
    for (int i = 0; i < 10; i++) {
      w.writeUInt(i);
    }
    w.writeBool(true).writeEncoded(announcementItem(hash(9), 5L));
    assertThrows(CborException.class, () -> read(ns8Header(w.toByteArray())));
  }
}
