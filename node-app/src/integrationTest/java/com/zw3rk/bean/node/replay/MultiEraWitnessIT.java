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
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.conway.Witnessing;
import com.zw3rk.bean.network.protocols.era.Era;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Multi-era UTXOW witness validation over real <b>mainnet</b> (genesis-sync goal #3): every vkey
 * witness, in every segwit era from Shelley to Conway, is a valid Ed25519 signature over its
 * transaction id.
 *
 * <p>The check is era-independent by construction: a vkey witness signs {@code txId = Blake2b256(tx
 * body)} the same way in all of Shelley/Allegra/Mary/Alonzo/Babbage/Conway. So this computes the tx
 * id from the raw body bytes (no need to fully decode the era-varying body) and decodes the witness
 * set ({@link ConwayTx#decodeWitnessSets}, which is also era-stable), then runs {@link
 * Witnessing#vkeyWitnessesValid}. A single mis-handled era would surface as a witness failure.
 *
 * <p>Block layout is identical across segwit eras: {@code [arm, [header, transaction_bodies,
 * transaction_witness_sets, …]]}, so body segment = index 1, witness segment = index 2 regardless
 * of era — the header (which <em>does</em> vary, TPraos vs Praos) is skipped.
 *
 * <p>Opt-in: needs {@code -Dcardano.bean.mainnet.immutable=<dir>}. The default chunk sample spans
 * all six eras; override with {@code -Dcardano.bean.mainnet.witness.chunks=c0,c1,…}. Verified:
 * 151,477 transactions across Shelley/Allegra/Mary/Alonzo/Babbage/Conway, zero invalid witnesses.
 */
final class MultiEraWitnessIT {

  // A chunk sample that spans every mainnet era (Byron chunks are skipped — Byron witnesses are a
  // wholly different scheme, covered by MainnetByronWitnessIT).
  private static final int[] DEFAULT_SAMPLE = {
    210, 220, 240, 260, 280, 300, 340, 400, 500, 800, 1200, 1800, 2500, 3500, 4500, 5500, 6500,
    7500, 8500
  };

  @Test
  void everySegwitEraVkeyWitnessVerifies() throws IOException {
    Path immutable = Path.of(System.getProperty("cardano.bean.mainnet.immutable", "/nonexistent"));
    Assumptions.assumeTrue(
        Files.isDirectory(immutable),
        "mainnet immutable DB not present (set -Dcardano.bean.mainnet.immutable=<dir>)");

    int[] sample = parseSample(System.getProperty("cardano.bean.mainnet.witness.chunks"));
    long[] pass = new long[8];
    long[] fail = new long[8];
    long[] blocks = new long[8];

    for (int c : sample) {
      Path chunk = immutable.resolve(String.format("%05d.chunk", c));
      if (!Files.isRegularFile(chunk)) {
        continue;
      }
      for (ImmutableChunk.Block blk : ImmutableChunk.blocks(Files.readAllBytes(chunk))) {
        int arm = blk.eraTag();
        if (arm < 2 || arm > 7) {
          continue; // Byron (0/1) or unknown — not a segwit block
        }
        blocks[arm]++;
        CborReader r = new CborReader(MemorySegment.ofArray(blk.raw()));
        r.readArrayHeader(); // [arm, block]
        r.readUInt();
        r.readArrayHeader(); // block = [header, bodies, witnessSets, …]
        r.readRawItem(); // header (era-varying; not needed for UTXOW)
        List<byte[]> rawBodies = rawArrayItems(bytes(r.readRawItem()));
        List<WitnessSet> witnessSets = ConwayTx.decodeWitnessSets(bytes(r.readRawItem()));
        for (int i = 0; i < rawBodies.size(); i++) {
          byte[] txId = Blake2b.hash256(rawBodies.get(i));
          if (Witnessing.vkeyWitnessesValid(txId, witnessSets.get(i))) {
            pass[arm]++;
          } else {
            fail[arm]++;
          }
        }
      }
    }

    int erasSeen = 0;
    for (int arm = 2; arm <= 7; arm++) {
      if (blocks[arm] == 0) {
        continue;
      }
      erasSeen++;
      String era = Era.forBlockArm(arm).map(Era::displayName).orElse("arm " + arm);
      System.out.printf(
          "[multi-era-witness] %-8s blocks=%d txPass=%d txFail=%d%n",
          era, blocks[arm], pass[arm], fail[arm]);
      assertEquals(0, fail[arm], era + ": every vkey witness must verify");
      assertTrue(pass[arm] > 0, era + ": expected witnessed transactions in the sample");
    }
    assertTrue(
        erasSeen >= 5, "the sample must cover at least five segwit eras (saw " + erasSeen + ")");
  }

  /** Split a CBOR array segment into its element items' raw bytes (definite or indefinite). */
  private static List<byte[]> rawArrayItems(byte[] segment) {
    CborReader r = new CborReader(MemorySegment.ofArray(segment));
    long n = r.readArrayHeader();
    List<byte[]> items = new ArrayList<>();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        items.add(bytes(r.readRawItem()));
      }
    } else {
      for (long i = 0; i < n; i++) {
        items.add(bytes(r.readRawItem()));
      }
    }
    return items;
  }

  private static int[] parseSample(String csv) {
    if (csv == null || csv.isBlank()) {
      return DEFAULT_SAMPLE;
    }
    String[] parts = csv.split(",");
    int[] out = new int[parts.length];
    for (int i = 0; i < parts.length; i++) {
      out[i] = Integer.parseInt(parts[i].trim());
    }
    return out;
  }

  private static byte[] bytes(MemorySegment s) {
    return s.toArray(ValueLayout.JAVA_BYTE);
  }
}
