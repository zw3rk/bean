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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Which epoch's signing config {@link CtxMessageBuilder} requests (plan M2/M9: {@code
 * security_parameter}/{@code step} from {@code protocolConfiguration(E-1)}). Real mainnet data
 * cannot tell {@code E-1} from {@code E} (epochs 658-660 all have security_parameter=100, step=30),
 * so this fake returns a DIFFERENT config per epoch and records every requested epoch.
 */
final class CtxMessageBuilderSigningConfigEpochTest {

  private static final long TIP = 1030;

  /**
   * Epoch 658 -> step 30, 659 -> step 45, anything else -> step 60 (all security_parameter 100).
   */
  private static final class RecordingAggregator implements SignerAggregatorClient {
    final List<Long> requested = new ArrayList<>();

    @Override
    public Optional<ProtocolConfiguration> protocolConfiguration(long epoch) {
      requested.add(epoch);
      long step = epoch == 658 ? 30 : epoch == 659 ? 45 : 60;
      return Optional.of(
          new ProtocolConfiguration(
              new ProtocolParams(0, 0, 0),
              Optional.of(new ProtocolConfiguration.SigningConfig(100, step)),
              Optional.empty(),
              List.of("CardanoTransactions")));
    }

    @Override
    public EpochSettings epochSettings() {
      throw new UnsupportedOperationException();
    }

    @Override
    public AggregatorFeatures features() {
      throw new UnsupportedOperationException();
    }

    @Override
    public void registerSigner(String jsonBody) {
      throw new UnsupportedOperationException();
    }

    @Override
    public SignatureOutcome registerSignatures(String jsonBody) {
      throw new UnsupportedOperationException();
    }

    @Override
    public RegistrationRound registeredSigners(long epoch) {
      throw new UnsupportedOperationException();
    }
  }

  private static long bn(Optional<Beacon> beacon) {
    return ((Beacon.CardanoTransactions) beacon.orElseThrow()).blockNumber();
  }

  @Test
  void epochENeedsTheSigningConfigOfEpochEMinusOneAndTheCacheFollowsTheEpoch(@TempDir Path dir)
      throws IOException {
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2000);
    try {
      RecordingAggregator aggregator = new RecordingAggregator();
      CtxMessageBuilder builder =
          new CtxMessageBuilder(chainDb, TxRangeRootStore.unavailable(), aggregator);

      // (a) TimePoint(659) requests exactly epoch 658: step 30 -> floor(930/30)*30-1 = 929.
      Optional<Beacon> first = builder.beaconFor(new TimePoint(659, 9233, Optional.of(TIP)));
      assertEquals(List.of(658L), aggregator.requested);
      assertEquals(929L, bn(first));
      builder.beaconFor(new TimePoint(659, 9233, Optional.of(TIP)));
      assertEquals(List.of(658L), aggregator.requested, "same epoch: served from the cache");

      // (b) TimePoint(660) requests epoch 659 exactly once; step 45 -> floor(930/45)*45-1 = 899.
      Optional<Beacon> second = builder.beaconFor(new TimePoint(660, 9240, Optional.of(TIP)));
      assertEquals(List.of(658L, 659L), aggregator.requested);
      assertEquals(899L, bn(second), "a stale cache would still say 929");
      builder.beaconFor(new TimePoint(660, 9240, Optional.of(TIP)));
      assertEquals(List.of(658L, 659L), aggregator.requested, "refreshed once, then cached");
    } finally {
      chainDb.close();
    }
  }

  // AD56: epoch 0 saturates to epoch 0 (never /protocol-configuration/-1) and still builds a beacon.
  @Test
  void ad56EpochZeroRequestsEpochZeroNotMinusOne(@TempDir Path dir) throws IOException {
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2000);
    try {
      RecordingAggregator aggregator = new RecordingAggregator();
      CtxMessageBuilder builder =
          new CtxMessageBuilder(chainDb, TxRangeRootStore.unavailable(), aggregator);
      Optional<Beacon> beacon = builder.beaconFor(new TimePoint(0, 9233, Optional.of(TIP)));
      assertEquals(List.of(0L), aggregator.requested);
      assertEquals(true, beacon.isPresent(), "epoch 0 builds a CTx beacon");
      // (+) a normal epoch still requests E-1
      builder.beaconFor(new TimePoint(659, 9233, Optional.of(TIP)));
      assertEquals(List.of(0L, 658L), aggregator.requested);
    } finally {
      chainDb.close();
    }
  }
}
