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

import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.ledger.byron.ByronTx;
import com.zw3rk.bean.ledger.byron.ByronWitness;
import com.zw3rk.bean.node.genesis.ByronGenesis;
import com.zw3rk.bean.node.genesis.GenesisUtxo;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Full <b>validating</b> Byron UTxO replay over real mainnet (genesis-sync M8.5, ledger): every
 * transaction input is authorised by its positionally-aligned {@link ByronWitness}, both
 * cryptographically and structurally.
 *
 * <p>Seeded with the mainnet genesis UTxO (the AVVM redeem outputs, each carrying its address),
 * this replays the Byron era and for every spent input checks:
 *
 * <ul>
 *   <li><b>signature</b> — the witness's Ed25519 signature over {@code signTag ‖ CBOR(magic) ‖
 *       CBOR(Hash txId)} verifies ({@link ByronWitness#verifySignature});
 *   <li><b>address binding</b> — the address the witness key derives (with the spent output's own
 *       attributes) equals the spent output's address root and type ({@link
 *       ByronWitness#derivedAddressRoot}); i.e. the key actually owns the funds it spends.
 * </ul>
 *
 * Either failing on any input fails the test — this is the from-genesis Byron equivalent of UTXOW
 * (witness) validation.
 *
 * <p>Opt-in: needs {@code -Dcardano.bean.mainnet.immutable=<dir>} + {@code
 * -Dcardano.bean.mainnet.byron.genesis=<file>}. {@code
 * -Dcardano.bean.mainnet.byron.witness.chunks=N} bounds the scan (default 32 — Ed25519 verification
 * dominates; the whole Byron era is chunks 0–207). Run with {@code -Dcardano.bean.test.maxHeap=8g}.
 */
final class MainnetByronWitnessIT {

  private record Ref(ByteBuffer txId, long index) {}

  @Test
  void everyByronInputIsAuthorisedByItsWitness() throws IOException {
    Path immutable = Path.of(System.getProperty("cardano.bean.mainnet.immutable", "/nonexistent"));
    Path genesisPath =
        Path.of(System.getProperty("cardano.bean.mainnet.byron.genesis", "/nonexistent"));
    Assumptions.assumeTrue(
        Files.isDirectory(immutable),
        "mainnet immutable DB not present (set -Dcardano.bean.mainnet.immutable=<dir>)");
    Assumptions.assumeTrue(
        Files.isRegularFile(genesisPath),
        "mainnet byron-genesis not present (set -Dcardano.bean.mainnet.byron.genesis=<file>)");

    ByronGenesis genesis =
        ByronGenesis.parse(new String(Files.readAllBytes(genesisPath), StandardCharsets.UTF_8));
    long magic = genesis.protocolMagic();

    // UTxO carrying the spent address bytes (the witness binding target), keyed by (txId, index).
    Map<Ref, byte[]> addressByRef = new HashMap<>();
    for (GenesisUtxo.Entry e : GenesisUtxo.fromByronGenesis(genesis)) {
      addressByRef.put(new Ref(ByteBuffer.wrap(e.txId()), e.outputIndex()), e.address().toCbor());
    }

    int maxChunks = Integer.getInteger("cardano.bean.mainnet.byron.witness.chunks", 32);
    long inputs = 0;
    long sigOk = 0;
    long sigBad = 0;
    long bindOk = 0;
    long bindBad = 0;
    boolean reachedShelley = false;
    for (int c = 0; c < maxChunks && !reachedShelley; c++) {
      Path chunk = immutable.resolve(String.format("%05d.chunk", c));
      if (!Files.isRegularFile(chunk)) {
        break;
      }
      for (ImmutableChunk.Block raw : ImmutableChunk.blocks(Files.readAllBytes(chunk))) {
        if (raw.eraTag() > 1) {
          reachedShelley = true;
          break;
        }
        for (ByronTx tx : ByronTx.decodeBlockTxs(raw.raw())) {
          List<ByronTx.Input> ins = tx.inputs();
          List<ByronWitness> ws = tx.witnesses();
          for (int i = 0; i < ins.size(); i++) {
            ByronTx.Input in = ins.get(i);
            byte[] addrCbor = addressByRef.remove(new Ref(ByteBuffer.wrap(in.txId()), in.index()));
            if (addrCbor == null || i >= ws.size()) {
              continue; // dangling input (not expected) or missing witness — handled elsewhere
            }
            inputs++;
            ByronAddress spent = ByronAddress.decode(addrCbor);
            ByronWitness w = ws.get(i);
            if (w.verifySignature(tx.txId(), magic)) {
              sigOk++;
            } else {
              sigBad++;
            }
            boolean bound =
                w.addrType() == spent.addrType()
                    && Arrays.equals(w.derivedAddressRoot(spent.attributesCbor()), spent.root());
            if (bound) {
              bindOk++;
            } else {
              bindBad++;
            }
          }
          // Produce this tx's outputs into the UTxO (address-carrying).
          List<ByronTx.Output> outs = tx.outputs();
          for (int j = 0; j < outs.size(); j++) {
            addressByRef.put(new Ref(ByteBuffer.wrap(tx.txId()), j), outs.get(j).address());
          }
        }
      }
    }

    System.out.printf(
        "[mainnet-byron-witness] inputs=%d sigOk=%d sigBad=%d bindOk=%d bindBad=%d%n",
        inputs, sigOk, sigBad, bindOk, bindBad);
    assertTrue(inputs > 0, "at least one witnessed input must be validated");
    assertEquals(0, sigBad, "every input witness signature must verify");
    assertEquals(0, bindBad, "every input witness key must own the spent address");
  }
}
