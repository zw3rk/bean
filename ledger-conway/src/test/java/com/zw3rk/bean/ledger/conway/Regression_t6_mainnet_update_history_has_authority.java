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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamValue;
import com.zw3rk.bean.ledger.conway.UpdateProposals.ParamsUpdate;
import com.zw3rk.bean.ledger.conway.UpdateProposals.Update;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/**
 * Regression (defect <b>T6</b>), the history half: the authority rule the fold now applies accepts
 * every pre-Conway parameter update mainnet made.
 *
 * <p>The Haskell rules, cardano-ledger {@code a8202cd7f3}: the proposers are genesis keys ({@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:163-168}), their delegates signed
 * ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/UTxO.hs:188-201}), and a genesis key changes
 * its delegate with a certificate it signs, in force one stability window later ({@code
 * Shelley/Rules/Deleg.hs:343-369}, {@code Shelley/TxCert.hs:310-311}, {@code
 * Shelley/Rules/Tick.hs:111-139}). The same at {@code cardano-ledger-conway-1.22.1.0} ({@code
 * Ppup.hs:166-171}, {@code UTxO.hs:200-213}, {@code Deleg.hs:308-334}, {@code TxCert.hs:309-310},
 * {@code Tick.hs:112-140}).
 *
 * <p><b>The fixture</b>, {@code preconway-authority/mainnet-update-txs.tsv}: one transaction per
 * line, in chain order, as {@code kind, epoch, slot, transaction id, transaction CBOR}. The 62
 * {@code update} lines are the transactions the public Koios API lists as mainnet's parameter
 * updates before epoch 507 ({@code /param_updates}), epochs 210 to 506; the two {@code delegation}
 * lines are the two genesis-key delegation certificates of mainnet that those updates depend on,
 * both in epoch 350. The bytes are what Koios serves for each id ({@code /tx_cbor}, fetched
 * 2026-10-14); the test checks that each body hashes to its id. The genesis delegations are the
 * {@code genDelegs} of mainnet's Shelley genesis.
 *
 * <p>Mainnet re-delegated two of its seven genesis keys in epoch 350, and from epoch 363 on those
 * two keys propose in a transaction of their own, signed by the new delegates. So this history
 * folds only if the certificates are folded too: {@link
 * #withoutTheReDelegationsMainnetDoesNotFold}.
 *
 * <p>Not covered: a parameter update Koios does not list, and a genesis delegation that no listed
 * update depends on.
 */
final class Regression_t6_mainnet_update_history_has_authority {

  private static final HexFormat HEX = HexFormat.of();

  /** Mainnet: {@code securityParam} 2160, {@code activeSlotsCoeff} 0.05, {@code updateQuorum} 5. */
  private static final long SECURITY_PARAM = 2160L;

  private static final Ratio ACTIVE_SLOT_COEFF = Ratio.of(1L, 20L);
  private static final long UPDATE_QUORUM = 5L;

  /** Mainnet's Shelley era starts with epoch 208 at slot 4,492,800; an epoch is 432,000 slots. */
  private static final long SHELLEY_EPOCH = 208L;

  private static final long SHELLEY_SLOT = 4_492_800L;
  private static final long EPOCH_SLOTS = 432_000L;

