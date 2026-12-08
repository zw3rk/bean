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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.node.mithril.MithrilEntityFlags.Mode;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Phase 4 wiring ({@code lode/plan/2026-12-05-mithril-additive-signing.md} §3.3): {@code
 * MithrilEntityWiring} backs {@code CardanoDatabase} with the certified {@link
 * CardanoDatabaseFrontier} whenever one is bootstrapped (both {@code full} and {@code additive}),
 * refuses to sign from an empty cache in {@code additive} (fail closed — a pruned node holds no
 * genesis history and must never silently sign a partial tree), and keeps the from-genesis {@link
 * FileImmutableDigestCache} path in {@code full}.
 */
final class CardanoDatabaseFrontierWiringTest {

  @TempDir Path dir;

  private static final int MAGIC = 764_824_073;

  private MithrilEntityWiring.Inputs inputs(
      EntityRuntimeHarness h,
      MithrilEntityFlags flags,
      Path mithrilDir,
      ImmutableDb imm,
      MithrilMode mode) {
    return new MithrilEntityWiring.Inputs(
        flags,
        h.aggregator,
        new EntityRuntimeHarness.FixedObserver(),
        h.custody,
        h.context(),
        new LotteryParamsSource(new SeedPartsProvider(h.aggregator)),
        e -> true,
        null,
        null,
        imm,
        ImmutableChunkInfo.forNetwork("mainnet"),
        764_824_073L,
        mithrilDir,
        true,
        mode);
  }

  private static ImmutableDigestCache.Trio trio(long chunk) {
    try {
      MessageDigest sha = MessageDigest.getInstance("SHA-256");
      return new ImmutableDigestCache.Trio(
          sha.digest(("w-cdb-chunk-" + chunk).getBytes(StandardCharsets.UTF_8)),
          sha.digest(("w-cdb-primary-" + chunk).getBytes(StandardCharsets.UTF_8)),
          sha.digest(("w-cdb-secondary-" + chunk).getBytes(StandardCharsets.UTF_8)));
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  @Test
  void additiveWithoutFrontierLeavesCdbUnavailableAndCreatesNothing() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir.resolve("h"));
    Path mithril = dir.resolve("mithril");
    MithrilEntityFlags flags = new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.SIGN, Mode.OFF);
    try (ImmutableDb imm = new ImmutableDb(dir.resolve("imm"))) {
      Optional<MithrilEntityRuntime> built =
          MithrilEntityWiring.build(inputs(h, flags, mithril, imm, MithrilMode.ADDITIVE));

      assertTrue(built.isPresent(), "the refused entity only costs itself, never the boot");
      assertEquals(
          MithrilSignerLoop.TickOutcome.CARDANO_DATABASE_UNAVAILABLE,
          built.get().run(true),
          "additive with no certified frontier signs no CardanoDatabase");
      assertFalse(
          mithril.resolve("cdb-digests.bin").toFile().exists(),
          "fail closed means no empty from-genesis cache is started either");
      assertFalse(CardanoDatabaseFrontier.exists(mithril));
      built.get().close();
    }
  }

  @Test
  void additiveWithFrontierWiresCdbOffTheFrontier() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir.resolve("h"));
    Path mithril = dir.resolve("mithril");
    List<MithrilMmr.Peak> base =
        MithrilMmr.appendLeaves(List.of(), leavesUpTo(5));
    CardanoDatabaseFrontier seeded =
        CardanoDatabaseFrontier.bootstrap(mithril, MAGIC, 5, base);
    for (long c = 5; c < 10; c++) {
      seeded.append(c, trio(c));
    }
    seeded.close();

    MithrilEntityFlags flags = new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.SHADOW, Mode.OFF);
    try (ImmutableDb imm = new ImmutableDb(dir.resolve("imm"))) {
      Optional<MithrilEntityRuntime> built =
          MithrilEntityWiring.build(inputs(h, flags, mithril, imm, MithrilMode.ADDITIVE));

      assertTrue(built.isPresent());
      assertEquals(
          MithrilSignerLoop.TickOutcome.NO_OPEN_MESSAGE,
          built.get().run(true),
          "the frontier is wired (SHADOW finds no sealed artifact to compare, it does not"
              + " report UNAVAILABLE)");
      assertFalse(
          mithril.resolve("cdb-digests.bin").toFile().exists(),
          "the frontier backs CardanoDatabase — the from-genesis file cache is never opened");
      built.get().close();
    }
  }

  @Test
  void fullWithoutFrontierKeepsTheFromGenesisCache() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir.resolve("h"));
    Path mithril = dir.resolve("mithril");
    MithrilEntityFlags flags = new MithrilEntityFlags(Mode.SIGN, Mode.OFF, Mode.SHADOW, Mode.OFF);
    try (ImmutableDb imm = new ImmutableDb(dir.resolve("imm"));
        ChainDb chain = new ChainDb(imm, 2000)) {
      Optional<MithrilEntityRuntime> built =
          MithrilEntityWiring.build(
              new MithrilEntityWiring.Inputs(
                  flags,
                  h.aggregator,
                  new EntityRuntimeHarness.FixedObserver(),
                  h.custody,
                  h.context(),
                  new LotteryParamsSource(new SeedPartsProvider(h.aggregator)),
                  e -> true,
                  chain,
                  null,
                  imm,
                  ImmutableChunkInfo.forNetwork("mainnet"),
                  764_824_073L,
                  mithril,
                  true,
                  MithrilMode.FULL));

      assertTrue(built.isPresent());
      built.get().run(true);
      assertTrue(
          mithril.resolve("cdb-digests.bin").toFile().exists(),
          "full with no frontier still opens the from-genesis digest cache");
      built.get().close();
    }
  }

  @Test
  void sigmaOnlyCreatesNoCardanoDatabaseState() throws IOException {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir.resolve("h"));
    Path mithril = dir.resolve("mithril");
    // The sigma-only entity set: both stake distributions, neither history-backed entity.
    MithrilEntityFlags flags = new MithrilEntityFlags(Mode.SIGN, Mode.SIGN, Mode.OFF, Mode.OFF);
    try (ImmutableDb imm = new ImmutableDb(dir.resolve("imm"))) {
      Optional<MithrilEntityRuntime> built =
          MithrilEntityWiring.build(inputs(h, flags, mithril, imm, MithrilMode.SIGMA_ONLY));

      assertTrue(built.isPresent());
      built.get().run(true);
      assertFalse(
          mithril.resolve("cdb-digests.bin").toFile().exists(), "0 B extra disk for the cache");
      assertFalse(
          CardanoDatabaseFrontier.exists(mithril), "0 B extra disk for the frontier");
      built.get().close();
    }
  }

  private static List<byte[]> leavesUpTo(int chunks) {
    List<byte[]> leaves = new java.util.ArrayList<>();
    for (long c = 0; c < chunks; c++) {
      leaves.addAll(trio(c).leaves());
    }
    return leaves;
  }
}
