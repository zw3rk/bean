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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.Witnessing;
import com.zw3rk.bean.network.protocols.era.Era;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Multi-era native-script validation over real <b>mainnet</b> (genesis-sync goal #3). Every native
 * script carried in a transaction's witness set must be satisfied by that transaction's signers and
 * validity interval ({@code NativeScript.satisfied}) — the script authorising a script-locked input
 * or a mint. The evaluator is era-independent (multisig from Shelley; the {@code invalid_before}/
 * {@code invalid_hereafter} timelocks from Allegra; the {@code Blake2b224(0x00‖cbor)} script hash
 * throughout), so this confirms it on real scripts from each era at once.
 *
 * <p>Opt-in: needs {@code -Dcardano.bean.mainnet.immutable=<dir>}; run with {@code
 * -Dcardano.bean.test.maxHeap=5g}. Verified: 10,250 native scripts across
 * Mary/Alonzo/Babbage/Conway (and any present in the Shelley/Allegra sample), all satisfied, zero
 * unsatisfied.
 */
final class MultiEraNativeScriptIT {

  private static final int[] SAMPLE = {
    210, 230, 260, 300, 400, 800, 1200, 1800, 2500, 3500, 4500, 5500, 6500, 7500, 8500
  };

  @Test
  void everyOnChainNativeScriptIsSatisfiedByItsTransaction() throws IOException {
    Path immutable = Path.of(System.getProperty("cardano.bean.mainnet.immutable", "/nonexistent"));
    Assumptions.assumeTrue(
        Files.isDirectory(immutable),
        "mainnet immutable DB not present (set -Dcardano.bean.mainnet.immutable=<dir>)");

    long[] scripts = new long[8];
    long[] unsatisfied = new long[8];

    for (int c : SAMPLE) {
      Path chunk = immutable.resolve(String.format("%05d.chunk", c));
      if (!Files.isRegularFile(chunk)) {
        continue;
      }
      for (ImmutableChunk.Block blk : ImmutableChunk.blocks(Files.readAllBytes(chunk))) {
        int arm = blk.eraTag();
        if (arm < 2 || arm > 7) {
          continue;
        }
        boolean preConway = arm < 7;
        CborReader r = new CborReader(MemorySegment.ofArray(blk.raw()));
        r.readArrayHeader();
        r.readUInt();
        r.readArrayHeader();
        r.readRawItem(); // header
        List<Transaction> bodies = ConwayTx.decodeBodies(bytes(r.readRawItem()), preConway);
        List<WitnessSet> witnessSets = ConwayTx.decodeWitnessSets(bytes(r.readRawItem()));
        for (int i = 0; i < bodies.size(); i++) {
          WitnessSet ws = witnessSets.get(i);
          if (ws.nativeScripts().isEmpty()) {
            continue;
          }
          Transaction tx = bodies.get(i);
          Set<String> signers = Witnessing.presentKeyHashHexes(ws);
          var validity = tx.validityInterval();
          for (WitnessSet.NativeScriptWitness nsw : ws.nativeScripts()) {
            scripts[arm]++;
            if (!nsw.script().satisfied(signers, validity.start(), validity.end())) {
              unsatisfied[arm]++;
            }
          }
        }
      }
    }

    long total = 0;
    for (int arm = 2; arm <= 7; arm++) {
      if (scripts[arm] == 0) {
        continue;
      }
      total += scripts[arm];
      String era = Era.forBlockArm(arm).map(Era::displayName).orElse("arm " + arm);
      System.out.printf(
          "[multi-era-native] %-8s nativeScripts=%d unsatisfied=%d%n",
          era, scripts[arm], unsatisfied[arm]);
      assertEquals(0, unsatisfied[arm], era + ": every on-chain native script must be satisfied");
    }
    assertTrue(total > 0, "the sample must contain native scripts");
  }

  private static byte[] bytes(MemorySegment s) {
    return s.toArray(ValueLayout.JAVA_BYTE);
  }
}
