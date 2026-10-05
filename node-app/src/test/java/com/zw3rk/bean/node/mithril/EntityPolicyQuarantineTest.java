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

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * S2c: a corrupt policy file is quarantined and never fails boot; S2e: every non-MSD kind then
 * starts disabled (fail closed) until the operator re-enables it.
 */
final class EntityPolicyQuarantineTest {

  @TempDir Path tmp;

  @Test
  void aCorruptStateFileIsQuarantinedAndEveryNonMsdKindStartsDisabled() throws IOException {
    Path dir = tmp.resolve("policy");
    Files.createDirectories(dir);
    String good = SignedEntityKind.CARDANO_DATABASE.wireTag() + " true MANUAL 0 0 ";
    Files.write(
        dir.resolve("state.log"), (good + "\nnot a row at all\n").getBytes(StandardCharsets.UTF_8));

    EntityPolicy policy = new EntityPolicy(new FileBeaconLedger(tmp.resolve("ledger")), dir);

    for (SignedEntityKind kind : SignedEntityKind.values()) {
      assertEquals(
          kind == SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION,
          policy.isEnabled(kind),
          kind + ": only MSD, which cannot be disabled, stays enabled");
    }
    try (Stream<Path> s = Files.list(dir)) {
      assertEquals(
          1, s.filter(p -> p.getFileName().toString().startsWith("state.log.corrupt-")).count());
    }
  }

  @Test
  void aBadNumberAlsoQuarantines() throws IOException {
    Path dir = tmp.resolve("policy2");
    Files.createDirectories(dir);
    Files.write(
        dir.resolve("state.log"),
        (SignedEntityKind.CARDANO_DATABASE.wireTag() + " false NONE xx 0 \n")
            .getBytes(StandardCharsets.UTF_8));

    new EntityPolicy(new FileBeaconLedger(tmp.resolve("ledger2")), dir);

    try (Stream<Path> s = Files.list(dir)) {
      assertEquals(
          1, s.filter(p -> p.getFileName().toString().startsWith("state.log.corrupt-")).count());
    }
  }
}
