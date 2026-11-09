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
package com.zw3rk.bean.network.protocols.peerselection;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.network.protocols.peerselection.NonBlockingDnsResolver.Answer;
import com.zw3rk.bean.network.protocols.peerselection.NonBlockingDnsResolver.Status;
import org.junit.jupiter.api.Test;

/**
 * ZD154: the parser ignored the DNS RCODE, so a SERVFAIL/REFUSED reply (a header-only message with
 * no records) came back as a conclusive OK-but-empty answer and the next nameserver was never
 * tried. Only NOERROR and NXDOMAIN are answers about the name.
 */
final class Regression_zd154_dns_rcode_is_checked {

  /** A header-only response: id 0x0042, QR=1, RD=1, RA=1, the given RCODE, no sections. */
  private static byte[] responseWithRcode(int rcode) {
    return new byte[] {
      0x00, 0x42, (byte) 0x81, (byte) (0x80 | rcode), 0, 0, 0, 0, 0, 0, 0, 0
    };
  }

  @Test
  void servfailAndRefusedAreErrorsSoTheNextNameserverIsTried() {
    for (int rcode : new int[] {1, 2, 4, 5}) {
      Answer a = NonBlockingDnsResolver.parseResponse(responseWithRcode(rcode), 0x0042);
      assertEquals(Status.ERROR, a.status(), "rcode " + rcode);
    }
  }

  @Test
  void noErrorAndNxdomainRemainConclusiveEmptyAnswers() {
    for (int rcode : new int[] {0, 3}) {
      Answer a = NonBlockingDnsResolver.parseResponse(responseWithRcode(rcode), 0x0042);
      assertEquals(Status.OK, a.status(), "rcode " + rcode);
      assertEquals(0, a.addresses().size());
    }
  }
}
