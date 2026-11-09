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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * ZD46: {@code announcedEb} exists to contain a malformed announcing header as "announces nothing".
 * It caught only {@code CborException}, so a short {@code ebHash} (IllegalArgumentException) or an
 * out-of-Word32 size (IllegalStateException) escaped and ended the standing intake connection.
 */
final class Regression_zd46_announced_eb_contains_content_faults {

  private static byte[] ns8Header(byte[] ebHash, long ebSize) {
    CborWriter body = new CborWriter().writeArrayHeader(12);
    for (int i = 0; i < 10; i++) {
      body.writeUInt(i);
    }
    body.writeBool(true);
    body.writeArrayHeader(2).writeBytes(ebHash).writeUInt(ebSize);
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeEncoded(body.toByteArray())
            .writeBytes(new byte[0])
            .toByteArray();
    return new CborWriter().writeArrayHeader(2).writeUInt(8).writeCborInCbor(header).toByteArray();
  }

  private static DemoLeiosNotify.Announcement announcedEb(byte[] header) {
    try {
      Method m = DemoLeiosNotify.class.getDeclaredMethod("announcedEb", byte[].class);
      m.setAccessible(true);
      return (DemoLeiosNotify.Announcement) m.invoke(null, (Object) header);
    } catch (InvocationTargetException e) {
      if (e.getCause() instanceof RuntimeException re) {
        throw re;
      }
      throw new RuntimeException(e.getCause());
    } catch (ReflectiveOperationException e) {
      throw new RuntimeException(e);
    }
  }

  private static byte[] hash(int len) {
    byte[] b = new byte[len];
    Arrays.fill(b, (byte) 5);
    return b;
  }

  @Test
  void wellFormedAnnouncementIsStillRead() {
    DemoLeiosNotify.Announcement a = announcedEb(ns8Header(hash(32), 1234));
    assertTrue(a.isPresent());
    assertArrayEquals(hash(32), a.ebHash());
  }

  @Test
  void shortEbHashIsContainedAsNoAnnouncement() {
    assertFalse(announcedEb(ns8Header(hash(7), 1234)).isPresent());
  }

  @Test
  void oversizeEbSizeIsContainedAsNoAnnouncement() {
    assertFalse(announcedEb(ns8Header(hash(32), 0x1_0000_0000L)).isPresent());
  }
}
