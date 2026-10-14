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
package com.zw3rk.bean.ledger.dijkstra.plutus;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;

import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.ScriptDataBuilder;
import com.zw3rk.bean.plutus.uplc.Builtins;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;

/**
 * Plutus V4 step L2 (J4): upstream's V4 encoding test, ported verbatim.
 *
 * <p>The oracle is plutus {@code 261766ad1d582bce8c86bad1af7a3b0e5355b21c} (release 1.71.0.0, the
 * plutus of cardano-ledger {@code 505fa722}, rc-2026w41), {@code
 * plutus-ledger-api/test/Spec/V4/Encoding.hs}. Every expected {@code Data} tree of that file is
 * written below in the same shape and under the same name (its {@code where} fixtures {@code
 * :462-715}); every test case keeps upstream's label and cites its line. The rule the trees pin:
 * {@code PlutusLedgerApi/V4/Contexts.hs}, {@code Tx.hs}, {@code Address.hs}, {@code Time.hs},
 * {@code Ratio.hs} and {@code Value.hs} at that revision. A product type is a Data {@code List} of
 * its fields ({@code makeIsDataSchemaAsList}, or {@code ListEncoded} of the V3 product, which
 * replaces the V3 {@code Constr 0 fields} with {@code List fields}, {@code V4/Internal.hs:18-21});
 * a sum keeps the {@code Constr} index {@code makeIsDataSchemaIndexed} gives it ({@code
 * Contexts.hs:217-226, 273-280, 622-649, 664-674}).
 *
 * <p>Each tree is checked by two routes. Route one, the specification's: the tree is built with
 * bean's {@code Data} primitives ({@link ScriptDataBuilder}) and must be byte-equal to {@link
 * PlutusV4Data}'s output. Route two, independent of bean's primitives: the encoder's output passed
 * through bean's {@code serialiseData} (the canonical re-encoding a script sees) must be byte-equal
 * to the tree encoded by a local copy of plutus's own {@code encodeData} ({@code
 * plutus-core/plutus-core/src/PlutusCore/Data.hs:146-197} at the same revision; a field list is
 * cborg's {@code defaultEncodeList}: {@code 0x80} when empty, else {@code 0x9f … 0xff}), i.e. the
 * bytes the Haskell node's {@code serialise (toData v)} gives.
 *
 * <p>Not ported, because they are not encodings: the {@code fromData}/{@code unsafeFromData} round
 * trips, the "reject legacy constructors" decoding checks ({@code :39, :157-161}), the record
 * accessors, {@code V4.ratio 1 0} ({@code :93}), the asset-class value arithmetic ({@code
 * :121-122}) and the blueprint schemas ({@code :435-460}). The {@code DataV4} ("backed") values
 * have one encoder in bean, so each case checks it once. The "legacy encodings unchanged" case
 * ({@code :427-434}) is checked against the existing V3 helpers in {@code ledger-conway}'s {@code
 * PlutusV3LegacyEncodingTest}; here only its tree relation to the V4 product is pinned.
 */
final class PlutusV4DataEncodingTest {

  // ---- the Data trees of Encoding.hs, and the two routes that encode them ----------------------

  /** A {@code Data} tree as Encoding.hs writes it ({@code V4.Constr/List/Map/I/B}). */
  private sealed interface D permits Constr, Lst, Mp, I, B {}

  private record Constr(long tag, List<D> fields) implements D {}

  private record Lst(List<D> items) implements D {}

  private record Mp(List<List<D>> pairs) implements D {}

  private record I(BigInteger value) implements D {}

  private record B(byte[] bytes) implements D {}

  private static D constr(long tag, D... fields) {
    return new Constr(tag, List.of(fields));
  }

  private static D list(D... items) {
    return new Lst(List.of(items));
  }

  private static D list(List<D> items) {
    return new Lst(items);
  }

  private static List<D> pair(D key, D value) {
    return List.of(key, value);
  }

  @SafeVarargs
  private static D map(List<D>... pairs) {
    return new Mp(List.of(pairs));
  }

  private static D i(long value) {
    return new I(BigInteger.valueOf(value));
  }

  private static D b(String ascii) {
    return new B(ascii(ascii));
  }

  /** Route one: the tree built with bean's {@code Data} primitives. */
  private static byte[] bean(D d) {
    return switch (d) {
      case Constr c ->
          ScriptDataBuilder.constr(c.tag(), c.fields().stream().map(f -> bean(f)).toList());
      case Lst l -> ScriptDataBuilder.list(l.items().stream().map(x -> bean(x)).toList());
      case Mp m ->
          ScriptDataBuilder.map(
              m.pairs().stream().map(p -> new byte[][] {bean(p.get(0)), bean(p.get(1))}).toList());
      case I n -> ScriptDataBuilder.iBig(n.value());
      case B bs -> ScriptDataBuilder.b(bs.bytes());
    };
  }

