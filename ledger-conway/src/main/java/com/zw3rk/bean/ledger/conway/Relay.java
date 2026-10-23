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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.StrictCborReader;
import java.util.ArrayList;
import java.util.List;

/**
 * A stake pool's declared relay — where its node can be reached — as recorded in a
 * pool-registration certificate. The P2P peer-selection layer turns these (stake-weighted) into
 * ledger peers. Decoded from the {@code relays : [* relay]} field of {@code pool_params}; from
 * conway.cddl (cardano-ledger@master):
 *
 * <pre>
 *   relay            = [single_host_addr // single_host_name // multi_host_name]
 *   single_host_addr = (0, port/nil, ipv4/nil, ipv6/nil)   ; ipv4 = bytes .size 4, ipv6 = bytes .size 16
 *   single_host_name = (1, port/nil, dns_name)             ; an A/AAAA host
 *   multi_host_name  = (2, dns_name)                        ; an SRV host
 *   port = uint .le 65535 ; dns_name = text .size (0 .. 128)
 * </pre>
 *
 * <p>Decoding <b>normalises to dialable forms</b>: a {@code single_host_addr} carrying both an IPv4
 * and an IPv6 yields two {@link Address}es; one with a {@code nil} port (not dialable) is dropped.
 * The byte-for-byte CBOR consumption is unchanged either way — the whole {@code relays} array is
 * consumed — so this is drop-in where the field was previously skipped.
 */
public sealed interface Relay permits Relay.Address, Relay.Host, Relay.Srv {

  /** A literal IP address (4 or 16 bytes, big-endian) + TCP port — directly dialable. */
  record Address(byte[] ip, int port) implements Relay {
    public Address {
      // NET-5: the length domain is enforced at construction, so no decoded relay can carry a
      // non-4/16-byte IP into LedgerPeerSource.peerAddress, where it used to throw an uncaught
      // IllegalStateException that killed the ledger-peer follow loop.
      if (ip == null || (ip.length != 4 && ip.length != 16)) {
        throw new CborException(
            "relay IP must be 4 or 16 bytes, got " + (ip == null ? "null" : ip.length));
      }
      ip = ip.clone();
    }

    /** The address bytes (a copy is not made — do not mutate). */
    @Override
    public byte[] ip() {
      return ip;
    }

    // Content equality (the default record equals compares the byte[] by reference).
    @Override
    public boolean equals(Object o) {
      return o instanceof Address a && port == a.port && java.util.Arrays.equals(ip, a.ip);
    }

    @Override
    public int hashCode() {
      return 31 * java.util.Arrays.hashCode(ip) + port;
    }

    @Override
    public String toString() {
      return "Address[ip=" + java.util.HexFormat.of().formatHex(ip) + ", port=" + port + "]";
    }
  }

  /** A DNS A/AAAA host name + port. */
  record Host(String dnsName, int port) implements Relay {}

  /** A DNS SRV host name (the port comes from the SRV record). */
  record Srv(String dnsName) implements Relay {}

  /**
   * Decode the {@code relays : [* relay]} array, consuming it fully (whatever is kept). Definite or
   * indefinite; unknown relay types are consumed and ignored.
   */
  static List<Relay> decodeList(CborReader r) {
    List<Relay> out = new ArrayList<>();
    long n = r.readArrayHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        decodeOne(r, out);
      }
    } else {
      for (long i = 0; i < n; i++) {
        decodeOne(r, out);
      }
    }
    return out;
  }

  /**
   * Decode one {@code relay} array, appending the dialable form(s) to {@code out}.
   *
   * <p>The discriminant is read as a checked {@code uint32}, not a narrowing cast (review finding
   * L-W35). It is a closed 0/1/2 sum — {@code decodeRecordSum "StakePoolRelay"} fails the whole
   * certificate on anything else ({@code invalidKey}) — so a value above the 32-bit domain is
   * malformed to the node; a bare {@code (int) readUInt()} kept only its low 32 bits, so {@code
   * 0x1_0000_0000} aliased {@code single_host_addr} and this decoder would synthesise a dialable
   * peer out of a certificate cardano-node refuses to deserialise. Unknown <em>in-domain</em> tags
   * stay ignored rather than fatal (see the {@code default} arm): that leniency is deliberate and
   * unchanged here, only the aliasing is removed.
   */
  private static void decodeOne(CborReader r, List<Relay> out) {
    // decodeRecordSum "StakePoolRelay" (StakePool.hs:435-450, a8202cd7f3). This reader serves
    // topology and stored pool parameters, so an unknown tag is tolerated, either spelling.
    long len = r.readArrayHeader();
    int read = 1;
    int tag = new StrictCborReader(r).readWord32();
    switch (tag) {
      case 0 -> { // single_host_addr = [0, port/nil, ipv4/nil, ipv6/nil]
        int port = readOptPort(r);
        byte[] ipv4 = readOptBytes(r, 4, "ipv4");
        byte[] ipv6 = readOptBytes(r, 16, "ipv6");
        read += 3;
        if (port >= 0) {
          if (ipv4 != null) {
            out.add(new Address(ipv4, port));
          }
          if (ipv6 != null) {
            out.add(new Address(ipv6, port));
          }
        }
      }
      case 1 -> { // single_host_name = [1, port/nil, dns_name]
        int port = readOptPort(r);
        String dns = r.readTextString();
        read += 2;
        if (port >= 0) {
          out.add(new Host(dns, port));
        }
      }
      case 2 -> { // multi_host_name = [2, dns_name]
        out.add(new Srv(r.readTextString()));
        read += 1;
      }
      default -> {
        // Unknown relay discriminant: consume the rest below, keep nothing.
      }
    }
    RecordFraming.skipRest(r, len, read); // to the break, for an indefinite relay
  }

  /**
   * {@code port / nil} → the port, or {@code -1} when nil (not dialable).
   *
   * <p>{@code port} is genuinely {@code uint .size 2}: cardano-ledger's {@code Port} is a {@code
   * Word16} whose derived {@code DecCBOR} fails above 65535, so a wider value cannot reach the
   * chain. Read it as a checked {@code uint16} rather than a narrowing cast (review finding L-W35):
   * {@code (int) readUInt()} turned {@code 0x1_0000_0000} into port 0 and {@code 0xFFFF_FFFF} into
   * {@code -1} — the <em>nil</em> sentinel this method returns — so a malformed port silently
   * became "not dialable" instead of a reject.
   */
  private static int readOptPort(CborReader r) {
    if (r.peekMajorType() == 7) {
      r.readNull();
      return -1;
    }
    return new StrictCborReader(r).readUInt16Exact();
  }

  /**
   * {@code ipvN / nil} → the address bytes, or {@code null} when nil.
   *
   * <p>NET-5: the CDDL {@code .size 4} / {@code .size 16} constraint is enforced here — a malformed
   * relay IP fails the decode (like the checked port above) instead of reaching {@code
   * LedgerPeerSource.peerAddress} as a wrong-length array that threw an uncaught {@code
   * IllegalStateException} in the ledger-peer follow loop.
   */
  private static byte[] readOptBytes(CborReader r, int expected, String what) {
    if (r.peekMajorType() == 7) {
      r.readNull();
      return null;
    }
    byte[] ip = CborSegments.bytes(r.readByteString());
    if (ip.length != expected) {
      throw new CborException(
          "relay " + what + " must be " + expected + " bytes, got " + ip.length);
    }
    return ip;
  }
}
