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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.assertBounded;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.bodyPair;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.cert;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.h;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.poolCert;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.poolRegistration;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.text;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.uint;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Pool-registration relays and pool metadata. A relay is {@code decodeRecordSum "StakePoolRelay"}:
 * tags 0, 1 and 2 only, exactly 4, 3 and 2 elements ({@code State/StakePool.hs:435-449} at {@code
 * a8202cd7f3}); {@code Port} is a {@code Word16} ({@code BaseTypes.hs:700-702}); IPv4 is 4 bytes
 * and IPv6 16 ({@code DecCBOR.hs:220-261}); {@code DnsName} and the metadata {@code Url} are text
 * of at most 128 UTF-8 bytes from decoder version 9 and 64 below ({@code BaseTypes.hs:645-661,
 * :679-698}); the metadata hash is an unbounded {@code ByteArray} ({@code StakePool.hs:322-325}).
 * Hand-built; mirrors {@code conway:relay/invalid-zap-1/00004-c6cc51f1b90241ee}, {@code
 * 00005-1dd09cd608bbb0b2}, {@code 00020-ae23226fe9fccdfe} and {@code
 * conway:relay/invalid-zap-2/00053-72b69e4f40710051}.
 */
final class RelayAndPoolMetadataBoundsTest {

  private static final String R = "conway:relay/invalid-zap-1/00004-c6cc51f1b90241ee";

  @Test
  void aDnsNameOver128BytesIsRefused() {
    assertBounded(
        bodyPair(
            "single_host_name dns 129",
            R,
            poolCert(cat(hex("8301"), uint(3001), text(128))),
            poolCert(cat(hex("8301"), uint(3001), text(129)))));
    assertBounded(
        bodyPair(
            "multi_host_name dns 129",
            "conway:relay/invalid-zap-1/00006-3c30a37753df9ef3",
            poolCert(cat(hex("8202"), text(128))),
            poolCert(cat(hex("8202"), text(129)))));
  }

  @Test
  void anIpAddressOfTheWrongSizeIsRefused() {
    assertBounded(
        bodyPair(
            "single_host_addr ipv4 of 16 bytes",
            "conway:relay/invalid-zap-1/00005-1dd09cd608bbb0b2",
            poolCert(cat(hex("8400"), uint(3001), h(4), hex("f6"))),
            poolCert(cat(hex("8400"), uint(3001), h(16), hex("f6")))));
    assertBounded(
        bodyPair(
            "single_host_addr ipv6 of 4 bytes",
            "conway:relay/invalid-zap-1/00020-ae23226fe9fccdfe",
            poolCert(cat(hex("8400"), uint(3001), hex("f6"), h(16))),
            poolCert(cat(hex("8400"), uint(3001), hex("f6"), h(4)))));
    assertBounded(
        bodyPair(
            "single_host_addr with both addresses and a nil port",
            "-",
            poolCert(cat(hex("8400f6"), h(4), h(16))),
            poolCert(cat(hex("8400f6"), h(5), h(16)))));
  }

  @Test
  void aPortAbove65535IsRefused() {
    assertBounded(
        bodyPair(
            "single_host_name port 65536",
            "conway:relay/invalid-zap-2/00053-72b69e4f40710051",
            poolCert(cat(hex("8301"), uint(65535), text(9))),
            poolCert(cat(hex("8301"), uint(65536), text(9)))));
    assertBounded(
        bodyPair(
            "single_host_addr port 2^32",
            "-",
            poolCert(cat(hex("8400"), uint(0), h(4), hex("f6"))),
            poolCert(cat(hex("8400"), uint(1L << 32), h(4), hex("f6")))));
  }

  @Test
  void aRelayIsAClosedSumOfExactArity() {
    assertBounded(
        bodyPair(
            "relay with an unknown tag",
            "decodeRecordSum invalidKey",
            poolCert(cat(hex("8202"), text(9))),
            poolCert(cat(hex("8203"), text(9)))));
    assertBounded(
        bodyPair(
            "multi_host_name with an excess element",
            "decodeRecordSum matchSize",
            poolCert(cat(hex("8202"), text(9))),
            poolCert(cat(hex("8302"), text(9), hex("00")))));
    assertBounded(
        bodyPair(
            "indefinite multi_host_name with an excess element",
            "decodeListLikeT",
            poolCert(cat(hex("9f02"), text(9), hex("ff"))),
            poolCert(cat(hex("9f02"), text(9), hex("00ff")))));
  }

