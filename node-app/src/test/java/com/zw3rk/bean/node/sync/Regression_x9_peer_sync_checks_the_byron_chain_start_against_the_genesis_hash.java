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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.node.mithril.history.GenesisAnchors;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * X9: the peer path of the from-genesis sync ({@link FromGenesisSyncMain}) checks the start of a
 * Byron chain against the network's configured genesis hash.
 *
 * <p>The rule, at the pin (cardano-ledger a8202cd7f3): the Byron validation state starts at {@code
 * Left (configGenesisHash config)} ({@code
 * eras/byron/ledger/impl/src/Cardano/Chain/Block/Validation.hs:189}), and {@code
 * updateChainBoundary} refuses a boundary block whose previous hash is another genesis hash with
 * {@code ChainValidationGenesisHashMismatch} ({@code Validation.hs:277-287}). The configured hash
 * is the hash of the genesis file ({@code Chain/Genesis/Data.hs:179}), never a value read from a
 * served block. The relays' revision (cardano-ledger-conway-1.22.1.0) has the three files byte for
 * byte.
 *
 * <p>{@link ChainStore} has applied the rule since P23 when it is given the hash. The peer tool
 * gave it none, so a peer decided which Byron chain an empty store starts.
 */
final class Regression_x9_peer_sync_checks_the_byron_chain_start_against_the_genesis_hash {

  private static final byte[] MAINNET_GENESIS = HexFormat.of().parseHex(GenesisAnchors.MAINNET_HEX);
  private static final byte[] ANOTHER_GENESIS = SyntheticConwayChain.filled(32, 0xD4);

  private static ChainStore toolStore(ImmutableDb db, String... args) {
    // A small UTxO table: the tool's default is sized for mainnet (1.6 GB off-heap).
    String[] sized = Arrays.copyOf(args, args.length + 2);
    sized[args.length] = "--expected-utxo";
    sized[args.length + 1] = "1024";
    return FromGenesisSyncMain.openStore(FromGenesisSyncMain.Options.parse(sized), db);
  }

  private static void refusedAsTheChainStart(ChainStore store, ImmutableDb db, byte[] genesis) {
    byte[] ebb = SyntheticByronChain.boundary(0, genesis);
    ProtocolException halted =
        assertThrows(
            ProtocolException.class,
            () -> store.applyAndStore(List.of(ebb)),
            "ChainValidationGenesisHashMismatch: the block names another genesis");
    assertTrue(
        halted.getMessage().contains("chain-link"),
        "the halt names the condition: " + halted.getMessage());
    assertEquals(0, db.size(), "nothing was appended");
  }

  private static void storedAsTheChainStart(ChainStore store, ImmutableDb db, byte[] genesis) {
    byte[] ebb = SyntheticByronChain.boundary(0, genesis);
    byte[] main = SyntheticByronChain.main(0, 0, SyntheticByronChain.hashOf(ebb));
    store.applyAndStore(List.of(ebb, main));
    assertEquals(2, db.size(), "the chain start and its successor are stored");
  }

  // ------------------------------------------------------------------------------- the refusals

  @Test
  void onMainnetABoundaryBlockThatNamesAnotherGenesisIsNotTheChainStart(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      // The tool's default network is mainnet, whose genesis hash is pinned.
      refusedAsTheChainStart(toolStore(db), db, ANOTHER_GENESIS);
    }
  }

  @Test
  void aConfiguredGenesisHashIsCheckedOnAnyNetwork(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store =
          toolStore(
              db, "--magic", "1", "--genesis-hash", HexFormat.of().formatHex(ANOTHER_GENESIS));
      refusedAsTheChainStart(store, db, MAINNET_GENESIS);
    }
  }

  @Test
  void aGenesisHashThatIsNotThirtyTwoBytesIsRefusedOnTheCommandLine() {
    assertThrows(
        IllegalArgumentException.class,
        () -> FromGenesisSyncMain.Options.parse(new String[] {"--genesis-hash", "5f20df93"}));
  }

  // ------------------------------------------------------------------- the valid neighbours

  @Test
  void onMainnetTheBoundaryBlockThatNamesMainnetsGenesisStillStores(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      storedAsTheChainStart(toolStore(db), db, MAINNET_GENESIS);
    }
  }

  @Test
  void theBoundaryBlockThatNamesTheConfiguredGenesisStillStores(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store =
          toolStore(
              db, "--magic", "1", "--genesis-hash", HexFormat.of().formatHex(ANOTHER_GENESIS));
      storedAsTheChainStart(store, db, ANOTHER_GENESIS);
    }
  }

  /**
   * The limit that stays: a network other than mainnet with no {@code --genesis-hash} has no
   * configured hash, and its Byron chain start is checked by shape only (the boundary block of
   * epoch 0), as before.
   */
  @Test
  void aNetworkWithNoConfiguredHashStillStoresAChainStartOfTheRightShape(@TempDir Path dir) {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      storedAsTheChainStart(toolStore(db, "--magic", "1"), db, ANOTHER_GENESIS);
    }
  }
}
