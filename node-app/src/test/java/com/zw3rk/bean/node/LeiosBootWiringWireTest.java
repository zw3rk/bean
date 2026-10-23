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
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSource;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosClosureSources;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferIntake;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.leios.LeiosClosureFetchJournal;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.LongUnaryOperator;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * W42-1: the one {@link LeiosPrototype} to {@link WireGeneration} mapping, and the closure bound
 * production passes into the EB follower. W36 stays the unarmed and non-Leios wire. W42 speaks
 * {@link WireGeneration#W42}, which still shares the rc-2026w41 tag tables.
 */
final class LeiosBootWiringWireTest {

  private static final BooleanSupplier RUNNING = () -> true;

  private static final LeiosParams PARAMS =
      new LeiosParams(1, 4, 40, 90_000, 65_536, 12_345, 1, 1, 3, 4);

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
    System.clearProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42);
    System.clearProperty(LeiosOfferIntake.INTAKE_PROPERTY);
  }

  @Test
  void noneAndW36SpeakW36AndW42SpeaksW42() {
    assertEquals(WireGeneration.W36, LeiosBootWiring.wireOf(null));
    assertEquals(WireGeneration.W36, LeiosBootWiring.wireOf(LeiosPrototype.NONE));
    assertEquals(WireGeneration.W36, LeiosBootWiring.wireOf(LeiosPrototype.W36));
    assertEquals(WireGeneration.W42, LeiosBootWiring.wireOf(LeiosPrototype.W42));
  }

  /**
   * An unarmed process speaks W36. Arming W42 needs no opt-in and speaks {@link
   * WireGeneration#W42}. After a reset, W36 still speaks W36.
   */
  @Test
  void anUnarmedProcessStaysOnW36AndAnArmedW42SpeaksW42() {
    assertEquals(LeiosPrototype.NONE, LeiosPrototype.active());
    assertEquals(WireGeneration.W36, LeiosBootWiring.wireOf(LeiosPrototype.active()));

    assertFalse(LeiosPrototype.incompleteW42Allowed());
    LeiosPrototype.arm(LeiosPrototype.W42);
    assertEquals(LeiosPrototype.W42, LeiosPrototype.active());
    assertEquals(WireGeneration.W42, LeiosBootWiring.wireOf(LeiosPrototype.active()));

    LeiosPrototype.resetForTesting();
    LeiosPrototype.arm(LeiosPrototype.W36);
    assertEquals(WireGeneration.W36, LeiosBootWiring.wireOf(LeiosPrototype.active()));
  }

  @Test
  void anOptedInW42ArmMapsToTheW42Wire() {
    System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "true");
    LeiosPrototype.arm(LeiosPrototype.W42);
    assertEquals(LeiosPrototype.W42, LeiosPrototype.active());
    assertEquals(WireGeneration.W42, LeiosBootWiring.wireOf(LeiosPrototype.active()));
  }

  @Test
  void theClosureBoundIsNullOnW36AndTheGovernedSizePastIt() {
    EpochSchedule epochs = EpochSchedule.fromGenesis(100);
    assertNull(LeiosBootWiring.maxEbTxBytesAt(null, epoch -> PARAMS, epochs));
    assertNull(LeiosBootWiring.maxEbTxBytesAt(WireGeneration.W36, epoch -> PARAMS, epochs));
    assertNull(LeiosBootWiring.maxEbTxBytesAt(WireGeneration.W42, null, epochs));
    assertNull(LeiosBootWiring.maxEbTxBytesAt(WireGeneration.W42, epoch -> PARAMS, null));

    LongUnaryOperator w41 =
        LeiosBootWiring.maxEbTxBytesAt(WireGeneration.W41, epoch -> PARAMS, epochs);
    LongUnaryOperator w42 =
        LeiosBootWiring.maxEbTxBytesAt(WireGeneration.W42, epoch -> PARAMS, epochs);
    assertEquals(12_345L, w41.applyAsLong(0));
    assertEquals(12_345L, w42.applyAsLong(150));
  }

  @Test
  void followParamsDefaultsToW36AndKeepsARequestedWire(@TempDir Path dir) {
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      FollowParams defaults =
          FollowParams.builder("relay.example", 3001, 2L, chainDb, RUNNING, 5_000L).build();
      assertEquals(WireGeneration.W36, defaults.demoWire());
      assertNull(defaults.maxEbTxBytesAt());

      LongUnaryOperator bound = slot -> 7L;
      FollowParams requested =
          FollowParams.builder("relay.example", 3001, 2L, chainDb, RUNNING, 5_000L)
              .withDemoWire(WireGeneration.W42)
              .withMaxEbTxBytesAt(bound)
              .build();
      assertEquals(WireGeneration.W42, requested.demoWire());
      assertEquals(7L, requested.maxEbTxBytesAt().applyAsLong(1));
    }
  }

  @Test
  void theDemoWireServeStoresTheArmedGeneration() throws Exception {
    System.setProperty(LeiosPrototype.ALLOW_INCOMPLETE_W42, "true");
    LeiosPrototype.arm(LeiosPrototype.W42);
    WireGeneration wire = LeiosBootWiring.wireOf(LeiosPrototype.active());
    LeiosRelayStore store = new LeiosRelayStore();
    try (RelayServer relay = new RelayServer(0, 1L, emptyReader())) {
      assertEquals(WireGeneration.W36, relay.leiosWire());
      LeiosBootWiring.startDemoLeiosWire(
          store,
          null,
          null,
          LeiosClosureSources.single(new LeiosClosureSource("127.0.0.1", 1, 1L)),
          new LeiosClosureFetchJournal(),
          new NetworkTarget("127.0.0.1", 1, 1L),
          relay,
          0,
          new AtomicBoolean(false),
          wire,
          LeiosBootWiring.maxEbTxBytesAt(wire, epoch -> PARAMS, EpochSchedule.fromGenesis(100)));
      assertEquals(WireGeneration.W42, relay.leiosWire());
    }
  }

  private static ChainReader emptyReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ChainReader.ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }
}
