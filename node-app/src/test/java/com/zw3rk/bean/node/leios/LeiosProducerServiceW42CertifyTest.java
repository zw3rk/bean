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
package com.zw3rk.bean.node.leios;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Producer certification under {@link WireGeneration#W42} (ouroboros-consensus {@code 840e789b},
 * {@code decideLeiosCertify} at {@code NodeKernel/Forge.hs:344} and the epoch-boundary clear at
 * {@code PolyPraos.hs:584-585}).
 *
 * <p>At {@code slot == parentSlot + minCertificationGap} the producer certifies when W42 is armed
 * and not under W41. The W42 case leaves the demo wire at W36: the rules follow {@link
 * LeiosPrototype#active()}, so a CIP-wire producer still certifies at the equal gap and refuses the
 * epoch boundary. The first slot of a new epoch never certifies under armed W42, and that skip is
 * logged as {@code cross-epoch}. W41 keeps {@code gap > minCertificationGap} and may certify across
 * the boundary. The devnet schedule used here is 86,400-slot epochs, so slot 86,400 is epoch 1.
 */
final class LeiosProducerServiceW42CertifyTest {

  /** Compiled w35 parameters: {@code minCertificationGap} is 10. */
  private static final LeiosParams W35 =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

  /** First absolute slot of epoch 1 on {@link LeiosTestStake#DEVNET_EPOCHS}. */
  private static final long EPOCH_1 = 86_400L;

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n + i);
    }
    return b;
  }

  private static byte[] rb(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 3 + i);
    }
    return b;
  }

  private final byte[] p0 = pool(0);
  private final byte[] p1 = pool(40);

  @BeforeEach
  void unarmed() {
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
  }

  @AfterEach
  void disarm() {
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    LeiosPrototype.resetForTesting();
  }

  private LeiosProducerService service(WireGeneration wire) {
    List<PoolStake> dist = List.of(new PoolStake(p0, 100), new PoolStake(p1, 300));
    LeiosProducerService svc =
        LeiosProducerService.build(
                0,
                LeiosTestStake.DEVNET_EPOCHS,
                LeiosTestStake.keyed(dist),
                LeiosTestStake.operators(List.of(p0)),
                List.of(p0),
                W35,
                new Mempool(new HashMap<>(), null, -1, 1 << 20),
                new LeiosProducerStore())
            .orElseThrow();
    svc.enableDemoWire();
    if (wire == WireGeneration.W42) {
      // CIP wire. The demo responders stay on W36. Arming is what selects the W42 rules.
      System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "true");
      LeiosPrototype.arm(LeiosPrototype.W42);
      assertEquals(WireGeneration.W36, svc.demoWireGeneration());
    } else {
      svc.setDemoWireGeneration(wire);
    }
    return svc;
  }

  private static void announceWithClosure(LeiosProducerService svc, byte[] rbHash, long slot) {
    EndorserBlock eb = new EndorserBlock(List.of(new EndorserBlock.TxRef(rb(90), 48)));
    svc.onRbAnnouncement(rbHash, slot, eb.id());
    svc.sink().announced(new LeiosAnnounce.BlockAnnouncement(slot, eb.id(), 0));
    svc.sink().ebFetched(eb, List.of(new byte[48]));
  }

  private DemoLeiosNotify.Vote p1Vote(byte[] rbHash) {
    byte[] sig =
        BlsVote.signDemoVote(LeiosTestStake.secretFor(p1), LeiosVoteTally.preimage(rbHash));
    return new DemoLeiosNotify.Vote(rbHash, 0, sig);
  }

  private void ready(LeiosProducerService svc, byte[] rbHash, long announceSlot) {
    announceWithClosure(svc, rbHash, announceSlot);
    svc.onDemoVotes(List.of(p1Vote(rbHash)));
  }

  @Test
  void equalGapCertifiesUnderW42AndNotUnderW41() {
    long announceSlot = 1000;
    long gap = W35.minCertificationGap();
    byte[] rbHash = rb(1);

    LeiosProducerService w41 = service(WireGeneration.W41);
    ready(w41, rbHash, announceSlot);
    assertFalse(
        w41.certifyFor(announceSlot + gap, rbHash, announceSlot).isPresent(),
        "W41 keeps gap > minCertificationGap");
    assertTrue(w41.certifyFor(announceSlot + gap + 1, rbHash, announceSlot).isPresent());

    LeiosProducerService w42 = service(WireGeneration.W42);
    ready(w42, rbHash, announceSlot);
    assertFalse(
        w42.certifyFor(announceSlot + gap - 1, rbHash, announceSlot).isPresent(),
        "one slot inside the gap is still too fresh");
    assertTrue(
        w42.certifyFor(announceSlot + gap, rbHash, announceSlot).isPresent(),
        "W42 certifies at gap == minCertificationGap");
  }

  @Test
  void theFirstSlotOfANewEpochNeverCertifiesUnderW42() {
    long gap = W35.minCertificationGap();
    long announceSlot = EPOCH_1 - (gap + 1);
    long firstOfNext = EPOCH_1;
    assertEquals(0L, LeiosTestStake.DEVNET_EPOCHS.applyAsLong(announceSlot + gap));
    assertEquals(1L, LeiosTestStake.DEVNET_EPOCHS.applyAsLong(firstOfNext));
    byte[] rbHash = rb(2);

    LeiosProducerService w41 = service(WireGeneration.W41);
    ready(w41, rbHash, announceSlot);
    assertTrue(
        w41.certifyFor(firstOfNext, rbHash, announceSlot).isPresent(),
        "W41 may still certify across the epoch when the gap is past the minimum");

    LeiosProducerService w42 = service(WireGeneration.W42);
    ready(w42, rbHash, announceSlot);
    assertTrue(
        w42.certifyFor(announceSlot + gap, rbHash, announceSlot).isPresent(),
        "the same announcement certifies inside its own epoch");

    PrintStream oldOut = System.out;
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
    boolean certified;
    try {
      certified = w42.certifyFor(firstOfNext, rbHash, announceSlot).isPresent();
    } finally {
      System.setOut(oldOut);
    }
    assertFalse(certified, "the first slot of a new epoch never certifies under W42");
    String logged = out.toString(StandardCharsets.UTF_8);
    assertTrue(logged.contains("certify-decision"), logged);
    assertTrue(logged.contains("cross-epoch"), logged);
    assertTrue(w42.status().contains("last-skip=cross-epoch"), w42.status());
  }
}
