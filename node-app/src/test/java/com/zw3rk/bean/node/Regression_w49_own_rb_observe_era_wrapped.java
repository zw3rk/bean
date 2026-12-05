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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.LeiosHeaderMode;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import com.zw3rk.bean.node.leios.LeiosTestStake;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (W49 Musashi, 2026-12-05) — every self-forged RB logged {@code Leios announcement
 * observation failed ... era wrapper: unexpected array length 5}: {@code onForged} passed {@code
 * Forged.block()} to the announcement observer. For a Conway forge that is the BARE 5-element era
 * block; the strict {@code BlockView} decoder (which also parses peer data, so stays strict)
 * requires the era-wrapped {@code cardanoBlock} union arm that received blocks arrive in. The
 * production call now passes {@code cardanoBlock()}.
 */
final class Regression_w49_own_rb_observe_era_wrapped {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;
  private static final byte[] NONCE = bytes(4, 32);

  @AfterEach
  void reset() {
    LeiosPrototype.resetForTesting();
  }

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static ForgeLoop loop(Path dir, int major) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert =
        OperationalCert.issue(coldSecret, Sum6Kes.verificationKey(kes), 0, 0);
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    ForgeLoop loop =
        new ForgeLoop(db, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, major, 0);
    loop.setLeiosHeaderMode(LeiosHeaderMode.V2);
    return loop;
  }

  private static LeiosProducerService svc() {
    byte[] pool = bytes(0, 28);
    return LeiosProducerService.build(
            LeiosTestStake.DEVNET_EPOCHS.applyAsLong(100L),
            LeiosTestStake.DEVNET_EPOCHS,
            LeiosTestStake.keyed(List.of(new PoolStake(pool, 100))),
            LeiosTestStake.operators(List.of(pool)),
            List.of(pool),
            new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4),
            new Mempool(new HashMap<>(), null, -1, 1 << 20),
            new LeiosProducerStore())
        .orElseThrow();
  }

  @Test
  void conwayForgedRbIsObservedThroughTheProductionCall(@TempDir Path dir) throws IOException {
    ForgeLoop.Forged rb =
        loop(dir, 10).forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    assertTrue(
        ProducerWiring.observeSelfForged(svc(), rb),
        "the era-wrapped cardanoBlock decodes (this failed with the bare block())");
  }

  @Test
  void bareConwayBlockIsStillRefusedByTheStrictDecoder(@TempDir Path dir) throws IOException {
    ForgeLoop.Forged rb =
        loop(dir, 10).forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    // Negative: the decoder stays strict — the fix is at the call site, not a lenient decode.
    assertFalse(
        LeiosAnnouncementBlockSink.observeForged(svc(), rb.slot(), rb.hash(), rb.block()));
  }

  @Test
  void w49DijkstraForgedRbIsObserved(@TempDir Path dir) throws IOException {
    LeiosProducerService svc = svc(); // before arming: the test stake fixture is W36-keyed
    LeiosPrototype.arm(LeiosPrototype.W49);
    ForgeLoop.Forged rb =
        loop(dir, 12).forgeSlot(100, NONCE, Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    assertTrue(ProducerWiring.observeSelfForged(svc, rb));
    assertEquals(
        java.util.HexFormat.of().formatHex(rb.block()),
        java.util.HexFormat.of().formatHex(rb.cardanoBlock()),
        "for Dijkstra the two forms are the same bytes");
  }
}
