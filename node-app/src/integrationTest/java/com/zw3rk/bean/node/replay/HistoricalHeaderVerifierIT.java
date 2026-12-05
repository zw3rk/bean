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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.EpochBoundaries;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/** Real immutable-chunk verification for Preview's supported Alonzo epoch-zero slice. */
final class HistoricalHeaderVerifierIT {
  @Test
  void verifiesThePeerCapturedEpochZeroPrefixAndStopsAtItsParentBoundary() throws Exception {
    Path immutable =
        Path.of(
            System.getProperty("cardano.bean.preview.immutable", "db/preview/db/immutable"));
    Path shelley =
        Path.of(
            System.getProperty(
                "cardano.bean.preview.shelley", "config/preview/shelley-genesis.json"));
    Assumptions.assumeTrue(Files.isDirectory(immutable), "missing Preview chunks: " + immutable);
    Assumptions.assumeTrue(Files.isRegularFile(shelley), "missing Preview Shelley genesis: " + shelley);

    byte[] genesisBytes = Files.readAllBytes(shelley);
    ShelleyGenesis genesis =
        ShelleyGenesis.parse(new String(genesisBytes, StandardCharsets.UTF_8));
    HistoricalHeaderVerifier verifier =
        new HistoricalHeaderVerifier(
            genesisBytes, EpochBoundaries.uniform(genesis.epochLength()));
    Map<String, Long> counters = new HashMap<>();
    AtomicReference<HistoricalHeaderVerifier.HeaderRequest> currentRequest =
        new AtomicReference<>();
    HistoricalHeaderVerifier.EpochInputsProvider epochZeroInputs =
        request -> {
          currentRequest.set(request);
          Long previous = counters.get(request.issuerKeyHash());
          return Optional.of(
              new HistoricalHeaderVerifier.EpochInputs(
                  request.epoch(),
                  request.eraTag(),
                  genesis.decentralisationRatio(),
                  genesis.activeSlotCoeffRatio(),
                  true,
                  genesis.genDelegs(),
                  false,
                  Optional.empty(),
                  true,
                  previous == null ? OptionalLong.empty() : OptionalLong.of(previous)));
        };

    long verified = 0;
    for (int chunkNo = 0; chunkNo < 20; chunkNo++) {
      Path chunk = immutable.resolve(String.format("%05d.chunk", chunkNo));
      Assumptions.assumeTrue(Files.isRegularFile(chunk), "missing settled chunk " + chunkNo);
      for (ImmutableChunk.Block block : ImmutableChunk.blocks(Files.readAllBytes(chunk))) {
        HistoricalHeaderVerifier.Result result = verifier.verify(block, epochZeroInputs);
        assertTrue(
            result.accepted(),
            "candidate rejected at chunk " + chunkNo + ": " + result.failure() + " " + result.detail());
        HistoricalHeaderVerifier.HeaderRequest request = currentRequest.get();
        counters.put(request.issuerKeyHash(), request.opcertCounter());
        verified++;
      }
    }

    assertEquals(4_320, verified, "the captured prefix contains twenty 216-block chunks");
    assertEquals(4_319, verifier.parent().orElseThrow().blockNo());
    assertEquals(86_380, verifier.parent().orElseThrow().slot());

    byte[] boundary = Files.readAllBytes(immutable.resolve("00020.chunk"));
    ImmutableChunk.Block firstNextEpoch = ImmutableChunk.blocks(boundary).getFirst();
    HistoricalHeaderVerifier.Result missingContext =
        verifier.verify(firstNextEpoch, request -> Optional.empty());
    assertFalse(missingContext.accepted());
    assertEquals(HistoricalHeaderVerifier.Failure.MISSING_EPOCH_CONTEXT, missingContext.failure());
    assertEquals(4_319, verifier.parent().orElseThrow().blockNo(), "rejection leaves parent unchanged");
  }

  @Test
  void rejectsParentEraMismatchAndUnlookedUpOpcertCounter() throws Exception {
    Path immutable =
        Path.of(System.getProperty("cardano.bean.preview.immutable", "db/preview/db/immutable"));
    Path shelley =
        Path.of(
            System.getProperty(
                "cardano.bean.preview.shelley", "config/preview/shelley-genesis.json"));
    Assumptions.assumeTrue(Files.isDirectory(immutable), "missing Preview chunks: " + immutable);
    Assumptions.assumeTrue(Files.isRegularFile(shelley), "missing Preview Shelley genesis: " + shelley);

    byte[] rawGenesis = Files.readAllBytes(shelley);
    ShelleyGenesis genesis =
        ShelleyGenesis.parse(new String(rawGenesis, StandardCharsets.UTF_8));
    ImmutableChunk.Block first =
        ImmutableChunk.blocks(Files.readAllBytes(immutable.resolve("00000.chunk"))).getFirst();
    HistoricalHeaderVerifier verifier =
        new HistoricalHeaderVerifier(
            rawGenesis, EpochBoundaries.uniform(genesis.epochLength()));
    var eraMismatch =
        verifier.verify(
            first,
            request ->
                Optional.of(
                    new HistoricalHeaderVerifier.EpochInputs(
                        request.epoch(),
                        6,
                        genesis.decentralisationRatio(),
                        genesis.activeSlotCoeffRatio(),
                        true,
                        genesis.genDelegs(),
                        false,
                        Optional.empty(),
                        true,
                        OptionalLong.empty())));
    assertEquals(HistoricalHeaderVerifier.Failure.ERA_CONTEXT_MISMATCH, eraMismatch.failure());

    var counterMissing =
        verifier.verify(
            first,
            request ->
                Optional.of(
                    new HistoricalHeaderVerifier.EpochInputs(
                        request.epoch(),
                        request.eraTag(),
                        genesis.decentralisationRatio(),
                        genesis.activeSlotCoeffRatio(),
                        true,
                        genesis.genDelegs(),
                        false,
                        Optional.empty(),
                        false,
                        OptionalLong.empty())));
    assertEquals(
        HistoricalHeaderVerifier.Failure.MISSING_OPCERT_COUNTER_STATE, counterMissing.failure());
    assertTrue(verifier.parent().isEmpty(), "refused candidate must not mutate parent state");
  }
}