  /** The {@code genDelegs} of mainnet's Shelley genesis: genesis key, delegate, VRF key. */
  private static final String[][] GEN_DELEGS = {
    {
      "ad5463153dc3d24b9ff133e46136028bdc1edbb897f5a7cf1b37950c",
      "d9e5c76ad5ee778960804094a389f0b546b5c2b140a62f8ec43ea54d",
      "64fa87e8b29a5b7bfbd6795677e3e878c505bc4a3649485d366b50abadec92d7"
    },
    {
      "b9547b8a57656539a8d9bc42c008e38d9c8bd9c8adbb1e73ad529497",
      "855d6fc1e54274e331e34478eeac8d060b0b90c1f9e8a2b01167c048",
      "66d5167a1f426bd1adcc8bbf4b88c280d38c148d135cb41e3f5a39f948ad7fcc"
    },
    {
      "60baee25cbc90047e83fd01e1e57dc0b06d3d0cb150d0ab40bbfead1",
      "7f72a1826ae3b279782ab2bc582d0d2958de65bd86b2c4f82d8ba956",
      "c0546d9aa5740afd569d3c2d9c412595cd60822bb6d9a4e8ce6c43d12bd0f674"
    },
    {
      "f7b341c14cd58fca4195a9b278cce1ef402dc0e06deb77e543cd1757",
      "69ae12f9e45c0c9122356c8e624b1fbbed6c22a2e3b4358cf0cb5011",
      "6394a632af51a32768a6f12dac3485d9c0712d0b54e3f389f355385762a478f2"
    },
    {
      "162f94554ac8c225383a2248c245659eda870eaa82d0ef25fc7dcd82",
      "4485708022839a7b9b8b639a939c85ec0ed6999b5b6dc651b03c43f6",
      "aba81e764b71006c515986bf7b37a72fbb5554f78e6775f08e384dbd572a4b32"
    },
    {
      "2075a095b3c844a29c24317a94a643ab8e22d54a3a3a72a420260af6",
      "6535db26347283990a252313a7903a45e3526ec25ddba381c071b25b",
      "fcaca997b8105bd860876348fc2c6e68b13607f9bbd23515cd2193b555d267af"
    },
    {
      "268cfc0b89e910ead22e0ade91493d8212f53f3e2164b2e4bef0819b",
      "1d4f2e1fda43070d71bb22a5522f86943c7c18aeb4fa47a362c27e23",
      "63ef48bc5355f3e7973100c371d6a095251c80ceb40559f4750aa7014a6fb6db"
    }
  };

  /** One line of the fixture, with the transaction split into its body and its witness set. */
  private record Row(
      String kind, long epoch, long slot, byte[] transactionId, byte[] body, byte[] witnessSet) {}

  /** What a fold of the fixture enacted: the winner of the boundary that ends each epoch. */
  private record Folded(SortedMap<Long, ParamsUpdate> winners, PreConwayUpdateState state) {}

  // ---- the valid neighbour: mainnet ----------------------------------------------------------

  /**
   * Every update of the fixture is collected, and the boundary that ends each epoch an update
   * targets enacts one: all seven genesis keys voted for it, signed by their delegates of the day.
   * The protocol versions among the winners are mainnet's hard forks, each enacted by the boundary
   * before the epoch the era began in: Allegra 236, Mary 251, Alonzo 290 and 298, Babbage 365 and
   * 394, Conway 507.
   */
  @Test
  void everyUpdateOfMainnetIsCollectedAndEnacted() throws IOException {
    List<Row> rows = fixture();
    assertEquals(62L, rows.stream().filter(row -> row.kind().equals("update")).count());
    assertEquals(2L, rows.stream().filter(row -> row.kind().equals("delegation")).count());

    Folded folded = fold(rows, row -> true);

    SortedMap<Long, Long> targets = new TreeMap<>();
    for (Row row : rows) {
      UpdateProposals.fromTxBody(row.body())
          .ifPresent(update -> targets.merge(update.targetEpoch(), 1L, Long::sum));
    }
    assertEquals(55, targets.size(), "the epochs mainnet's updates target");
    assertEquals(targets.keySet(), folded.winners().keySet(), "every targeted epoch has a winner");

    Map<Long, Long> hardForks = new LinkedHashMap<>();
    folded
        .winners()
        .forEach(
            (epoch, winner) ->
                winner
                    .value(14)
                    .ifPresent(
                        version ->
                            hardForks.put(epoch, ((ParamValue.ProtocolVersion) version).major())));
    assertEquals(
        Map.of(235L, 3L, 250L, 4L, 289L, 5L, 297L, 6L, 364L, 7L, 393L, 8L, 506L, 9L), hardForks);
    assertTrue(folded.state().genesisDelegations().pending().isEmpty());
  }

