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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import org.junit.jupiter.api.Test;

/**
 * T110 (S5-R7-C1): {@code LedgerStateCheckpointCodec.readRelay} bound the relay {@code port} with
 * {@code Math.toIntExact(r.readUInt())} and never checked the array arity, so two corrupt shapes
 * decoded: a port in {@code [65536, 2^31-1]} became a dialable entry that later crashes {@code
 * PeerSelectionStage} at boot with {@code IllegalArgumentException("port out of word16 range [0,
 * 65535]")}, and a short array ({@code len < 3} for tags 0/1, {@code len < 2} for tag 2) read past
 * the relay into surrounding checkpoint bytes.
 */
final class Regression_t110_checkpoint_relay_port_and_arity {

  private static Object readRelay(byte[] cbor) throws Exception {
    Method m = LedgerStateCheckpointCodec.class.getDeclaredMethod("readRelay", CborReader.class);
    m.setAccessible(true);
    try {
      return m.invoke(null, new CborReader(MemorySegment.ofArray(cbor)));
    } catch (InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException re) {
        throw re;
      }
      throw new AssertionError(cause);
    }
  }

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  @Test
  void aSingleHostAddressPortAboveTheWord16DomainIsRefused() {
    // relay = [0, h'01020304', 65536].
    IllegalArgumentException rejected =
        assertThrows(
            IllegalArgumentException.class, () -> readRelay(hex("83 00 44 01020304 1a 00010000")));
    assertEquals("relay port out of word16 range [0, 65535]: 65536", rejected.getMessage());
  }

  @Test
  void aSingleHostNamePortAtTheTopOfTheInt31DomainIsRefused() {
    // relay = [1, "a.b", 0x7FFFFFFF]: Math.toIntExact accepted this; the chain cannot hold it.
    IllegalArgumentException rejected =
        assertThrows(
            IllegalArgumentException.class, () -> readRelay(hex("83 01 63 612e62 1a 7fffffff")));
    assertEquals("relay port out of word16 range [0, 65535]: 2147483647", rejected.getMessage());
  }

  @Test
  void aShortSingleHostAddressArrayIsRefusedBeforeReadingPastTheRelay() {
    // relay = [0, h'01020304'] (len 2 < 3): the port read would run into checkpoint bytes.
    IllegalStateException rejected =
        assertThrows(IllegalStateException.class, () -> readRelay(hex("82 00 44 01020304")));
    assertEquals("relay array too short: 2", rejected.getMessage());
  }

  @Test
  void aShortSingleHostNameArrayIsRefusedBeforeReadingPastTheRelay() {
    // relay = [1, "a.b"] (len 2 < 3).
    IllegalStateException rejected =
        assertThrows(IllegalStateException.class, () -> readRelay(hex("82 01 63 612e62")));
    assertEquals("relay array too short: 2", rejected.getMessage());
  }

  @Test
  void aShortSrvArrayIsRefusedBeforeReadingPastTheRelay() {
    // relay = [2] (len 1 < 2): the dns read would run into checkpoint bytes.
    IllegalStateException rejected =
        assertThrows(IllegalStateException.class, () -> readRelay(hex("81 02")));
    assertEquals("relay array too short: 1", rejected.getMessage());
  }

  @Test
  void theFullWord16PortDomainAndEveryTagStillDecode() {
    Object address = assertDoesNotThrowUnchecked(hex("83 00 44 01020304 19 ffff"));
    assertInstanceOf(Relay.Address.class, address);
    assertEquals(new Relay.Address(hex("01020304"), 65_535), address, "port 65535 is legal");

    Object host = assertDoesNotThrowUnchecked(hex("83 01 63 612e62 19 001e"));
    assertEquals(new Relay.Host("a.b", 30), host);

    Object srv = assertDoesNotThrowUnchecked(hex("82 02 64 782e696f"));
    assertEquals(new Relay.Srv("x.io"), srv);
  }

  private static Object assertDoesNotThrowUnchecked(byte[] cbor) {
    try {
      return readRelay(cbor);
    } catch (RuntimeException e) {
      throw e;
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }
}
