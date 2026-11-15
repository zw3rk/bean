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

import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.ForgeTelemetrySink;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosAnnounce;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.node.forge.ForgeBodyPrebuild;
import com.zw3rk.bean.node.forge.ForgeCertifyingEbBudget;
import com.zw3rk.bean.node.forge.ForgeSlotWait;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import com.zw3rk.bean.node.leios.LeiosTestStake;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * The certifying announce path end to end ({@link ProducerWiring#reserveCertifyingWithPrebuild},
 * the transactional announce source's certifying half): a real {@link LeiosProducerService} holds
 * the certified closure and reserves the EB, the production forge body builds the share, and the
 * certifying pre-build is taken, validated and counted as the live wiring does.
 *
 * <p>Held: {@code C} (also in the certified closure, served in the W42 block-inclusion form), and
 * {@code F}, {@code O} (fresh). The EB of the certifying RB is the held set rebased onto the
 * closure: {@code F} and {@code O}.
 */
final class Regression_certifying_announce_path {

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4);
  private static final long SLOT = 900;
  private static final byte[] PARENT = filled(32, 0x55);

  private String savedBudget;

  @BeforeEach
  void budgetOff() {
    savedBudget = System.getProperty(ForgeCertifyingEbBudget.PROPERTY);
    System.setProperty(ForgeCertifyingEbBudget.PROPERTY, "0");
  }

  @AfterEach
  void restore() {
    LeiosPrototype.resetForTesting();
    if (savedBudget == null) {
      System.clearProperty(ForgeCertifyingEbBudget.PROPERTY);
    } else {
      System.setProperty(ForgeCertifyingEbBudget.PROPERTY, savedBudget);
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] standaloneTx(byte[] inputId) {
    byte[] body =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10))
            .writeUInt(1)
            .writeUInt(5000)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = new com.zw3rk.bean.cbor.CborWriter().writeMapHeader(0).toByteArray();
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  /** The service, the forge body over its mempool, and the certifying pre-build. */
  private static final class Rig {
    final byte[] inC = filled(32, 0x13);
    final byte[] inF = filled(32, 0x14);
    final byte[] inO = filled(32, 0x15);
    final Mempool mempool;
    final LeiosProducerService leios;
    final ProducerWiring.ForgeBody body;
    final List<Runnable> queued = new ArrayList<>();
    final AtomicReference<java.util.function.Function<byte[], LeiosProducerService.PreparedClosure>>
        decode = new AtomicReference<>();
    final CertifyingPrebuild.Stats stats = new CertifyingPrebuild.Stats();
    CertifyingPrebuild prebuild;

    Rig() {
      Map<Transaction.Input, UtxoEntry> tip = new HashMap<>();
      for (byte[] in : List.of(inC, inF, inO)) {
        tip.put(new Transaction.Input(in, 0), UtxoEntry.ofCoin(5000));
      }
      mempool = new Mempool(tip, new ProtocolParams(0, 0), -1, 1 << 20);
      for (byte[] in : List.of(inC, inF, inO)) {
        mempool.add(Mempool.Tx.decode(standaloneTx(in)));
      }
      byte[] p0 = new byte[28];
      for (int i = 0; i < 28; i++) {
        p0[i] = (byte) (1 + i);
      }
      leios =
          LeiosProducerService.build(
                  0,
                  LeiosTestStake.DEVNET_EPOCHS,
                  LeiosTestStake.keyed(List.of(new PoolStake(p0, 100))),
                  LeiosTestStake.operators(List.of(p0)),
                  List.of(p0),
                  PARAMS,
                  mempool,
                  new LeiosProducerStore())
              .orElseThrow();
      leios.enableDemoWire();
      LeiosPrototype.arm(LeiosPrototype.W42);
      byte[] closureTx = TxEnvelope.blockInclusionOf(standaloneTx(inC));
      EndorserBlock certified =
          new EndorserBlock(List.of(new EndorserBlock.TxRef(filled(32, 0x56), closureTx.length)));
      leios.onRbAnnouncement(PARENT, 880, certified.id());
      leios.sink().announced(new LeiosAnnounce.BlockAnnouncement(880, certified.id(), 0));
      leios.sink().ebFetched(certified, List.of(closureTx));
      body =
          ProducerWiring.productionForgeBody(
              mempool,
              new AtomicBoolean(),
              () -> new BlockPacker.Limits(1 << 20, 0, 0),
              () -> Era.DIJKSTRA.protocolMajorLow(),
              null,
              leios::isTransactionReserved,
              new AtomicReference<>(List.of()),
              new AtomicReference<>(ForgeTelemetrySink.DIRECT),
              null,
              null,
              null,
              () -> hex(PARENT),
              leios::reservationViewToken,
              400L,
              new ForgeBodyPrebuild.Stats(),
              null,
              Runnable::run);
      decode.set(leios::prepareCertifyingClosure);
      prebuild(Runnable::run);
    }

    void prebuild(java.util.concurrent.Executor runner) {
      prebuild =
          new CertifyingPrebuild(
              body.certifyingEb(),
              new CertifyingPrebuild.Source() {
                @Override
                public CertifyingPrebuild.Candidate candidate(long slot) {
                  return new CertifyingPrebuild.Candidate(PARENT, null);
                }

                @Override
                public LeiosProducerService.PreparedClosure decode(byte[] parentHash) {
                  return decode.get().apply(parentHash);
                }
              },
              400L,
              runner,
              stats);
    }

    Optional<ForgeLoop.LeiosAnnouncement> slot(Instant slotStart, ForgeSlotWait pending) {
      return ProducerWiring.reserveCertifyingWithPrebuild(
          SLOT, PARENT, leios, body.certifyingEb(), prebuild, slotStart, pending, null);
    }

    Optional<ForgeLoop.LeiosAnnouncement> slot() {
      return slot(Instant.now(), null);
    }

    boolean reserved(byte[] input) {
      return leios.isTransactionReserved(
          Mempool.Tx.decode(standaloneTx(input)).transaction().txId(), SLOT);
    }
  }

  private static void abort(ForgeLoop.LeiosAnnouncement a) {
    try {
      var m = a.getClass().getDeclaredMethod("abort");
      m.setAccessible(true);
      m.invoke(a);
    } catch (ReflectiveOperationException e) {
      throw new AssertionError(e);
    }
  }

  /**
   * (+) A valid pre-built variant is used: the EB reserves the rebased share, the service reused
   * the pre-decoded closure, and the outcome counts as a hit.
   */
  @Test
  void aValidPrebuiltVariantIsUsed() {
    Rig r = new Rig();
    Object before = r.leios.reservationViewToken();
    r.prebuild.arm(SLOT);
    assertTrue(r.prebuild.cachedForTest());
    assertTrue(before == r.leios.reservationViewToken(), "the pre-build reserved nothing");
    Optional<ForgeLoop.LeiosAnnouncement> eb = r.slot();
    assertTrue(eb.isPresent(), "the certifying RB announces an EB");
    assertEquals(1, r.stats.hits());
    assertTrue(r.reserved(r.inF) && r.reserved(r.inO), "the rebased share is reserved");
    assertFalse(r.reserved(r.inC), "the closure's own transaction is not");
    abort(eb.get());
  }

  /**
   * (-) An EB reserved between the pre-build and the slot (the reservation view moved) is a miss:
   * the slot builds fresh, and the fresh share leaves the newly reserved transaction out.
   */
  @Test
  void aReservationInBetweenIsAMissAndTheFreshShareRespectsIt() {
    Rig r = new Rig();
    r.prebuild.arm(SLOT);
    Mempool.Tx other = Mempool.Tx.decode(standaloneTx(r.inO));
    Optional<ForgeLoop.LeiosAnnouncement> between =
        r.leios.reserveOverflowAnnouncement(
            SLOT - 1,
            List.of(
                r.mempool.snapshot().stream()
                    .filter(
                        t ->
                            java.util.Arrays.equals(
                                t.transaction().txId(), other.transaction().txId()))
                    .findFirst()
                    .orElseThrow()));
    assertTrue(between.isPresent());
    Optional<ForgeLoop.LeiosAnnouncement> eb = r.slot();
    assertTrue(eb.isPresent());
    assertEquals(0, r.stats.hits());
    assertEquals(1, r.stats.misses("reservation"));
    assertTrue(r.reserved(r.inF));
    abort(eb.get());
    abort(between.get());
  }

  /** (-) A held transaction removed after the pre-build is a miss; the slot builds fresh. */
  @Test
  void aRemovedTransactionIsAMiss() {
    Rig r = new Rig();
    r.prebuild.arm(SLOT);
    r.mempool.remove(List.of(Mempool.Tx.decode(standaloneTx(r.inO)).transaction().txId()));
    Optional<ForgeLoop.LeiosAnnouncement> eb = r.slot();
    assertTrue(eb.isPresent());
    assertEquals(1, r.stats.misses("mempool"));
    assertTrue(r.reserved(r.inF));
    assertFalse(r.reserved(r.inO), "removed: in neither share");
    abort(eb.get());
  }

  /**
   * (-) A pre-built closure that is not the one held at the slot (here: decoded under another
   * protocol major) is decoded again, and the outcome is miss(closure), not a hit.
   */
  @Test
  void aStaleClosureIsDecodedAgainAndCountsAsAMiss() {
    Rig r = new Rig();
    r.decode.set(
        parent -> {
          LeiosProducerService.PreparedClosure p = r.leios.prepareCertifyingClosure(parent);
          return new LeiosProducerService.PreparedClosure(
              p.parentHash(), p.heldBytes(), p.major() + 1, p.generation(), p.decoded());
        });
    r.prebuild.arm(SLOT);
    Optional<ForgeLoop.LeiosAnnouncement> eb = r.slot();
    assertTrue(eb.isPresent(), "the fresh build still announces");
    assertEquals(0, r.stats.hits());
    assertEquals(1, r.stats.misses("closure"));
    abort(eb.get());
  }

  /**
   * (-) Taken first: a build still queued when the slot takes the variant is a miss(inflight); when
   * it runs later it publishes nothing, so no re-forge of the slot can use it.
   */
  @Test
  void aBuildThatRunsAfterItsSlotWasTakenPublishesNothing() {
    Rig r = new Rig();
    r.prebuild(r.queued::add);
    r.prebuild.arm(SLOT);
    Optional<ForgeLoop.LeiosAnnouncement> eb = r.slot();
    assertTrue(eb.isPresent());
    assertEquals(1, r.stats.misses("inflight"));
    assertEquals(1, r.queued.size());
    r.queued.get(0).run();
    assertFalse(r.prebuild.cachedForTest(), "the late build is dropped");
    assertEquals("miss(none)", r.prebuild.take(SLOT, PARENT).status());
    abort(eb.get());
  }

  /**
   * (+/-) The budget counts from the slot start less the gate's wait: 600 ms after the slot start a
   * 400 ms budget is spent, unless 550 ms of it were a pending-block wait recorded for the slot.
   */
  @Test
  void theBudgetLeavesOutTheRecordedGateWait() {
    System.setProperty(ForgeCertifyingEbBudget.PROPERTY, "400");
    Rig r = new Rig();
    r.prebuild = null; // the synchronous path
    Instant slotStart = Instant.now().minusMillis(600);
    assertTrue(r.slot(slotStart, null).isEmpty(), "budget spent: the RB forges cert-only");
    ForgeSlotWait pending = new ForgeSlotWait();
    pending.add(SLOT, 550_000_000L);
    Optional<ForgeLoop.LeiosAnnouncement> eb = r.slot(slotStart, pending);
    assertTrue(eb.isPresent(), "the gate's wait is not the build's");
    abort(eb.get());
  }
}