  /** The two certificates of epoch 350 change the delegates the later updates are signed by. */
  @Test
  void theReDelegationsOfMainnetAreAdoptedOneStabilityWindowLater() throws IOException {
    List<Row> rows = fixture();
    PreConwayUpdateState state = initial();
    long window = state.stabilityWindow();
    assertEquals(129_600L, window);
    for (Row row : rows) {
      if (!row.kind().equals("delegation")) {
        continue;
      }
      List<GenesisDelegations.Certificate> certificates =
          GenesisDelegations.certificatesOf(row.body());
      assertEquals(1, certificates.size());
      GenesisDelegations.Certificate certificate = certificates.getFirst();
      GenesisDelegations.Delegate before =
          state.genesisDelegations().current().get(certificate.genesisKey());
      state = state.delegateGenesisKeys(certificates, witnesses(row), row.slot());

      PreConwayUpdateState pending = state.adoptGenesisDelegations(row.slot() + window - 1L);
      assertEquals(before, pending.genesisDelegations().current().get(certificate.genesisKey()));
      PreConwayUpdateState adopted = state.adoptGenesisDelegations(row.slot() + window);
      assertEquals(
          certificate.delegate(),
          adopted.genesisDelegations().current().get(certificate.genesisKey()));
    }
    Map<String, String> delegates = new LinkedHashMap<>();
    state
        .adoptGenesisDelegations(Long.MAX_VALUE)
        .genesisDelegations()
        .current()
        .forEach((genesisKey, delegate) -> delegates.put(genesisKey, delegate.keyHash()));
    assertEquals(
        "98599cbfede2ff9471797f7115ce2f745d83026936759fcf95092cc1",
        delegates.get("2075a095b3c844a29c24317a94a643ab8e22d54a3a3a72a420260af6"));
    assertEquals(
        "7f043fe52de60f2c30b31c9d3e3efff5651cdeba2eeba24b438e787b",
        delegates.get("268cfc0b89e910ead22e0ade91493d8212f53f3e2164b2e4bef0819b"));
    assertEquals(7, delegates.size(), "a re-delegation adds no genesis key");
  }

  // ---- what the rule refuses, on the same bytes ----------------------------------------------

  /**
   * Without the two certificates the delegates stay those of the genesis, and the first update the
   * re-delegated keys make (epoch 363) is signed by keys the fold does not know: it is refused.
   */
  @Test
  void withoutTheReDelegationsMainnetDoesNotFold() throws IOException {
    List<Row> rows = fixture();

    IllegalArgumentException refusal =
        assertThrows(
            IllegalArgumentException.class,
            () -> fold(rows, row -> !row.kind().equals("delegation")));

    assertTrue(
        refusal.getMessage().contains("6535db26347283990a252313a7903a45e3526ec25ddba381c071b25b")
            || refusal
                .getMessage()
                .contains("1d4f2e1fda43070d71bb22a5522f86943c7c18aeb4fa47a362c27e23"),
        refusal.getMessage());
  }

  /** A real update with no witness set, and with the witness set of another transaction. */
  @Test
  void aMainnetUpdateWithoutItsOwnSignaturesIsRefused() throws IOException {
    List<Row> rows = fixture();
    Row first = rows.get(0);
    Row second = rows.get(1);
    Update update = UpdateProposals.fromTxBody(first.body()).orElseThrow();
    assertEquals(7, update.byGenesisKey().size());
    PreConwayUpdateState state = initial();
    long nextEpoch = firstSlot(first.epoch() + 1L);

    assertThrows(
        IllegalArgumentException.class,
        () ->
            state.collect(
                update,
                GenesisDelegations.Witnesses.notSupplied(),
                first.slot(),
                first.epoch(),
                nextEpoch));
    // The same seven delegates signed the next update: their signatures are of another body.
    IllegalArgumentException refusal =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                state.collect(
                    update,
                    GenesisDelegations.Witnesses.of(first.transactionId(), second.witnessSet(), 2),
                    first.slot(),
                    first.epoch(),
                    nextEpoch));
    assertTrue(refusal.getMessage().contains("does not verify"), refusal.getMessage());