  /**
   * Route two: plutus's {@code encodeData} ({@code PlutusCore/Data.hs:146-197}), written out again
   * here. Only the forms the vectors need are covered; anything else fails the test.
   */
  private static byte[] plutus(D d) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    plutus(d, out);
    return out.toByteArray();
  }

  private static void plutus(D d, ByteArrayOutputStream out) {
    switch (d) {
      case Constr c -> {
        if (c.tag() >= 0 && c.tag() < 7) {
          head(out, 6, 121 + c.tag()); // :149
        } else if (c.tag() >= 7 && c.tag() < 128) {
          head(out, 6, 1280 + (c.tag() - 7)); // :150
        } else {
          throw new IllegalArgumentException("tag-102 Constr is not used by the vectors");
        }
        plutusList(c.fields(), out);
      }
      case Lst l -> plutusList(l.items(), out); // :163
      case Mp m -> {
        head(out, 5, m.pairs().size()); // :160-162
        for (List<D> p : m.pairs()) {
          plutus(p.get(0), out);
          plutus(p.get(1), out);
        }
      }
      case I n -> { // :173-175, a Word64 magnitude is a plain CBOR integer
        if (n.value().bitLength() >= 64) {
          throw new IllegalArgumentException("bignum is not used by the vectors");
        }
        long v = n.value().longValueExact();
        if (v >= 0) {
          head(out, 0, v);
        } else {
          head(out, 1, -1 - v);
        }
      }
      case B bs -> { // :185-186, up to 64 bytes is one definite string
        if (bs.bytes().length > 64) {
          throw new IllegalArgumentException("chunked bytestring is not used by the vectors");
        }
        head(out, 2, bs.bytes().length);
        out.writeBytes(bs.bytes());
      }
    }
  }

  /** cborg {@code defaultEncodeList}: {@code encodeListLen 0} when empty, else indefinite. */
  private static void plutusList(List<D> items, ByteArrayOutputStream out) {
    if (items.isEmpty()) {
      out.write(0x80);
      return;
    }
    out.write(0x9f);
    for (D item : items) {
      plutus(item, out);
    }
    out.write(0xff);
  }

  /** A CBOR head in its shortest form (cborg's canonical {@code encodeWord}). */
  private static void head(ByteArrayOutputStream out, int major, long n) {
    int m = major << 5;
    if (n < 24) {
      out.write(m | (int) n);
    } else if (n < 0x100) {
      out.write(m | 24);
      out.write((int) n);
    } else if (n < 0x10000) {
      out.write(m | 25);
      out.write((int) (n >> 8));
      out.write((int) n);
    } else if (n < 0x1_0000_0000L) {
      out.write(m | 26);
      for (int s = 24; s >= 0; s -= 8) {
        out.write((int) (n >> s));
      }
    } else {
      out.write(m | 27);
      for (int s = 56; s >= 0; s -= 8) {
        out.write((int) (n >> s));
      }
    }
  }

  /** bean's {@code serialiseData}: the canonical bytes of a {@code Data} value. */
  private static byte[] serialiseData(byte[] data) {
    UplcAst.Const result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.SERIALISE_DATA, List.of(new UplcAst.Const.DataValue(data)));
    return ((UplcAst.Const.ByteStringValue) result).bytes();
  }

  /** The encoder's {@code actual} bytes are the {@code expected} tree, by both routes. */
  private static void assertEncodes(D expected, byte[] actual) {
    HexFormat hex = HexFormat.of();
    assertArrayEquals(
        bean(expected),
        actual,
        () -> "route one (bean primitives): got " + hex.formatHex(actual) + " for " + expected);
    byte[] canonical = serialiseData(actual);
    assertArrayEquals(
        plutus(expected),
        canonical,
        () ->
            "route two (plutus encodeData): got " + hex.formatHex(canonical) + " for " + expected);
  }

  /** {@code assertProduct value fields} ({@code :35-36}): the value is {@code List fields}. */
  private static void assertProduct(byte[] actual, List<D> fields) {
    assertEncodes(list(fields), actual);
  }

  // ---- the where-clause of Encoding.hs: expected trees (:463-715) ------------------------------

  private static final List<D> REFERENCE_FIELDS = List.of(b("transaction"), i(2)); // :465
  private static final D NOTHING_DATA = constr(1); // :471

  private static D justData(D field) { // :472
    return constr(0, field);
  }

  private static final D CREDENTIAL_DATA = constr(0, b("key")); // :473
  private static final D SCRIPT_HASH_DATA = b("script"); // :475
  private static final D SCRIPT_CREDENTIAL_DATA = constr(1, SCRIPT_HASH_DATA); // :478
  private static final D DREP_DATA = constr(0, CREDENTIAL_DATA); // :489
  private static final D DELEGATEE_DATA = constr(2, b("pool"), DREP_DATA); // :493
  private static final D VOTER_DATA = constr(0, SCRIPT_CREDENTIAL_DATA); // :496
  private static final D ACTION_ID_DATA = list(REFERENCE_FIELDS); // :498
  private static final D COMMITTEE_MEMBERS_DATA = map(pair(CREDENTIAL_DATA, i(2))); // :501
  private static final D CONSTITUTION_DATA = list(justData(SCRIPT_HASH_DATA)); // :504
  private static final D CHANGED_PARAMETERS_DATA = map(pair(i(0), i(42))); // :505
  private static final D UPDATE_COMMITTEE_DATA = // :515-518
      constr(
          4,
          justData(ACTION_ID_DATA),
          list(CREDENTIAL_DATA),
          COMMITTEE_MEMBERS_DATA,
          list(i(1), i(2)));
  private static final D PROPOSAL_DATA =
      list(i(17), CREDENTIAL_DATA, UPDATE_COMMITTEE_DATA); // :521

  private static D assetMapData(long amount) { // :530
    return map(pair(b("currency"), map(pair(b("token"), i(amount)))));
  }

  private static final D DATUM_DATA = i(15); // :535
  private static final D ADDRESS_DATA = list(CREDENTIAL_DATA, justData(CREDENTIAL_DATA)); // :539
  private static final D OUTPUT_DATA = // :542
      list(ADDRESS_DATA, assetMapData(6), constr(2, DATUM_DATA), justData(SCRIPT_HASH_DATA));

  private static D inputData(long index) { // :545
    return list(list(b("transaction"), i(index)), OUTPUT_DATA);
  }

  private static final D TIME_RANGE_DATA = list(justData(i(100)), justData(i(200))); // :548
  private static final D CERTIFICATE_DATA = constr(0, CREDENTIAL_DATA, i(7)); // :551

  private static D balancesData(long lower, long upper) { // :561
    return map(pair(CREDENTIAL_DATA, constr(2, i(lower), i(upper))));
  }

  private static D credentialAmountData(long amount) { // :562
    return map(pair(CREDENTIAL_DATA, i(amount)));
  }

  private static final D PURPOSE_DATA = constr(6, SCRIPT_HASH_DATA, i(14)); // :565
  private static final D VOTES_DATA = // :569
      map(pair(VOTER_DATA, map(pair(ACTION_ID_DATA, constr(1)))));

  private static final List<D> TX_INFO_FIELDS = // :614-634
      List.of(
          b("transaction"),
          justData(i(3)),
          list(inputData(2)),
          list(inputData(3)),
          list(OUTPUT_DATA),
          assetMapData(11),
          list(CERTIFICATE_DATA),
          credentialAmountData(8),
          credentialAmountData(9),
          balancesData(10, 20),
          TIME_RANGE_DATA,
          list(CREDENTIAL_DATA),
          map(pair(SCRIPT_CREDENTIAL_DATA, justData(DATUM_DATA))),
          map(pair(PURPOSE_DATA, i(24))),
          map(pair(b("datum"), DATUM_DATA)),
          VOTES_DATA,
          list(PROPOSAL_DATA),
          justData(i(18)),
          i(19));

  private static final List<D> SIMPLIFIED_FIELDS = // :677-696
      List.of(
          list(b("transaction")),
          list(inputData(2)),
          list(inputData(3)),
          list(OUTPUT_DATA),
          assetMapData(12),
          assetMapData(-13),
          list(CERTIFICATE_DATA),
          credentialAmountData(8),
          credentialAmountData(9),
          TIME_RANGE_DATA,
          list(CREDENTIAL_DATA),
          list(SCRIPT_CREDENTIAL_DATA),
          list(SCRIPT_HASH_DATA),
          map(pair(b("datum"), DATUM_DATA)),
          VOTES_DATA,
          list(PROPOSAL_DATA),
          justData(i(18)),
          i(19));

  private static final List<D> TOP_INFO_FIELDS = // :704-709
      List.of(
          list(list(TX_INFO_FIELDS)),
          map(pair(b("transaction"), DATUM_DATA)),
          balancesData(31, 32),
          list(SIMPLIFIED_FIELDS));

  private static final D SCRIPT_INFO_DATA = // :712
      constr(6, i(25), justData(list(TOP_INFO_FIELDS)));
  private static final List<D> CONTEXT_FIELDS = // :715
      List.of(list(TX_INFO_FIELDS), i(24), SCRIPT_INFO_DATA, SCRIPT_HASH_DATA);

  // ---- the where-clause of Encoding.hs: the values, built with the encoders under test ---------

  private static byte[] ascii(String s) {
    return s.getBytes(StandardCharsets.US_ASCII);
  }

  private static BigInteger lovelace(long n) {
    return BigInteger.valueOf(n);
  }

  private static byte[][] kv(byte[] key, byte[] value) {
    return new byte[][] {key, value};
  }

  /** A map field's pairs, in this order. */
  private static List<byte[][]> pairs(byte[][]... kvs) {
    return List.of(kvs);
  }

  private static final byte[] TX_ID = ascii("transaction"); // :463
  private static final byte[] CREDENTIAL = PlutusV4Data.pubKeyCredential(ascii("key")); // :469
  private static final byte[] SCRIPT_HASH = ascii("script"); // :474
  private static final byte[] SCRIPT_CREDENTIAL =
      PlutusV4Data.scriptCredential(SCRIPT_HASH); // :476
  // AccountId, ColdCommitteeCredential and DRepCredential are newtypes over Credential with the
  // newtype's ToData (Address.hs:48-60, V3 Contexts): the same Data (:479-486).
  private static final byte[] ACCOUNT = CREDENTIAL; // :479
  private static final byte[] COLD_CREDENTIAL = CREDENTIAL; // :481
  private static final byte[] HOT_CREDENTIAL = SCRIPT_CREDENTIAL; // :483
  private static final byte[] DREP_CREDENTIAL = CREDENTIAL; // :485
  private static final byte[] DREP = ScriptDataBuilder.drep(DREP_CREDENTIAL); // :487
  private static final byte[] POOL_KEY = ascii("pool"); // :490
  private static final byte[] DELEGATEE = ScriptDataBuilder.delegStakeVote(POOL_KEY, DREP); // :491
  private static final byte[] VOTER = ScriptDataBuilder.committeeVoter(HOT_CREDENTIAL); // :494
  private static final byte[] ACTION_ID = PlutusV4Data.governanceActionId(TX_ID, 2); // :466
  private static final byte[] VERSION = PlutusV4Data.protocolVersion(11, 0); // :467
  private static final byte[] QUORUM = PlutusV4Data.rational(Ratio.of(1, 2)); // :468
  private static final List<byte[][]> COMMITTEE_MEMBERS = // :499
      pairs(kv(COLD_CREDENTIAL, ScriptDataBuilder.i(2)));
  private static final byte[] CONSTITUTION = // :502
      PlutusV4Data.constitution(Optional.of(SCRIPT_HASH));
  // ChangedParameters is a newtype over BuiltinData: the raw Data, placed as it is (:505-506).
  private static final byte[] CHANGED_PARAMETERS =
      ScriptDataBuilder.map(pairs(kv(ScriptDataBuilder.i(0), ScriptDataBuilder.i(42))));
  private static final byte[] UPDATE_COMMITTEE = // :508
      PlutusV4Data.updateCommittee(
          Optional.of(ACTION_ID), List.of(COLD_CREDENTIAL), COMMITTEE_MEMBERS, QUORUM);
  private static final byte[] PROPOSAL = // :519
      PlutusV4Data.proposalProcedure(lovelace(17), CREDENTIAL, UPDATE_COMMITTEE);
  private static final byte[] REFERENCE = PlutusV4Data.txOutRef(TX_ID, 2); // :522
  private static final byte[] CURRENCY = ascii("currency"); // :524
  private static final byte[] TOKEN = ascii("token"); // :526

  /** {@code V4.singleton currency token amount}, as a bundle of one asset. */
  private static MultiAsset assets(long amount) {
    return new MultiAsset(Map.of(new AssetId(CURRENCY, TOKEN), BigInteger.valueOf(amount)));
  }

  /** {@code value} ({@code :528}): a {@code Value} with no ada entry. */
  private static final byte[] VALUE = ScriptDataBuilder.value(0, assets(6), false);

  /** {@code mintValue amount} ({@code :531}): a V3 {@code MintValue}. */
  private static byte[] mintValue(long amount) {
    return ScriptDataBuilder.mintValueV3(assets(amount));
  }

  private static final byte[] DATUM_HASH = ascii("datum"); // :534
  private static final byte[] DATUM = ScriptDataBuilder.i(15); // :535-536
  private static final byte[] ADDRESS = // :537
      PlutusV4Data.address(CREDENTIAL, Optional.of(ACCOUNT));
  private static final byte[] OUTPUT = // :540
      PlutusV4Data.txOut(
          ADDRESS, VALUE, ScriptDataBuilder.outputDatumInline(DATUM), Optional.of(SCRIPT_HASH));

  private static byte[] input(long index) { // :543
    return PlutusV4Data.txInInfo(PlutusV4Data.txOutRef(TX_ID, index), OUTPUT);
  }

  private static final byte[] TIME_RANGE = // :546
      PlutusV4Data.posixTimeRange(OptionalLong.of(100), OptionalLong.of(200));
  private static final byte[] CERTIFICATE = // :549
      PlutusV4Data.txCertRegAccount(ACCOUNT, lovelace(7));

  private static List<byte[][]> balances(long lower, long upper) { // :552-554
    return pairs(
        kv(ACCOUNT, PlutusV4Data.accountBalanceBothBounds(lovelace(lower), lovelace(upper))));
  }

  private static final byte[] PURPOSE = PlutusV4Data.guarding(SCRIPT_HASH, 14); // :563
  private static final byte[] REDEEMER = ScriptDataBuilder.i(24); // :566
  private static final List<byte[][]> VOTES = // :567
      pairs(
          kv(
              VOTER,
              ScriptDataBuilder.map(
                  pairs(kv(ACTION_ID, ScriptDataBuilder.vote(Governance.Vote.YES))))));

  private static final PlutusV4Data.TxInfo TX_INFO = // :570-591
      new PlutusV4Data.TxInfo(
          TX_ID,
          OptionalLong.of(3),
          List.of(input(2)),
          List.of(input(3)),
          List.of(OUTPUT),
          mintValue(11),
          List.of(CERTIFICATE),
          pairs(kv(CREDENTIAL, ScriptDataBuilder.i(8))),
          pairs(kv(CREDENTIAL, ScriptDataBuilder.i(9))),
          balances(10, 20),
          TIME_RANGE,
          List.of(CREDENTIAL),
          pairs(kv(SCRIPT_CREDENTIAL, ScriptDataBuilder.just(DATUM))),
          pairs(kv(PURPOSE, REDEEMER)),
          pairs(kv(ScriptDataBuilder.b(DATUM_HASH), DATUM)),
          VOTES,
          List.of(PROPOSAL),
          Optional.of(lovelace(18)),
          lovelace(19));

  private static final PlutusV4Data.TopTxInfoSimplified SIMPLIFIED = // :635-655
      new PlutusV4Data.TopTxInfoSimplified(
          List.of(TX_ID),
          List.of(input(2)),
          List.of(input(3)),
          List.of(OUTPUT),
          mintValue(12),
          mintValue(-13),
          List.of(CERTIFICATE),
          pairs(kv(CREDENTIAL, ScriptDataBuilder.i(8))),
          pairs(kv(CREDENTIAL, ScriptDataBuilder.i(9))),
          TIME_RANGE,
          List.of(CREDENTIAL),
          List.of(SCRIPT_CREDENTIAL),
          List.of(SCRIPT_HASH),
          pairs(kv(ScriptDataBuilder.b(DATUM_HASH), DATUM)),
          VOTES,
          List.of(PROPOSAL),
          Optional.of(lovelace(18)),
          lovelace(19));

  private static final byte[] TOP_INFO = // :697
      PlutusV4Data.topTxInfo(
          List.of(TX_INFO.toData()),
          pairs(kv(ScriptDataBuilder.b(TX_ID), DATUM)),
          balances(31, 32),
          SIMPLIFIED.toData());
  private static final byte[] SCRIPT_INFO = // :710
      PlutusV4Data.guardingScript(25, Optional.of(TOP_INFO));
  private static final byte[] CONTEXT = // :713
      PlutusV4Data.scriptContext(TX_INFO.toData(), REDEEMER, SCRIPT_INFO, SCRIPT_HASH);

  // ---- testGroup "V4 list encoding" (:69-461) --------------------------------------------------

  /** "transaction reference" ({@code :73-77}). */
  @Test
  void transactionReference() {
    assertProduct(PlutusV4Data.txOutRef(TX_ID, 2), REFERENCE_FIELDS);
  }

  /** "governance action identifier" ({@code :78-81}). */
  @Test
  void governanceActionIdentifier() {
    assertProduct(ACTION_ID, REFERENCE_FIELDS);
  }

  /** "protocol version" ({@code :82-85}). */
  @Test
  void protocolVersion() {
    assertProduct(VERSION, List.of(i(11), i(0)));
  }

  /** "constitution" ({@code :86-88}). */
  @Test
  void constitution() {
    assertProduct(PlutusV4Data.constitution(Optional.empty()), List.of(NOTHING_DATA));
  }

  /**
   * "rational" ({@code :89-93}). {@code fromData (List [I 2, I 4]) == Just quorum} is a decoder
   * check; its encoder analogue is that a {@code Ratio} is always the reduced value plutus-tx's
   * {@code unsafeRatio} would hold, so 2/4 encodes as {@code [I 1, I 2]} too.
   */
  @Test
  void rational() {
    assertProduct(QUORUM, List.of(i(1), i(2)));
    assertProduct(PlutusV4Data.rational(Ratio.of(2, 4)), List.of(i(1), i(2)));
  }

  /** "committee and nested quorum" ({@code :94-98}). */
  @Test
  void committeeAndNestedQuorum() {
    assertProduct(PlutusV4Data.committee(List.of(), QUORUM), List.of(map(), list(i(1), i(2))));
  }

  /** "proposal and nested governance products" ({@code :99-115}). */
  @Test
  void proposalAndNestedGovernanceProducts() {
    byte[] action = PlutusV4Data.hardForkInitiation(Optional.of(ACTION_ID), VERSION);
    List<D> fields =
        List.of(
            i(10),
            CREDENTIAL_DATA,
            constr(1, constr(0, list(REFERENCE_FIELDS)), list(i(11), i(0))));
    assertProduct(PlutusV4Data.proposalProcedure(lovelace(10), CREDENTIAL, action), fields);
    assertEncodes(constr(1, constr(0, list(REFERENCE_FIELDS)), list(i(11), i(0))), action);
    assertEncodes(
        constr(5, NOTHING_DATA, list(NOTHING_DATA)),
        PlutusV4Data.newConstitution(
            Optional.empty(), PlutusV4Data.constitution(Optional.empty())));
  }

  /** "asset class" ({@code :116-122}). */
  @Test
  void assetClass() {
    assertProduct(PlutusV4Data.assetClass(CURRENCY, TOKEN), List.of(b("currency"), b("token")));
  }

  /** "nested transaction input and spending purpose" ({@code :123-136}). */
  @Test
  void nestedTransactionInputAndSpendingPurpose() {
    byte[] unstakedAddress = PlutusV4Data.address(CREDENTIAL, Optional.empty());
    byte[] emptyOutput =
        PlutusV4Data.txOut(
            unstakedAddress,
            ScriptDataBuilder.value(0, MultiAsset.EMPTY, false),
            ScriptDataBuilder.noOutputDatum(),
            Optional.empty());
    D unstakedAddressData = list(CREDENTIAL_DATA, NOTHING_DATA);
    D emptyOutputData = list(unstakedAddressData, map(), constr(0), NOTHING_DATA);
    assertProduct(unstakedAddress, List.of(CREDENTIAL_DATA, NOTHING_DATA));
    assertProduct(emptyOutput, List.of(unstakedAddressData, map(), constr(0), NOTHING_DATA));
    assertProduct(
        PlutusV4Data.txInInfo(REFERENCE, emptyOutput),
        List.of(list(REFERENCE_FIELDS), emptyOutputData));
    assertEncodes(
        constr(1, list(REFERENCE_FIELDS), NOTHING_DATA),
        PlutusV4Data.spendingScript(REFERENCE, Optional.empty()));
  }

  /** "time range" ({@code :137-139}). */
  @Test
  void timeRange() {
    assertProduct(
        PlutusV4Data.posixTimeRange(OptionalLong.empty(), OptionalLong.empty()),
        List.of(NOTHING_DATA, NOTHING_DATA));
  }

  /** testGroup "populated products" ({@code :140-162}). */
  @Nested
  final class PopulatedProducts {

    @Test
    void address() { // :142
      assertEncodes(ADDRESS_DATA, ADDRESS);
    }

    @Test
    void transactionOutput() { // :143
      assertEncodes(OUTPUT_DATA, OUTPUT);
    }

    @Test
    void transactionInput() { // :144
      assertEncodes(inputData(2), input(2));
    }

    @Test
    void timeRange() { // :145
      assertEncodes(TIME_RANGE_DATA, TIME_RANGE);
    }

    @Test
    void constitution() { // :146
      assertEncodes(CONSTITUTION_DATA, CONSTITUTION);
    }

    @Test
    void committee() { // :147-151
      assertEncodes(
          list(COMMITTEE_MEMBERS_DATA, list(i(1), i(2))),
          PlutusV4Data.committee(COMMITTEE_MEMBERS, QUORUM));
    }

    @Test
    void proposal() { // :152
      assertEncodes(PROPOSAL_DATA, PROPOSAL);
    }

    @Test
    void transactionInfo() { // :153
      assertEncodes(list(TX_INFO_FIELDS), TX_INFO.toData());
    }

    @Test
    void simplifiedTopTransactionInfo() { // :154
      assertEncodes(list(SIMPLIFIED_FIELDS), SIMPLIFIED.toData());
    }

    @Test
    void topTransactionInfo() { // :155
      assertEncodes(list(TOP_INFO_FIELDS), TOP_INFO);
    }

    @Test
    void scriptContext() { // :156
      assertEncodes(list(CONTEXT_FIELDS), CONTEXT);
    }
  }

  /** encodingTests "governance actions" ({@code :163-192}). */
  @Nested
  final class GovernanceActions {

    @Test
    void parameterChange() { // :166-170
      assertEncodes(
          constr(0, justData(ACTION_ID_DATA), CHANGED_PARAMETERS_DATA, justData(SCRIPT_HASH_DATA)),
          PlutusV4Data.parameterChange(
              Optional.of(ACTION_ID), CHANGED_PARAMETERS, Optional.of(SCRIPT_HASH)));
    }

    @Test
    void hardFork() { // :172-176
      assertEncodes(
          constr(1, justData(ACTION_ID_DATA), list(i(11), i(0))),
          PlutusV4Data.hardForkInitiation(Optional.of(ACTION_ID), VERSION));
    }

    @Test
    void treasuryWithdrawals() { // :178-182
      assertEncodes(
          constr(2, credentialAmountData(8), justData(SCRIPT_HASH_DATA)),
          PlutusV4Data.treasuryWithdrawals(
              pairs(kv(CREDENTIAL, ScriptDataBuilder.i(8))), Optional.of(SCRIPT_HASH)));
    }

    @Test
    void noConfidence() { // :183
      assertEncodes(constr(3, NOTHING_DATA), PlutusV4Data.noConfidence(Optional.empty()));
    }

    @Test
    void updateCommittee() { // :184
      assertEncodes(UPDATE_COMMITTEE_DATA, UPDATE_COMMITTEE);
    }

    @Test
    void newConstitution() { // :186-190
      assertEncodes(
          constr(5, justData(ACTION_ID_DATA), CONSTITUTION_DATA),
          PlutusV4Data.newConstitution(Optional.of(ACTION_ID), CONSTITUTION));
    }

    @Test
    void information() { // :191
      assertEncodes(constr(6), PlutusV4Data.infoAction());
    }
  }

  /** encodingTests "account balance intervals" ({@code :193-219}). */
  @Nested
  final class AccountBalanceIntervals {

    @Test
    void lower() { // :196-199
      assertEncodes(constr(0, i(10)), PlutusV4Data.accountBalanceLowerBound(lovelace(10)));
    }

    @Test
    void upper() { // :202-205
      assertEncodes(constr(1, i(20)), PlutusV4Data.accountBalanceUpperBound(lovelace(20)));
    }

    @Test
    void both() { // :208-211
      assertEncodes(
          constr(2, i(10), i(20)),
          PlutusV4Data.accountBalanceBothBounds(lovelace(10), lovelace(20)));
    }

    @Test
    void exact() { // :214-217
      assertEncodes(constr(3, i(30)), PlutusV4Data.accountBalanceExact(lovelace(30)));
    }
  }

  /** encodingTests "certificates" ({@code :220-283}). */
  @Nested
  final class Certificates {

    @Test
    void registerAccount() { // :222
      assertEncodes(CERTIFICATE_DATA, CERTIFICATE);
    }

    @Test
    void unregisterAccount() { // :224-227
      assertEncodes(
          constr(1, CREDENTIAL_DATA, i(8)), PlutusV4Data.txCertUnRegAccount(ACCOUNT, lovelace(8)));
    }

    @Test
    void delegateAccount() { // :230-233
      assertEncodes(
          constr(2, CREDENTIAL_DATA, DELEGATEE_DATA),
          PlutusV4Data.txCertDelegAccount(ACCOUNT, DELEGATEE));
    }

    @Test
    void registerAndDelegateAccount() { // :236-239
      assertEncodes(
          constr(3, CREDENTIAL_DATA, DELEGATEE_DATA, i(9)),
          PlutusV4Data.txCertRegAccountDeleg(ACCOUNT, DELEGATEE, lovelace(9)));
    }

    @Test
    void registerDRep() { // :242-245
      assertEncodes(
          constr(4, CREDENTIAL_DATA, i(10)),
          PlutusV4Data.txCertRegDRep(DREP_CREDENTIAL, lovelace(10)));
    }

    @Test
    void updateDRep() { // :248-251
      assertEncodes(constr(5, CREDENTIAL_DATA), PlutusV4Data.txCertUpdateDRep(DREP_CREDENTIAL));
    }

    @Test
    void unregisterDRep() { // :254-257
      assertEncodes(
          constr(6, CREDENTIAL_DATA, i(11)),
          PlutusV4Data.txCertUnRegDRep(DREP_CREDENTIAL, lovelace(11)));
    }

    @Test
    void registerPool() { // :260-263
      assertEncodes(
          constr(7, b("pool"), b("vrf")), PlutusV4Data.txCertPoolRegister(POOL_KEY, ascii("vrf")));
    }

    @Test
    void retirePool() { // :266-269
      assertEncodes(
          constr(8, b("pool"), i(12)),
          PlutusV4Data.txCertPoolRetire(POOL_KEY, BigInteger.valueOf(12)));
    }

    @Test
    void authorizeHotCommittee() { // :272-275
      assertEncodes(
          constr(9, CREDENTIAL_DATA, SCRIPT_CREDENTIAL_DATA),
          PlutusV4Data.txCertAuthHotCommittee(COLD_CREDENTIAL, HOT_CREDENTIAL));
    }

    @Test
    void resignColdCommittee() { // :278-281
      assertEncodes(
          constr(10, CREDENTIAL_DATA), PlutusV4Data.txCertResignColdCommittee(COLD_CREDENTIAL));
    }
  }

  /** encodingTests "script purposes" ({@code :284-323}): every arm carries the hash first. */
  @Nested
  final class ScriptPurposes {

    @Test
    void minting() { // :287-290
      assertEncodes(
          constr(0, SCRIPT_HASH_DATA, b("currency")), PlutusV4Data.minting(SCRIPT_HASH, CURRENCY));
    }

    @Test
    void spending() { // :293-296
      assertEncodes(
          constr(1, SCRIPT_HASH_DATA, list(REFERENCE_FIELDS)),
          PlutusV4Data.spending(SCRIPT_HASH, REFERENCE));
    }

    @Test
    void withdrawing() { // :299-302
      assertEncodes(
          constr(2, SCRIPT_HASH_DATA, CREDENTIAL_DATA),
          PlutusV4Data.withdrawing(SCRIPT_HASH, CREDENTIAL));
    }

    @Test
    void certifying() { // :305-308
      assertEncodes(
          constr(3, SCRIPT_HASH_DATA, i(3), CERTIFICATE_DATA),
          PlutusV4Data.certifying(SCRIPT_HASH, 3, CERTIFICATE));
    }

    @Test
    void voting() { // :311-314
      assertEncodes(
          constr(4, SCRIPT_HASH_DATA, VOTER_DATA), PlutusV4Data.voting(SCRIPT_HASH, VOTER));
    }

    @Test
    void proposing() { // :317-320
      assertEncodes(
          constr(5, SCRIPT_HASH_DATA, i(4), PROPOSAL_DATA),
          PlutusV4Data.proposing(SCRIPT_HASH, 4, PROPOSAL));
    }

    @Test
    void guarding() { // :322
      assertEncodes(PURPOSE_DATA, PURPOSE);
    }
  }

  /** encodingTests "script info" ({@code :324-370}): no hash (it is the context's field 3). */
  @Nested
  final class ScriptInfos {

    @Test
    void minting() { // :327-330
      assertEncodes(constr(0, b("currency")), PlutusV4Data.mintingScript(CURRENCY));
    }

    @Test
    void spendingWithoutDatum() { // :333-336
      assertEncodes(
          constr(1, list(REFERENCE_FIELDS), NOTHING_DATA),
          PlutusV4Data.spendingScript(REFERENCE, Optional.empty()));
    }

    @Test
    void spendingWithDatum() { // :339-342
      assertEncodes(
          constr(1, list(REFERENCE_FIELDS), justData(DATUM_DATA)),
          PlutusV4Data.spendingScript(REFERENCE, Optional.of(DATUM)));
    }

    @Test
    void withdrawing() { // :345-348
      assertEncodes(constr(2, CREDENTIAL_DATA), PlutusV4Data.withdrawingScript(ACCOUNT));
    }

    @Test
    void certifying() { // :351-354
      assertEncodes(
          constr(3, i(3), CERTIFICATE_DATA), PlutusV4Data.certifyingScript(3, CERTIFICATE));
    }

    @Test
    void voting() { // :356
      assertEncodes(constr(4, VOTER_DATA), PlutusV4Data.votingScript(VOTER));
    }

    @Test
    void proposing() { // :358-361
      assertEncodes(constr(5, i(4), PROPOSAL_DATA), PlutusV4Data.proposingScript(4, PROPOSAL));
    }

    @Test
    void subTransactionGuard() { // :364-367
      assertEncodes(
          constr(6, i(25), NOTHING_DATA), PlutusV4Data.guardingScript(25, Optional.empty()));
    }

    @Test
    void topLevelGuard() { // :369
      assertEncodes(SCRIPT_INFO_DATA, SCRIPT_INFO);
    }
  }

  /** encodingTests "credentials" ({@code :371-375}). */
  @Nested
  final class Credentials {

    @Test
    void publicKey() { // :373
      assertEncodes(CREDENTIAL_DATA, CREDENTIAL);
    }

    @Test
    void script() { // :374
      assertEncodes(SCRIPT_CREDENTIAL_DATA, SCRIPT_CREDENTIAL);
    }

    /** A ledger {@link Credential} encodes as the constructor of its kind. */
    @Test
    void ledgerCredentialIsTheConstructorOfItsKind() {
      byte[] hash = new byte[28];
      Arrays.fill(hash, (byte) 0x5a);
      assertArrayEquals(
          PlutusV4Data.pubKeyCredential(hash),
          ScriptDataBuilder.credential(Credential.keyHash(hash)));
      assertArrayEquals(
          PlutusV4Data.scriptCredential(hash),
          ScriptDataBuilder.credential(Credential.scriptHash(hash)));
    }
  }

  /** encodingTests "output datum" ({@code :376-381}), the V2 sum the V4 output reuses. */
  @Nested
  final class OutputDatums {

    @Test
    void none() { // :378
      assertEncodes(constr(0), ScriptDataBuilder.noOutputDatum());
    }

    @Test
    void hash() { // :379
      assertEncodes(constr(1, b("datum")), ScriptDataBuilder.outputDatumHash(DATUM_HASH));
    }

    @Test
    void inline() { // :380
      assertEncodes(constr(2, DATUM_DATA), ScriptDataBuilder.outputDatumInline(DATUM));
    }
  }

  /** encodingTests "DRep" ({@code :382-387}). */
  @Nested
  final class DReps {

    @Test
    void credential() { // :384
      assertEncodes(DREP_DATA, DREP);
    }

    @Test
    void abstain() { // :385
      assertEncodes(constr(1), ScriptDataBuilder.drepAlwaysAbstain());
    }

    @Test
    void noConfidence() { // :386
      assertEncodes(constr(2), ScriptDataBuilder.drepAlwaysNoConfidence());
    }
  }

  /** encodingTests "delegatees" ({@code :388-393}). */
  @Nested
  final class Delegatees {

    @Test
    void stake() { // :390
      assertEncodes(constr(0, b("pool")), ScriptDataBuilder.delegStake(POOL_KEY));
    }

    @Test
    void vote() { // :391
      assertEncodes(constr(1, DREP_DATA), ScriptDataBuilder.delegVote(DREP));
    }

    @Test
    void stakeAndVote() { // :392
      assertEncodes(DELEGATEE_DATA, DELEGATEE);
    }
  }

  /** encodingTests "voters" ({@code :394-404}). */
  @Nested
  final class Voters {

    @Test
    void committee() { // :396
      assertEncodes(VOTER_DATA, VOTER);
    }

    @Test
    void dRep() { // :398-401
      assertEncodes(constr(1, CREDENTIAL_DATA), ScriptDataBuilder.drepVoter(DREP_CREDENTIAL));
    }

    @Test
    void stakePool() { // :403
      assertEncodes(constr(2, b("pool")), ScriptDataBuilder.stakePoolVoter(POOL_KEY));
    }
  }

  /** encodingTests "votes" ({@code :405-410}). */
  @Nested
  final class Votes {

    @Test
    void no() { // :407
      assertEncodes(constr(0), ScriptDataBuilder.vote(Governance.Vote.NO));
    }

    @Test
    void yes() { // :408
      assertEncodes(constr(1), ScriptDataBuilder.vote(Governance.Vote.YES));
    }

    @Test
    void abstain() { // :409
      assertEncodes(constr(2), ScriptDataBuilder.vote(Governance.Vote.ABSTAIN));
    }
  }

  /**
   * testGroup "transparent wrappers" ({@code :411-426}): a newtype's {@code Data} is its content's,
   * so each wrapper is checked where the V4 encoders place it.
   */
  @Nested
  final class TransparentWrappers {

    @Test
    void accountId() { // :413, the account of a withdrawing script
      assertEncodes(constr(2, CREDENTIAL_DATA), PlutusV4Data.withdrawingScript(ACCOUNT));
      assertEncodes(CREDENTIAL_DATA, ACCOUNT);
    }

    @Test
    void accountBalanceIntervals() { // :414
      assertEncodes(balancesData(10, 20), PlutusV4Data.accountBalanceIntervals(balances(10, 20)));
    }

    @Test
    void coldCommitteeCredential() { // :415
      assertEncodes(CREDENTIAL_DATA, COLD_CREDENTIAL);
    }

    @Test
    void hotCommitteeCredential() { // :416
      assertEncodes(SCRIPT_CREDENTIAL_DATA, HOT_CREDENTIAL);
    }

    @Test
    void dRepCredential() { // :417
      assertEncodes(CREDENTIAL_DATA, DREP_CREDENTIAL);
    }

    @Test
    void changedParameters() { // :418, placed in a ParameterChange as it is
      assertEncodes(
          constr(0, NOTHING_DATA, CHANGED_PARAMETERS_DATA, NOTHING_DATA),
          PlutusV4Data.parameterChange(Optional.empty(), CHANGED_PARAMETERS, Optional.empty()));
    }

    @Test
    void transactionId() { // :419, a bare B as the first field of a TxOutRef and the TxInfo
      assertEncodes(list(b("transaction"), i(0)), PlutusV4Data.txOutRef(TX_ID, 0));
    }

    @Test
    void time() { // :420, a bare I inside the Maybe of a time range
      assertEncodes(
          list(justData(i(100)), NOTHING_DATA),
          PlutusV4Data.posixTimeRange(OptionalLong.of(100), OptionalLong.empty()));
    }

    @Test
    void currencySymbol() { // :421
      assertEncodes(constr(0, b("currency")), PlutusV4Data.mintingScript(CURRENCY));
    }

    @Test
    void tokenName() { // :422
      assertEncodes(list(b("currency"), b("token")), PlutusV4Data.assetClass(CURRENCY, TOKEN));
    }

    @Test
    void lovelace() { // :423, a bare I as a deposit
      assertEncodes(
          constr(0, CREDENTIAL_DATA, i(10)),
          PlutusV4Data.txCertRegAccount(ACCOUNT, BigInteger.TEN));
    }

    @Test
    void value() { // :424
      assertEncodes(assetMapData(6), VALUE);
    }

    @Test
    void mintValue() { // :425
      assertEncodes(assetMapData(11), ScriptDataBuilder.mintValueV3(assets(11)));
    }
  }

  /**
   * "legacy encodings unchanged" ({@code :427-434}): the V3 products are {@code Constr 0 fields};
   * the V4 products wrapping them are {@code List} of the same fields ({@code ListEncoded}, {@code
   * V4/Internal.hs:18-21}). bean's V3 helpers are checked against the {@code Constr 0} trees in
   * {@code ledger-conway}'s {@code PlutusV3LegacyEncodingTest}; here the six V4 products are the
   * {@code List} of exactly those fields.
   */
  @Test
  void legacyEncodingsUnchanged() {
    assertProduct(PlutusV4Data.txOutRef(TX_ID, 2), REFERENCE_FIELDS);
    assertProduct(PlutusV4Data.governanceActionId(TX_ID, 2), REFERENCE_FIELDS);
    assertProduct(PlutusV4Data.protocolVersion(11, 0), List.of(i(11), i(0)));
    assertProduct(PlutusV4Data.constitution(Optional.empty()), List.of(NOTHING_DATA));
    assertProduct(PlutusV4Data.rational(Ratio.of(1, 2)), List.of(i(1), i(2)));
    assertProduct(PlutusV4Data.assetClass(CURRENCY, TOKEN), List.of(b("currency"), b("token")));
  }
}
