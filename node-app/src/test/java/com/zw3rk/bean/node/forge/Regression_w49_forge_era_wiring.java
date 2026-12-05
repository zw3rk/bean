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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The era sources reach the loop through {@link ProducerService#installEraSources}: with an
 * explicit {@code --protocol-major 12} stamp (which bypasses the from-genesis supplier) and a
 * Conway birth schedule, the spec's ledger major still decides the forged era.
 */
final class Regression_w49_forge_era_wiring {

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static ForgeLoop loop(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, Sum6Kes.verificationKey(kes), 0, 0);
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(db, vrf, coldVkey, opcert, kes, 129_600, 12, 0);
  }

  private static ProducerService.PoolProducerSpec spec(
      java.util.function.IntSupplier stamp, java.util.function.IntSupplier ledger) {
    return new ProducerService.PoolProducerSpec(
        null, null, null, null, 0, 0, 12, null, 0, 0, null, null, null, null, null, null, null,
        stamp, null, null, null, null, Optional.of(Era.CONWAY), ledger);
  }

  private static int arm(byte[] cardanoBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(cardanoBlock));
    r.readArrayHeader();
    return (int) r.readUInt();
  }

  @Test
  void specLedgerMajorReachesTheLoop(@TempDir Path dir) throws IOException {
    ForgeLoop loop = loop(dir);
    ProducerService.installEraSources(loop, spec(() -> 12, () -> 12));
    assertEquals(12, loop.ledgerMajorSuppliedForEra());
  }

  @Test
  void overrideStampWithLedgerPv12ForgesDijkstraThroughTheWiring(@TempDir Path dir)
      throws IOException {
    ForgeLoop loop = loop(dir);
    ProducerService.installEraSources(loop, spec(() -> 12, () -> 12));
    Ratio one = Ratio.of(1, 1);
    assertTrue(loop.forgeSlot(12_345L, bytes(4, 32), one, one).isPresent());
    assertEquals(8, arm(loop.chainDb().tip().orElseThrow().body()));
  }

  @Test
  void ledgerPv11KeepsConwayThroughTheWiring(@TempDir Path dir) throws IOException {
    ForgeLoop loop = loop(dir);
    ProducerService.installEraSources(loop, spec(() -> 12, () -> 11));
    Ratio one = Ratio.of(1, 1);
    assertTrue(loop.forgeSlot(12_345L, bytes(4, 32), one, one).isPresent());
    assertEquals(7, arm(loop.chainDb().tip().orElseThrow().body()));
  }

  @Test
  void unmappedLedgerMajorRefusesWithABirthEra(@TempDir Path dir) throws IOException {
    ForgeLoop loop = loop(dir);
    ProducerService.installEraSources(loop, spec(() -> 12, () -> 13));
    Ratio one = Ratio.of(1, 1);
    assertTrue(loop.forgeSlot(12_345L, bytes(4, 32), one, one).isEmpty());
    assertTrue(loop.chainDb().tip().isEmpty());
  }
}
