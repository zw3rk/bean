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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import com.zw3rk.bean.index.leios.InMemoryLeiosIndex;
import com.zw3rk.bean.index.leios.LeiosDecodeRate;
import com.zw3rk.bean.index.leios.LeiosEb;
import com.zw3rk.bean.index.leios.LeiosEbTxRefs;
import com.zw3rk.bean.index.leios.LeiosFollower;
import com.zw3rk.bean.index.leios.LeiosFollowerStatus;
import com.zw3rk.bean.index.leios.LeiosIndex;
import com.zw3rk.bean.index.leios.LeiosRbCert;
import com.zw3rk.bean.index.leios.LeiosStats;
import com.zw3rk.bean.index.leios.LeiosVote;
import com.zw3rk.bean.index.leios.RbLeios;
import com.zw3rk.bean.index.leios.RocksDbLeiosIndex;
import com.zw3rk.bean.index.leios.VoterParticipation;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class BeanIndexLeiosRuntimeTest {

  @Test
  void leiosRuntimeDisabledByDefault() throws Exception {
    try (BeanIndexMain.RuntimeLeios runtime = BeanIndexMain.assembleRuntimeLeios(Map.of())) {
      assertFalse(runtime.enabled());
      assertEquals("disabled", runtime.storeBackend());
      assertTrue(runtime.describe().contains("Leios disabled"));
    }
  }

  @Test
  void leiosRuntimeSupportsMemoryStoreAndRelayConfig() throws Exception {
    Map<String, String> opts = new HashMap<>();
    opts.put("--leios", "");
    opts.put("--leios-store", "memory");
    opts.put("--leios-retention-slots", "42");
    opts.put("--leios-relay-host", "127.0.0.1");
    opts.put("--leios-relay-port", "4567");
    opts.put("--leios-relay-magic", "99");

    try (BeanIndexMain.RuntimeLeios runtime = BeanIndexMain.assembleRuntimeLeios(opts)) {
      assertTrue(runtime.enabled());
      assertTrue(runtime.index() instanceof InMemoryLeiosIndex);
      assertEquals("memory", runtime.storeBackend());
      assertEquals(42, runtime.retentionSlots());
      assertTrue(runtime.followerConfigured());
      assertTrue(runtime.describe().contains("127.0.0.1:4567"));
    }
  }

  @Test
  void leiosRuntimeSubscribesRbCertProjectorWhenBusProvided() throws Exception {
    Map<String, String> opts = new HashMap<>();
    opts.put("--leios", "");
    opts.put("--leios-store", "memory");
    ChainEventBus bus = new ChainEventBus();
    byte[] blockHash = new byte[32];
    java.util.Arrays.fill(blockHash, (byte) 0x55);

    try (BeanIndexMain.RuntimeLeios runtime = BeanIndexMain.assembleRuntimeLeios(opts, bus)) {
      bus.publish(
          new ChainEvent.RollForward(
              new IngestBlock(
                  new IndexPoint(10, blockHash),
                  1,
                  List.of(),
                  IngestBlock.UNKNOWN_PROTO,
                  IngestBlock.UNKNOWN_PROTO,
                  Optional.of(new RbLeios(Optional.of(new byte[] {0x01}), Optional.empty())))));

      assertTrue(runtime.index().rbCertByBlockHash(blockHash).isPresent());
    }
  }

  @Test
  void leiosRocksDbStoreRequiresDirectory() {
    Map<String, String> opts = new HashMap<>();
    opts.put("--leios", "");
    opts.put("--leios-store", "rocksdb");

    assertThrows(IllegalArgumentException.class, () -> BeanIndexMain.assembleRuntimeLeios(opts));
  }

  @Test
  void leiosDefaultRocksDbStoreRequiresDirectory() {
    Map<String, String> opts = new HashMap<>();
    opts.put("--leios", "");

    IllegalArgumentException ex =
        assertThrows(IllegalArgumentException.class, () -> BeanIndexMain.assembleRuntimeLeios(opts));

    assertEquals("--leios-store=rocksdb requires --leios-dir=<dir>", ex.getMessage());
  }

  @Test
  void leiosRuntimeRejectsUnknownStore() {
    Map<String, String> opts = new HashMap<>();
    opts.put("--leios", "");
    opts.put("--leios-store", "sqlite");

    IllegalArgumentException ex =
        assertThrows(IllegalArgumentException.class, () -> BeanIndexMain.assembleRuntimeLeios(opts));

    assertEquals("unsupported --leios-store=sqlite", ex.getMessage());
  }

  @Test
  void leiosRuntimeRejectsNegativeRetentionWithoutRelay() {
    Map<String, String> opts = new HashMap<>();
    opts.put("--leios", "");
    opts.put("--leios-store", "memory");
    opts.put("--leios-retention-slots", "-1");

    IllegalArgumentException ex =
        assertThrows(IllegalArgumentException.class, () -> BeanIndexMain.assembleRuntimeLeios(opts));

    assertEquals("--leios-retention-slots must be non-negative: -1", ex.getMessage());
  }

  @Test
  void leiosRuntimeSupportsRocksDbStore(@TempDir Path dir) throws Exception {
    Map<String, String> opts = new HashMap<>();
    opts.put("--leios", "");
    opts.put("--leios-store", "rocksdb");
    opts.put("--leios-dir", dir.toString());

    try (BeanIndexMain.RuntimeLeios runtime = BeanIndexMain.assembleRuntimeLeios(opts)) {
      assertTrue(runtime.enabled());
      assertTrue(runtime.index() instanceof RocksDbLeiosIndex);
      assertTrue(runtime.describe().contains("rocksdb(schema=1)"));
    }
  }

  @Test
  void leiosRuntimeStartsFollowerExplicitlyAndClosesBeforeStore() throws Exception {
    List<String> events = new ArrayList<>();
    RecordingFollower follower = new RecordingFollower(events);
    RecordingLeiosIndex index = new RecordingLeiosIndex(events);
    AutoCloseable projection = () -> events.add("projection-close");
    BeanIndexMain.RuntimeLeios runtime =
        new BeanIndexMain.RuntimeLeios(
            index, "memory", null, 42, "relay.example", 3001, 99, follower, projection);

    assertTrue(runtime.enabled());
    assertTrue(runtime.followerConfigured());
    assertTrue(events.isEmpty(), "constructing runtime must not start the follower");

    runtime.startFollower();
    runtime.close();
    runtime.close();

    assertEquals(
        List.of("follower-start", "follower-close", "projection-close", "index-close"),
        events);
  }

  @Test
  void leiosRuntimeCloseBeforeStartStillClosesFollowerProjectionAndStoreOnce() throws Exception {
    List<String> events = new ArrayList<>();
    RecordingFollower follower = new RecordingFollower(events);
    RecordingLeiosIndex index = new RecordingLeiosIndex(events);
    AutoCloseable projection = () -> events.add("projection-close");
    BeanIndexMain.RuntimeLeios runtime =
        new BeanIndexMain.RuntimeLeios(
            index, "memory", null, 0, "relay.example", 3001, 99, follower, projection);

    runtime.close();
    runtime.close();

    assertEquals(List.of("follower-close", "projection-close", "index-close"), events);
  }

  private static final class RecordingFollower implements LeiosFollower {
    private final List<String> events;

    RecordingFollower(List<String> events) {
      this.events = events;
    }

    @Override
    public void start() {
      events.add("follower-start");
    }

    @Override
    public void close() {
      events.add("follower-close");
    }
  }

  private static final class RecordingLeiosIndex implements LeiosIndex {
    private final List<String> events;

    RecordingLeiosIndex(List<String> events) {
      this.events = events;
    }

    @Override
    public void putEb(LeiosEb eb) {}

    @Override
    public void putVotes(Collection<LeiosVote> votes) {}

    @Override
    public void putEbTxs(LeiosEbTxRefs txRefs) {}

    @Override
    public void putDecodeRate(LeiosDecodeRate decodeRate) {}

    @Override
    public void putRbCert(LeiosRbCert cert) {}

    @Override
    public void updateFollowerStatus(LeiosFollowerStatus status) {}

    @Override
    public void rollbackTo(IndexPoint target) {}

    @Override
    public void rollbackToOrigin() {}

    @Override
    public void pruneBeforeSlot(long slot) {}

    @Override
    public Optional<LeiosEb> ebByHash(byte[] ebHash) {
      return Optional.empty();
    }

    @Override
    public List<LeiosEb> ebsAtSlot(long slot) {
      return List.of();
    }

    @Override
    public List<LeiosEb> ebsInRange(long fromSlot, long toSlot) {
      return List.of();
    }

    @Override
    public List<LeiosVote> votesByEb(byte[] ebHash) {
      return List.of();
    }

    @Override
    public List<VoterParticipation> voterParticipation(long fromSlot, long toSlot) {
      return List.of();
    }

    @Override
    public Optional<LeiosEbTxRefs> ebTxRefs(byte[] ebHash) {
      return Optional.empty();
    }

    @Override
    public Optional<LeiosDecodeRate> decodeRate(byte[] ebHash) {
      return Optional.empty();
    }

    @Override
    public Optional<LeiosRbCert> rbCertByBlockHash(byte[] blockHash) {
      return Optional.empty();
    }

    @Override
    public List<LeiosRbCert> rbCertsInRange(long fromSlot, long toSlot) {
      return List.of();
    }

    @Override
    public LeiosStats stats() {
      return new LeiosStats(0, 0, 0, 0, 0, 0);
    }

    @Override
    public LeiosFollowerStatus followerStatus() {
      return LeiosFollowerStatus.DISABLED;
    }

    @Override
    public void close() {
      events.add("index-close");
    }
  }
}
