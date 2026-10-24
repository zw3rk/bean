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

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.DijkstraCertificateSlots;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationRule;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * LF2, step 5 (gate G4 of the Leios flag): the boot arms the Leios generation, the BLS round trip
 * and the Dijkstra transaction-level projection only under {@code --leios}, and without it a tag-19
 * certificate is never admitted unverified.
 *
 * <p>The rule the flag follows: the stock node runs the Dijkstra era only under {@code
 * ExperimentalHardForksEnabled} (cardano-node 11.0.1 {@code
 * cardano-node/src/Cardano/Node/Protocol/Cardano.hs:183-185}, major 12 only with it); the era
 * windows are the same in both ledger trees, Conway 9..11 and Dijkstra 12..12 (cardano-ledger
 * {@code a8202cd7f3} {@code
 * libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:127-141}, {@code
 * cardano-ledger-conway-1.22.1.0} {@code :126-140}). A Conway node has no tag-19 certificate at
 * all: {@code decodeRecordSum "ConwayTxCert"} stops at tag 18 and refuses the rest with {@code
 * invalidKey} ({@code eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:719-726, 728-764} at
 * {@code a8202cd7f3}; {@code :647-654, 656-692} at 1.22.1.0).
 *
 * <p>Runs in the boot-harness JVM: {@link BootConfigStage#resolve} arms process-wide latches.
 */
final class Lf2BootArmingBootHarnessTest {

  @TempDir Path dir;

  @BeforeEach
  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
    TxLevelProjection.resetForTesting();
    LeiosKeyRegistrationRule.resetForTesting();
    DijkstraCertificateSlots.resetForTesting();
  }

  /**
   * (−) Without {@code --leios}, beside a dijkstra-genesis that declares a retired generation: no
   * generation is armed (every reader falls back to NONE, not a Leios generation), the level
   * projection is Conway's, no BLS backend is touched, and a tag-19 certificate with a valid proof
   * is refused, not admitted unverified.
   */
  @Test
  void withoutLeiosTheBootArmsNothingOfTheDijkstraEraAndRefusesTag19() throws Exception {
    BootConfigStage.resolve(args(false));

    assertSame(
        LeiosPrototype.NONE,
        LeiosPrototype.active(),
        "the retired genesis beside the shelley genesis must not arm a generation without --leios");
    assertSame(
        TxLevelProjection.CONWAY,
        TxLevelProjection.active(),
        "the Dijkstra level projection must not be armed without --leios");
    assertNull(
        DijkstraCertificateSlots.installed(),
        "the BLS point check (and its round trip) belongs to --leios");
    LeiosKeyRegistrationRule.PossessionProofVerifier verifier =
        LeiosKeyRegistrationRule.installed();
    assertNotNull(verifier, "a tag-19 certificate must meet a verdict, never no verifier");
    BigInteger sk = BlsVote.secretKeyFromIetfKeygen(new byte[32]);
    byte[] pk = BlsVote.publicKey(sk);
    byte[] pop = BlsVote.possessionProof(sk, BlsVote.PopDst.POP_SUITE);
    ValidationException refused =
        assertThrows(ValidationException.class, () -> verifier.verifies(pk, pop));
    assertTrue(refused.getMessage().contains("--leios"), refused.getMessage());
  }

  /** (+) With {@code --leios} the boot arms the W42 generation the genesis declares. */
  @Test
  void withLeiosTheBootArmsTheGenesisGenerationTheBlsVerifierAndTheDijkstraProjection()
      throws Exception {
    BootConfigStage.resolve(args(true));

    assertSame(LeiosPrototype.W42, LeiosPrototype.active(), "the genesis decides the generation");
    assertSame(DijkstraTxLevels.INSTANCE, TxLevelProjection.active());
    assertNotNull(DijkstraCertificateSlots.installed());
    BigInteger sk = BlsVote.secretKeyFromIetfKeygen(new byte[32]);
    byte[] pk = BlsVote.publicKey(sk);
    byte[] pop = BlsVote.possessionProof(sk, BlsVote.PopDst.POP_SUITE);
    assertTrue(
        LeiosKeyRegistrationRule.installed().verifies(pk, pop),
        "the w42 proof verifies under the installed BLS verifier");
  }

  private String[] args(boolean leios) throws IOException {
    Path genesis = copy("/genesis/leios-164-shelley-genesis.json", "shelley-genesis.json");
    copy("/genesis/synthetic-dijkstra-genesis-w41.json", "dijkstra-genesis.json");
    List<String> a =
        new ArrayList<>(
            List.of(
                "--network",
                "leios",
                "--db-dir",
                dir.resolve("db").toString(),
                "--socket",
                dir.resolve("node.socket").toString(),
                "--shelley-genesis",
                genesis.toString(),
                "--peers",
                "127.0.0.1:3001"));
    if (leios) {
      a.add("--leios");
    }
    return a.toArray(String[]::new);
  }

  private Path copy(String resource, String name) throws IOException {
    Path target = dir.resolve(name);
    try (InputStream in = Lf2BootArmingBootHarnessTest.class.getResourceAsStream(resource)) {
      Files.write(target, in.readAllBytes());
    }
    return target;
  }
}