  @Test
  void aPoolMetadataUrlOver128BytesIsRefusedAndItsHashIsNotBounded() {
    byte[] relay = cat(hex("8202"), text(9));
    assertBounded(
        bodyPair(
            "pool_metadata url 129",
            "(no tail sample)",
            cert(poolRegistration(relay, cat(hex("82"), text(128), h(32)))),
            cert(poolRegistration(relay, cat(hex("82"), text(129), h(32))))));
    // StakePool.hs:631-633: the hash is a ByteArray, no size bound at decode
    for (int n : new int[] {0, 31, 33}) {
      TailFieldFixtures.assertWireAccepted(
          bodyPair(
                  "pool_metadata hash of " + n,
                  "-",
                  cert(poolRegistration(relay, cat(hex("82"), text(2), h(n)))),
                  hex("a0"))
              .ok(),
          TailFieldFixtures.CONWAY);
    }
  }

  /** Before decoder version 9 the bound is 64 bytes: a pre-Conway body (multi-era replay). */
  @Test
  void beforeConwayTheUrlAndDnsBoundIs64Bytes() {
    byte[] okDns = poolCert(cat(hex("8202"), text(64)));
    byte[] badDns = poolCert(cat(hex("8202"), text(65)));
    byte[] okUrl =
        cert(poolRegistration(cat(hex("8202"), text(9)), cat(hex("82"), text(64), h(32))));
    byte[] badUrl =
        cert(poolRegistration(cat(hex("8202"), text(9)), cat(hex("82"), text(65), h(32))));
    for (byte[] ok : List.of(okDns, okUrl)) {
      assertDoesNotThrow(() -> ConwayTx.decodeBody(ok, true));
    }
    for (byte[] bad : List.of(badDns, badUrl)) {
      assertThrows(TxFieldRefused.class, () -> ConwayTx.decodeBody(bad, true));
      assertDoesNotThrow(() -> ConwayTx.decodeBody(bad, false), "Conway reads 128 bytes");
    }
    // the same rule in a pre-Conway block body: the block is refused
    TailFieldFixtures.Case bad =
        new TailFieldFixtures.Case("dns 65 pre-Conway", "-", badDns, hex("a0"));
    assertThrows(
        TxFieldRefused.class, () -> ConwayBlockBody.decode(TailFieldFixtures.segments(bad), true));
  }

  /**
   * One reader: whatever the verdict decoder accepts, the sigma fold's relay reader accepts too. A
   * port above 65535 was accepted by the verdict and refused by the fold after the block was
   * adopted, which switched forging off until a restart.
   */
  @Test
  void theFoldReaderNeverDropsWhatTheVerdictAccepted() {
    long[] ports = {0, 1, 3001, 65535, 65536, 1L << 31, 1L << 32, 0xFFFF_FFFFL};
    List<byte[]> relays = new java.util.ArrayList<>();
    for (long port : ports) {
      relays.add(cat(hex("8301"), uint(port), text(9)));
      relays.add(cat(hex("8400"), uint(port), h(4), hex("f6")));
      relays.add(cat(hex("8400"), uint(port), hex("f6"), h(16)));
    }
    relays.add(cat(hex("8400f6f6f6")));
    relays.add(cat(hex("8202"), text(128)));
    relays.add(cat(hex("8203"), text(9)));
    relays.add(cat(hex("8400"), uint(80), h(5), hex("f6")));
    relays.add(cat(hex("8202"), text(129)));
    int accepted = 0;
    for (byte[] relay : relays) {
      byte[] body = poolCert(relay);
      try {
        ConwayTx.decodeBody(body, false);
      } catch (RuntimeException refusedByTheVerdict) {
        continue;
      }
      accepted++;
      assertDoesNotThrow(() -> StakeDelegationCerts.fromTxBody(body), "fold re-read");
      assertDoesNotThrow(() -> DelegationCerts.fromTxBody(body), "delegation re-read");
    }
    org.junit.jupiter.api.Assertions.assertTrue(accepted >= 14, "the control spellings decode");
  }
}