    assertEquals(
        7,
        state
            .collect(update, witnesses(first), first.slot(), first.epoch(), nextEpoch)
            .proposals()
            .size());
  }

  /** A real certificate is signed by its genesis key: under other witnesses it is refused. */
  @Test
  void aMainnetReDelegationWithoutItsGenesisKeysSignatureIsRefused() throws IOException {
    List<Row> rows = fixture();
    Row certificate =
        rows.stream().filter(row -> row.kind().equals("delegation")).findFirst().orElseThrow();
    Row update = rows.get(0);
    List<GenesisDelegations.Certificate> certificates =
        GenesisDelegations.certificatesOf(certificate.body());
    PreConwayUpdateState state = initial();

    assertThrows(
        IllegalArgumentException.class,
        () ->
            state.delegateGenesisKeys(
                certificates,
                GenesisDelegations.Witnesses.of(
                    certificate.transactionId(), update.witnessSet(), 6),
                certificate.slot()));
    assertEquals(
        1,
        state
            .delegateGenesisKeys(certificates, witnesses(certificate), certificate.slot())
            .genesisDelegations()
            .pending()
            .size());
  }

  // ---- the fold ------------------------------------------------------------------------------

  private static PreConwayUpdateState initial() {
    Map<String, GenesisDelegations.Delegate> genesis = new LinkedHashMap<>();
    for (String[] entry : GEN_DELEGS) {
      genesis.put(entry[0], new GenesisDelegations.Delegate(entry[1], entry[2]));
    }
    return PreConwayUpdateState.initial(
        SECURITY_PARAM, ACTIVE_SLOT_COEFF, UPDATE_QUORUM, GenesisDelegations.of(genesis));
  }

  /**
   * Folds the rows {@code included} keeps, as the accounting provider folds their blocks: the
   * boundaries up to the row's epoch, the tick to its slot, its certificates, its update.
   */
  private static Folded fold(List<Row> rows, Predicate<Row> included) {
    PreConwayUpdateState state = initial();
    SortedMap<Long, ParamsUpdate> winners = new TreeMap<>();
    long epoch = rows.getFirst().epoch();
    for (Row row : rows) {
      if (!included.test(row)) {
        continue;
      }
      for (; epoch < row.epoch(); epoch++) {
        PreConwayUpdateState.BoundaryResult boundary = state.atEpochBoundary();
        long ended = epoch;
        boundary.winner().ifPresent(winner -> winners.put(ended, winner));
        state = boundary.next();
      }
      state = state.adoptGenesisDelegations(row.slot());
      GenesisDelegations.Witnesses witnesses = witnesses(row);
      state =
          state.delegateGenesisKeys(
              GenesisDelegations.certificatesOf(row.body()), witnesses, row.slot());
      Optional<Update> update = UpdateProposals.fromTxBody(row.body());
      if (update.isPresent()) {
        state =
            state.collect(
                update.orElseThrow(), witnesses, row.slot(), row.epoch(), firstSlot(epoch + 1L));
      }
    }
    for (; epoch <= 506L; epoch++) {
      PreConwayUpdateState.BoundaryResult boundary = state.atEpochBoundary();
      long ended = epoch;
      boundary.winner().ifPresent(winner -> winners.put(ended, winner));
      state = boundary.next();
    }
    return new Folded(winners, state);
  }

  private static GenesisDelegations.Witnesses witnesses(Row row) {
    return GenesisDelegations.Witnesses.of(
        row.transactionId(), row.witnessSet(), protocolMajor(row.epoch()));
  }

  private static long firstSlot(long epoch) {
    return SHELLEY_SLOT + (epoch - SHELLEY_EPOCH) * EPOCH_SLOTS;
  }

  /** The protocol major mainnet ran in {@code epoch}, for the witness-set decoder. */
  private static int protocolMajor(long epoch) {
    if (epoch < 236L) {
      return 2;
    }
    if (epoch < 251L) {
      return 3;
    }
    if (epoch < 290L) {
      return 4;
    }
    if (epoch < 298L) {
      return 5;
    }
    if (epoch < 365L) {
      return 6;
    }
    return epoch < 394L ? 7 : 8;
  }

  private static List<Row> fixture() throws IOException {
    List<Row> rows = new ArrayList<>();
    try (BufferedReader lines =
        new BufferedReader(
            new InputStreamReader(
                Regression_t6_mainnet_update_history_has_authority.class.getResourceAsStream(
                    "/preconway-authority/mainnet-update-txs.tsv"),
                StandardCharsets.UTF_8))) {
      for (String line = lines.readLine(); line != null; line = lines.readLine()) {
        String[] fields = line.split("\t");
        byte[] transactionId = HEX.parseHex(fields[3]);
        CborReader transaction = new CborReader(MemorySegment.ofArray(HEX.parseHex(fields[4])));
        transaction.readArrayHeader();
        byte[] body = CborSegments.bytes(transaction.readRawItem());
        byte[] witnessSet = CborSegments.bytes(transaction.readRawItem());
        assertArrayEquals(transactionId, Blake2b.hash256(body), "the body of " + fields[3]);
        rows.add(
            new Row(
                fields[0],
                Long.parseLong(fields[1]),
                Long.parseLong(fields[2]),
                transactionId,
                body,
                witnessSet));
      }
    }
    return rows;
  }
}
