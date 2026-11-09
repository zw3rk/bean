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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD112: the TIP_MOVED re-forge reused the first attempt's phase-A timestamps, so its stage timing
 * recorded a large negative vrf bucket (first-attempt tVrf minus the re-forge start). Every stage
 * bucket of a re-forged block must be non-negative, and the vrf bucket is 0 (the cert is reused).
 */
final class Regression_zd112_reforge_stage_timing {

  private static final Ratio ONE = Ratio.of(1, 1);
  private static final byte[] NONCE = bytes(4, 32);
  private static final long LED_SLOT = 111;

  @Test
  void aReforgedBlockHasNoNegativeStageBucket(@TempDir Path dir) throws IOException {
    ForgeLoop loop = loop(dir);
    loop.forgeSlot(100, NONCE, ONE, ONE).orElseThrow();
    loop.setSlotStillOpen(s -> true);
    AtomicInteger calls = new AtomicInteger();
    ChainDb db = loop.chainDb();

    loop.forgeSlot(
            LED_SLOT,
            NONCE,
            ONE,
            ONE,
            () -> {
              if (calls.incrementAndGet() == 1) {
                // let the first build take measurable time, then move the tip under it
                try {
                  Thread.sleep(20);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                }
                var tip = db.tip().orElseThrow();
                assertTrue(
                    db.addBlock(
                        new ChainDb.Block(
                            tip.blockNo() + 1,
                            101,
                            bytes(101, 32),
                            tip.hash(),
                            new byte[] {1},
                            new byte[] {2})));
              }
              return List.of(tx());
            })
        .orElseThrow();

    assertEquals(2, calls.get(), "the slot was built twice: first attempt + one re-forge");
    ForgeLoop.StageTiming st = loop.lastStageTiming();
    assertEquals(0L, st.vrfNanos(), "the re-forge reuses the cert: no VRF stage");
    long[] buckets = {
      st.vrfNanos(),
      st.kesEvolveNanos(),
      st.forgeGateNanos(),
      st.tipReadNanos(),
      st.bodyBuildNanos(),
      st.bodyHashOrCertNanos(),
      st.headerBodyNanos(),
      st.kesSignNanos(),
      st.encNanos(),
      st.appendNanos()
    };
    for (int i = 0; i < buckets.length; i++) {
      assertTrue(buckets[i] >= 0, "stage bucket " + i + " is negative: " + buckets[i]);
    }
    // the gate bucket is just this attempt's decide, not the time since the first attempt's phase A
    assertTrue(st.forgeGateNanos() < 15_000_000L, "gate bucket " + st.forgeGateNanos());
  }

  private static ForgeLoop loop(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    ForgeLoop loop = new ForgeLoop(chainDb, vrf, coldVkey, opcert, kes, 129_600, 12, 0);
    loop.setLeiosHeaderMode(LeiosHeaderMode.V2);
    return loop;
  }

  private static RawTx tx() {
    return new RawTx(cborBytes(0x10, 20), cborBytes(0x30, 12), null, true);
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static byte[] cborBytes(int b, int n) {
    return new com.zw3rk.bean.cbor.CborWriter().writeBytes(bytes(b, n)).toByteArray();
  }
}
