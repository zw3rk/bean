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

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * A 404 from protocol-configuration falls back to the /epoch-settings value, and says so: once per
 * epoch at WARNING (SeedPartsProvider: never a silent fallback).
 */
final class ProtocolConfigurationFallbackLogTest {

  private static final long EPOCH = 700;
  private static final String MARK = "no protocol-configuration";
  private static final SignerAggregatorClient.ProtocolParams LEGACY =
      new SignerAggregatorClient.ProtocolParams(1, 8, 0.9);

  @TempDir Path dir;

  private static String captured(Runnable body) {
    PrintStream oldOut = System.out;
    PrintStream oldErr = System.err;
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    PrintStream capture = new PrintStream(buf, true, StandardCharsets.UTF_8);
    System.setOut(capture);
    System.setErr(capture);
    try {
      body.run();
    } finally {
      System.setOut(oldOut);
      System.setErr(oldErr);
    }
    return buf.toString(StandardCharsets.UTF_8);
  }

  private static long occurrences(String text, String needle) {
    return text.lines().filter(l -> l.contains(needle)).count();
  }

  @Test
  void theLotteryFallbackIsLoggedOncePerEpoch() {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    h.aggregator.configurationKnown = false;
    long[] now = {0};
    LotteryParamsSource lottery =
        new LotteryParamsSource(new SeedPartsProvider(h.aggregator), () -> now[0]);

    String out =
        captured(
            () -> {
              for (int i = 0; i < 3; i++) {
                lottery.forEpoch(EPOCH, LEGACY);
                now[0] += LotteryParamsSource.RETRY_NANOS + 1; // every call re-asks
              }
              lottery.forEpoch(EPOCH + 1, LEGACY);
            });

    assertEquals(2, occurrences(out, MARK), out); // one per epoch, not one per re-ask
  }

  private static final class Agg implements SignerAggregatorClient {
    final String vkHex;

    Agg(String vkHex) {
      this.vkHex = vkHex;
    }

    @Override
    public EpochSettings epochSettings() {
      return new EpochSettings(
          EPOCH, LEGACY, List.of(), List.of(new SignerEntry("pool1xxxx", vkHex)));
    }

    @Override
    public AggregatorFeatures features() {
      throw new UnsupportedOperationException();
    }

    @Override
    public void registerSigner(String jsonBody) {}

    @Override
    public SignatureOutcome registerSignatures(String jsonBody) {
      throw new UnsupportedOperationException();
    }

    @Override
    public RegistrationRound registeredSigners(long epoch) {
      return new RegistrationRound(epoch, epoch + 2, List.of(new Registration("pool1xxxx", 700L)));
    }

    @Override
    public Optional<ProtocolConfiguration> protocolConfiguration(long epoch) {
      return Optional.empty();
    }
  }

  @Test
  void theSeedPartFallbackIsLoggedOncePerEpoch() {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    long label = MithrilSignerLoop.signingKeyLabel(EPOCH + 1);
    String vkHex =
        MithrilSignerWire.verificationKeyHex(
            h.custody.verificationKey(label),
            MithrilBls.proofOfPossession(h.custody.blsSecretKey(label)));
    LiveSignerContext context =
        new LiveSignerContext(
            null, new Agg(vkHex), null, ImmutableChunkInfo.forNetwork("mainnet"), () -> 0L, "00");

    String out =
        captured(
            () -> {
              for (int i = 0; i < 3; i++) {
                context.openMithrilStakeDistributionMessage(EPOCH);
              }
            });

    assertEquals(1, occurrences(out, MARK), out);
  }
}
