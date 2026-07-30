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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.index.GenesisAccounting.AlonzoParams;
import com.zw3rk.bean.index.GenesisAccounting.ConwayParams;
import com.zw3rk.bean.index.http.scan.ScanNetworkApi;
import com.zw3rk.bean.ledger.conway.HardForkPParams;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.ProtocolIdentity;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.ProtocolView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.RationalView;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.stream.Stream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * Task #78 — the from-genesis path serves a <b>complete</b> Conway protocol-parameter set. The
 * later-era fields the Shelley genesis lacks (execution prices, coins-per-UTxO-byte, collateral /
 * value-size limits, the governance-action deposit) are taken from the era that introduced them
 * (Alonzo/Babbage/Conway) — the from-genesis equivalent of the node's cross-era {@code
 * translatePParams}. Verified two ways:
 *
 * <ul>
 *   <li><b>Parse</b> the real {@code alonzo}/{@code conway}-genesis fixtures into known
 *       launch-default field values (synthetic ground truth: the answers are read straight off the
 *       genesis JSON).
 *   <li><b>Assemble</b> the 31-field Conway array and decode it via {@link
 *       SnapshotLoader#protocolParamsFromArray} — asserting the launch-default fields equal the
 *       known Preview values by construction.
 *   <li><b>Cross-check</b> (opt-in, gated on a real Mithril snapshot): assemble from the genesis
 *       and compare field-by-field against {@link SnapshotLoader#loadProtocolParams} on the
 *       snapshot's real pparams array. The launch-default fields must match — a divergence on
 *       {@code govActionDeposit} would be the honest signal that a governance change has since
 *       moved it (the follow-up task #81).
 * </ul>
 */
final class GenesisPParamsAssemblyTest {

  private static String fixture(String name) {
    try (var in = GenesisPParamsAssemblyTest.class.getResourceAsStream("/genesis/" + name)) {
      if (in == null) {
        throw new IllegalStateException("missing test fixture /genesis/" + name);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static ProtocolView completeView(ProtocolParams p) {
    return new ProtocolView(
        new ProtocolIdentity("CONWAY", new byte[32], true),
        p.minFeeA(),
        p.minFeeB(),
        p.keyDeposit(),
        p.poolDeposit(),
        p.maxTxSize(),
        p.coinsPerUtxoByte(),
        p.collateralPercentage(),
        p.maxValSize(),
        p.maxCollateralInputs(),
        rational(p.priceMem()),
        rational(p.priceSteps()),
        p.govActionDeposit(),
        OptionalLong.empty());
  }

  private static RationalView rational(Ratio value) {
    return value == null ? null : new RationalView(value.numerator(), value.denominator());
  }

  private static final String SHELLEY = fixture("preview-shelley-genesis.json");
  private static final String ALONZO = fixture("preview-alonzo-genesis.json");
  private static final String CONWAY = fixture("preview-conway-genesis.json");

  // ---- parse the Alonzo/Babbage launch defaults ------------------------------------------------

  @Test
  void parsesAlonzoLaunchDefaults() {
    AlonzoParams a = GenesisAccounting.parseAlonzoParams(ALONZO);
    // Babbage translation: coinsPerUTxOByte = lovelacePerUTxOWord (34482) / 8 = 4310 —
    // byte-identical
    // to the deployed Conway snapshot value (the ground-truth answer).
    assertEquals(4_310L, a.coinsPerUtxoByte(), "34482 / 8 = 4310 (Babbage per-word → per-byte)");
    assertEquals(Ratio.of(577, 10_000), a.priceMem(), "prMem = 577/10000 = 0.0577");
    assertEquals(Ratio.of(721, 10_000_000), a.priceSteps(), "prSteps = 721/10000000 = 0.0000721");
    assertEquals(10_000_000L, a.maxTxExUnitsMem());
    assertEquals(10_000_000_000L, a.maxTxExUnitsSteps());
    assertEquals(50_000_000L, a.maxBlockExUnitsMem());
    assertEquals(40_000_000_000L, a.maxBlockExUnitsSteps());
    assertEquals(5_000L, a.maxValueSize());
    assertEquals(150L, a.collateralPercentage());
    assertEquals(3L, a.maxCollateralInputs());
  }

  @Test
  void parsesConwayLaunchDefaults() {
    ConwayParams c = GenesisAccounting.parseConwayParams(CONWAY);
    assertEquals(100_000_000_000L, c.govActionDeposit(), "100000 ADA");
    assertEquals(30L, c.govActionLifetime());
    assertEquals(0L, c.committeeMinSize());
    assertEquals(365L, c.committeeMaxTermLength());
    assertEquals(500_000_000L, c.dRepDeposit());
    assertEquals(20L, c.dRepActivity());
    // The genesis encodes 15 as a bare number; it is an exact NonNegativeInterval 15/1.
    assertEquals(Ratio.of(15, 1), c.minFeeRefScriptCostPerByte());
  }

  @Test
  void rejectsMalformedOrIncompleteEraGenesis() {
    // Alonzo genesis missing the execution-prices block.
    assertThrows(
        IllegalArgumentException.class,
        () -> GenesisAccounting.parseAlonzoParams("{ \"lovelacePerUTxOWord\": 34482 }"));
    // Conway genesis missing the governance-action deposit.
    assertThrows(
        IllegalArgumentException.class,
        () -> GenesisAccounting.parseConwayParams("{ \"govActionLifetime\": 30 }"));
    // Non-object / malformed JSON.
    assertThrows(
        IllegalArgumentException.class, () -> GenesisAccounting.parseAlonzoParams("[1,2,3]"));
    assertThrows(
        IllegalArgumentException.class, () -> GenesisAccounting.parseConwayParams("{ not json"));
  }

  // ---- assemble + decode = the complete set (synthetic ground truth) ---------------------------

  @Test
  void assemblesACompleteConwayPParamsArrayDecodableByTheSnapshotLoader() {
    byte[] array = GenesisAccounting.assembleConwayPParamsArray(SHELLEY, ALONZO, CONWAY);
    ProtocolParams pp = SnapshotLoader.protocolParamsFromArray(array);

    // Shelley scalars (idx 0/1/3/5/6).
    assertEquals(44L, pp.minFeeA());
    assertEquals(155_381L, pp.minFeeB());
    assertEquals(2_000_000L, pp.keyDeposit());
    assertEquals(500_000_000L, pp.poolDeposit());
    assertEquals(16_384L, pp.maxTxSize());
    // Babbage (idx 14) — the point of the cross-era assembly.
    assertEquals(4_310L, pp.coinsPerUtxoByte());
    // Alonzo (idx 16/19/20/21) — no longer null on the from-genesis path.
    assertEquals(Ratio.of(577, 10_000), pp.priceMem());
    assertEquals(Ratio.of(721, 10_000_000), pp.priceSteps());
    assertEquals(10_000_000L, pp.maxTxExUnitsMem());
    assertEquals(10_000_000_000L, pp.maxTxExUnitsSteps());
    assertEquals(5_000L, pp.maxValSize());
    assertEquals(150L, pp.collateralPercentage());
    assertEquals(3L, pp.maxCollateralInputs());
    // Conway (idx 27/30).
    assertEquals(100_000_000_000L, pp.govActionDeposit());
    assertEquals(Ratio.of(15, 1), pp.minFeeRefScriptCostPerByte());
  }

  @Test
  void fromGenesisCompleteParamsServeLaterEraFieldsThroughTheReshaper() {
    // End-to-end: the assembled-from-genesis params, installed as COMPLETE (task #78), make the
    // cardanoscan /network/protocolParams surface serve the later-era fields for real — where the
    // partial (Shelley-only) from-genesis seed left them null.
    ProtocolParams complete =
        SnapshotLoader.protocolParamsFromArray(
            GenesisAccounting.assembleConwayPParamsArray(SHELLEY, ALONZO, CONWAY));
    String json = ScanNetworkApi.protocolOnly(completeView(complete)).protocolParameters();
    assertTrue(json.contains("\"utxoCostPerByte\":4310"), json);
    assertTrue(json.contains("\"collateralPercent\":150"), json);
    assertTrue(json.contains("\"maxValueSize\":5000"), json);
    assertTrue(json.contains("\"maxCollateralInputs\":3"), json);
    assertTrue(json.contains("\"govActionDeposit\":100000000000"), json);
    assertTrue(json.contains("\"priceMem\":0.0577"), json);
    assertTrue(json.contains("\"priceSteps\":0.0000721"), json);
    // The reported from-genesis hole (every later-era field null) is gone.
    assertFalse(json.contains("\"utxoCostPerByte\":null"), json);
    assertFalse(json.contains("\"govActionDeposit\":null"), json);
  }

  // ---- the assemble-vs-snapshot cross-check (opt-in, gated on a real Mithril snapshot) ----------

  @Test
  void assembledArrayMatchesTheRealSnapshotPParamsOnLaunchDefaultFields() throws IOException {
    Optional<Path> snap = findSnapshotState();
    Assumptions.assumeTrue(
        snap.isPresent(),
        "no Mithril snapshot under db/ (run `make snapshot`; or -Dsnapshot.db=<dir>)");

    // The authoritative real-snapshot pparams (decoded from the ledger state's PParams array).
    ProtocolParams snapshot =
        SnapshotLoader.loadProtocolParams(Files.readAllBytes(snap.get().resolve("state")));
    // The from-genesis assembled pparams — decoded through the SAME loader path.
    ProtocolParams assembled =
        SnapshotLoader.protocolParamsFromArray(
            GenesisAccounting.assembleConwayPParamsArray(SHELLEY, ALONZO, CONWAY));

    // These are cross-network-stable launch values (identical on preview/preprod/mainnet at each
    // era's launch), so the check holds regardless of which network's snapshot is present — unless
    // a
    // governance change has since moved a field (task #81).
    assertEquals(snapshot.minFeeA(), assembled.minFeeA(), "minFeeA");
    assertEquals(snapshot.minFeeB(), assembled.minFeeB(), "minFeeB");
    assertEquals(snapshot.keyDeposit(), assembled.keyDeposit(), "keyDeposit");
    assertEquals(snapshot.poolDeposit(), assembled.poolDeposit(), "poolDeposit");
    assertEquals(snapshot.maxTxSize(), assembled.maxTxSize(), "maxTxSize");
    assertEquals(snapshot.coinsPerUtxoByte(), assembled.coinsPerUtxoByte(), "coinsPerUtxoByte");
    assertEquals(
        snapshot.collateralPercentage(), assembled.collateralPercentage(), "collateralPct");
    assertEquals(snapshot.maxValSize(), assembled.maxValSize(), "maxValSize");
    assertEquals(
        snapshot.maxCollateralInputs(), assembled.maxCollateralInputs(), "maxCollateralInputs");
    assertEquals(snapshot.maxTxExUnitsMem(), assembled.maxTxExUnitsMem(), "maxTxExUnitsMem");
    assertEquals(snapshot.maxTxExUnitsSteps(), assembled.maxTxExUnitsSteps(), "maxTxExUnitsSteps");
    assertEquals(snapshot.priceMem(), assembled.priceMem(), "priceMem");
    assertEquals(snapshot.priceSteps(), assembled.priceSteps(), "priceSteps");
    // govActionDeposit is a launch default too; a mismatch here (not the others) is the #81 signal.
    assertEquals(
        snapshot.govActionDeposit(),
        assembled.govActionDeposit(),
        "govActionDeposit (a mismatch here = a post-launch governance change, task #81)");
  }

  // ---- T5.4-G: the pre-Conway update fold's D-walk reaches the same launch defaults
  // --------------

  /**
   * The from-genesis update fold's <b>hard-fork translation path</b> (D) — the Shelley-shape seed
   * walked Shelley→…→Conway via {@link HardForkPParams} — reaches, for the launch defaults (no
   * on-chain update proposals), the <em>byte-exact same</em> 30 Conway launch slots as #78's direct
   * {@link GenesisAccounting#assembleConwayPParamsArray}. Synthetic ground truth: two independent
   * from-genesis paths must agree slot-for-slot on indices 0–29 (assembleConwayPParamsArray adds
   * the 31st minFeeRefScript slot, which the pre-Conway hard fork does not — that is the #71
   * handoff).
   */
  @Test
  void theFoldsHardForkWalkReachesTheSameLaunchDefaultsAsTheDirectAssembly() {
    byte[] walked = genesisWalkToConway();
    byte[] direct = GenesisAccounting.assembleConwayPParamsArray(SHELLEY, ALONZO, CONWAY);
    List<byte[]> walkedSlots = slots(walked);
    List<byte[]> directSlots = slots(direct);
    assertEquals(30, walkedSlots.size(), "the D-walk produces the 30-slot Conway launch array");
    assertEquals(
        31, directSlots.size(), "assembleConwayPParamsArray adds minFeeRefScript (idx 30)");
    for (int i = 0; i < 30; i++) {
      assertArrayEquals(
          directSlots.get(i),
          walkedSlots.get(i),
          "Conway launch slot " + i + " byte-exact across both from-genesis paths");
    }
  }

  /**
   * <b>Snapshot-gated idx-by-idx cross-check</b> (opt-in). The fold's D-walk launch-default array
   * matches the <em>real</em> Mithril snapshot pparams array byte-for-byte on the cross-network
   * stable launch scalars (minFee coefficients, deposits, maxTxSize, coinsPerUTxOByte) — the
   * indices no governance change moves. A divergence on one of these would be a real fold bug (the
   * others, which on-chain updates do move, are the province of the full update-fold soak, not this
   * launch-default cross-check). Cost-models (idx 15) are excluded (empty in the from-genesis
   * array).
   */
  @Test
  void theFoldsWalkedLaunchSlotsMatchTheRealSnapshotOnStableIndices() throws IOException {
    Optional<Path> snap = findSnapshotState();
    Assumptions.assumeTrue(
        snap.isPresent(),
        "no Mithril snapshot under db/ (run `make snapshot`; or -Dsnapshot.db=<dir>)");
    List<byte[]> walkedSlots = slots(genesisWalkToConway());
    List<byte[]> snapshotSlots =
        slots(SnapshotLoader.rawProtocolParams(Files.readAllBytes(snap.get().resolve("state"))));
    // 0 minFeeA, 1 minFeeB, 3 maxTxSize, 5 keyDeposit, 6 poolDeposit, 14 coinsPerUTxOByte.
    for (int i : new int[] {0, 1, 3, 5, 6, 14}) {
      assertArrayEquals(
          snapshotSlots.get(i),
          walkedSlots.get(i),
          "stable launch slot " + i + " byte-exact vs the real snapshot pparams");
    }
  }

  /** Walk the Shelley-shape genesis seed to the 30-slot Conway launch array via HardForkPParams. */
  private static byte[] genesisWalkToConway() {
    byte[] shelley = GenesisAccounting.assembleShelleyPParamsArray(SHELLEY);
    byte[] allegra = HardForkPParams.shelleyToAllegra(shelley);
    byte[] mary = HardForkPParams.allegraToMary(allegra);
    byte[] alonzo =
        HardForkPParams.maryToAlonzo(mary, GenesisAccounting.alonzoGenesisParams(ALONZO));
    byte[] babbage = HardForkPParams.alonzoToBabbage(alonzo);
    return HardForkPParams.babbageToConway(babbage, GenesisAccounting.conwayGenesisParams(CONWAY));
  }

  /** Split a positional-array CBOR into its top-level slots' verbatim bytes. */
  private static List<byte[]> slots(byte[] array) {
    CborReader r = new CborReader(MemorySegment.ofArray(array));
    long n = r.readArrayHeader();
    List<byte[]> out = new ArrayList<>((int) n);
    for (long i = 0; i < n; i++) {
      long start = r.position();
      r.skipValue();
      out.add(r.copyBytes(start, r.position()));
    }
    return out;
  }

  /**
   * Locate the newest {@code db/<net>/db/ledger/<slot>} snapshot dir carrying a {@code state} file
   * (mirrors {@code MithrilSnapshotLoadTest.findSnapshot}). Gradle runs with the module dir as the
   * working directory, so probe {@code db}, {@code ../db}, {@code ../../db} or {@code
   * -Dsnapshot.db=<dir>}.
   */
  private static Optional<Path> findSnapshotState() {
    Path root = null;
    String override = System.getProperty("snapshot.db");
    for (Path candidate :
        override != null
            ? new Path[] {Path.of(override)}
            : new Path[] {Path.of("db"), Path.of("..", "db"), Path.of("..", "..", "db")}) {
      if (Files.isDirectory(candidate)) {
        root = candidate;
        break;
      }
    }
    if (root == null) {
      return Optional.empty();
    }
    try (Stream<Path> nets = Files.list(root)) {
      return nets.map(net -> net.resolve("db").resolve("ledger"))
          .filter(Files::isDirectory)
          .flatMap(
              ledger -> {
                try {
                  return Files.list(ledger);
                } catch (IOException e) {
                  return Stream.empty();
                }
              })
          .filter(s -> Files.isRegularFile(s.resolve("state")))
          .max(Comparator.comparingLong(p -> Long.parseLong(p.getFileName().toString())));
    } catch (IOException | NumberFormatException e) {
      return Optional.empty();
    }
  }
}
