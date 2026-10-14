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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * A1: the Plutus {@code Address} of a pointer address carries {@code Just (StakingPtr slot txIx
 * certIx)}, for created outputs, spent inputs and reference inputs, in a V1, V2 and V3 context.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}: {@code transStakeReference (StakeRefPtr (Ptr
 * (SlotNo32 slot) (TxIx txIx) (CertIx certIx))) = Just (PV1.StakingPtr (toInteger slot) (toInteger
 * txIx) (toInteger certIx))} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/
 * TxInfo.hs:133-137}), put on the address by {@code transAddr} ({@code TxInfo.hs:147-151}), which
 * every version's output translation calls on {@code txOut ^. addrTxOutL} ({@code
 * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Plutus/TxInfo.hs:316}, {@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/TxInfo.hs:160}). That address is the decompacted
 * one: {@code decompactAddr} reads the pointer with {@code decodePtrLenient} ({@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:431-433, 780-788}), whose {@code
 * mkPtrNormalized} turns a pointer with a field outside {@code Word32}/{@code Word16}/{@code
 * Word16} into {@code Ptr 0 0 0} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/
 * Credential.hs:279-285}). {@code StakingPtr} is constructor 1 of {@code StakingCredential}
 * (plutus-ledger-api {@code PlutusLedgerApi/V1/Credential.hs}).
 *
 * <p>bean encoded {@code Nothing} for every pointer address, so a script saw another address than
 * the one the Haskell node hands it.
 */
final class Regression_a1_pointer_address_staking_ptr_in_script_context {

  private static final HexFormat HEX = HexFormat.of();

  // ---- a minimal Plutus Data reader, rendered as text ---------------------------------------

  /** One Data node as text: {@code C<tag>[..]}, {@code L[..]}, {@code M[k=v,..]}, I:n, B:hex. */
  private static String render(CborReader r) {
    switch (r.peekMajorType()) {
      case 6 -> {
        long tag = r.readTag();
        if (tag == 2) {
          return "I:" + new BigInteger(1, r.readByteString().toArray(ValueLayout.JAVA_BYTE));
        }
        long constructor = tag >= 1280 ? tag - 1280 + 7 : tag - 121;
        return "C" + constructor + items(r);
      }
      case 0, 1 -> {
        return "I:" + r.readBigInteger();
      }
      case 2 -> {
        return "B:" + HEX.formatHex(r.readByteString().toArray(ValueLayout.JAVA_BYTE));
      }
      case 4 -> {
        return "L" + items(r);
      }
      case 5 -> {
        long n = r.readMapHeader();
        List<String> pairs = new ArrayList<>();
        for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
          pairs.add(render(r) + "=" + render(r));
        }
        return "M" + pairs;
      }
      default -> throw new IllegalStateException("unexpected major type " + r.peekMajorType());
    }
  }

  private static String items(CborReader r) {
    long n = r.readArrayHeader();
    List<String> items = new ArrayList<>();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      items.add(render(r));
    }
    return items.toString().replace(", ", ",");
  }

  /** The raw fields of a {@code Constr} / the raw items of a list, each still CBOR. */
  private static List<byte[]> children(byte[] data) {
    CborReader r = new CborReader(MemorySegment.ofArray(data));
    if (r.peekMajorType() == 6) {
      r.readTag();
    }
    long n = r.readArrayHeader();
    List<byte[]> out = new ArrayList<>();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      out.add(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    }
    return out;
  }

  private static String render(byte[] data) {
    return render(new CborReader(MemorySegment.ofArray(data)));
  }

  // ---- fixtures -----------------------------------------------------------------------------

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] concat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] part : parts) {
      out.writeBytes(part);
    }
    return out.toByteArray();
  }

  /** CIP-19 pointer vector: key payment {@code 9493…2c8e}, pointer (2498243, 27, 3), testnet. */
  private static final byte[] CIP19_POINTER =
      HEX.parseHex("409493315cd92eb5d8c4304e67b7e16ae36d61d34502694657811a2c8e8198bd431b03");

  private static final String CIP19_PAYMENT =
      "9493315cd92eb5d8c4304e67b7e16ae36d61d34502694657811a2c8e";

  /**
   * A real mainnet pointer output (tx {@code ec11f77ab9b867a4…#0}, epoch 403, Babbage): script
   * payment {@code c37b…542f}, the same pointer (2498243, 27, 3).
   */
  private static final byte[] MAINNET_SCRIPT_POINTER =
      HEX.parseHex("51c37b1b5dc0669f1d3c61a6fddb2e8fde96be87b881c60bce8e8d542f8198bd431b03");

  private static final String MAINNET_SCRIPT_PAYMENT =
      "c37b1b5dc0669f1d3c61a6fddb2e8fde96be87b881c60bce8e8d542f";

  /**
   * A real mainnet pointer output (tx {@code 8205754272baa439…#0}, epoch 264, Mary) still in the
   * UTxO: its transaction index, 526450, does not fit 16 bits.
   */
  private static final byte[] MAINNET_OVER_WIDE_POINTER =
      HEX.parseHex("412813b99a80cfb3f1cf95653b169b17035963544837b7ce33d30710a8e710a09072c78ccf01");

  private static final String MAINNET_OVER_WIDE_PAYMENT =
      "2813b99a80cfb3f1cf95653b169b17035963544837b7ce33d30710a8";

  private static final String STAKING_PTR = "C0[C1[I:2498243,I:27,I:3]]"; // Just (StakingPtr ..)
  private static final String NOTHING = "C1[]";

  private static String address(String paymentConstructor, String paymentHash, String staking) {
    return "C0[C" + paymentConstructor + "[B:" + paymentHash + "]," + staking + "]";
  }

  /** A Conway map-form {@code TxOut}, {@code {0: address, 1: coin}}, as the UTxO holds it. */
  private static byte[] txOut(byte[] address, int coin) {
    return concat(
        new byte[] {(byte) 0xa2, 0x00, 0x58, (byte) address.length},
        address,
        new byte[] {0x01, 0x1a},
        new byte[] {(byte) (coin >>> 24), (byte) (coin >>> 16), (byte) (coin >>> 8), (byte) coin});
  }

  private static final Transaction.Input SPENT = new Transaction.Input(filled(32, 0xAA), 0);
  private static final Transaction.Input REFERENCED = new Transaction.Input(filled(32, 0xBB), 1);

  /** One spent input, one reference input, and the given created outputs. */
  private static Transaction tx(List<Transaction.Output> outputs, boolean withReferenceInput) {
    return new Transaction(
        filled(32, 0x01),
        List.of(SPENT),
        outputs,
        100,
        0,
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
        MultiAsset.EMPTY,
        withReferenceInput ? List.of(REFERENCED) : List.of(),
        -1,
        -1,
        List.of(),
        List.of());
  }

  private static final WitnessSet.Redeemer SPEND =
      new WitnessSet.Redeemer(
          WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], new byte[] {0x07}, 1000, 1000);

  private static final WitnessSet WITNESSES =
      new WitnessSet(
          List.of(), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(SPEND));

  /** The fields of the context's {@code TxInfo}. */
  private static List<byte[]> txInfo(
      WitnessSet.PlutusScript.Language language,
      Transaction tx,
      Map<Transaction.Input, UtxoEntry> utxo) {
    byte[] context = ScriptContextBuilder.buildContext(language, SPEND, tx, WITNESSES, utxo);
    return children(children(context).get(0));
  }

  /** The rendered {@code Address} of the {@code index}-th {@code TxOut} of a TxInfo list field. */
  private static String outputAddress(List<byte[]> txInfo, int field, int index) {
    byte[] txOut = children(txInfo.get(field)).get(index);
    return render(children(txOut).get(0));
  }

  /** As {@link #outputAddress}, for a list of {@code TxInInfo = Constr 0 [TxOutRef, TxOut]}. */
  private static String inputAddress(List<byte[]> txInfo, int field, int index) {
    byte[] txInInfo = children(txInfo.get(field)).get(index);
    return render(children(children(txInInfo).get(1)).get(0));
  }

  /** The TxInfo field index of the created outputs: 1 in V1, 2 in V2 and V3. */
  private static int outputsField(WitnessSet.PlutusScript.Language language) {
    return language == WitnessSet.PlutusScript.Language.V1 ? 1 : 2;
  }

  private static UtxoEntry scriptLocked() {
    return new UtxoEntry(5_000_000, Credential.scriptHash(filled(28, 0xEE)), MultiAsset.EMPTY);
  }

  // ---- the defect ---------------------------------------------------------------------------

  /** (−) A created output at a pointer address carries its pointer, in every Plutus version. */
  @ParameterizedTest
  @EnumSource(value = WitnessSet.PlutusScript.Language.class, names = {"V1", "V2", "V3"})
  void aCreatedPointerOutputCarriesItsStakingPtr(WitnessSet.PlutusScript.Language language) {
    Transaction tx =
        tx(
            List.of(
                new Transaction.Output(CIP19_POINTER, Transaction.Value.ada(2_000_000)),
                new Transaction.Output(MAINNET_SCRIPT_POINTER, Transaction.Value.ada(2_000_000))),
            false);

    List<byte[]> info = txInfo(language, tx, Map.of(SPENT, scriptLocked()));

    int outputs = outputsField(language);
    assertEquals(address("0", CIP19_PAYMENT, STAKING_PTR), outputAddress(info, outputs, 0));
    assertEquals(
        address("1", MAINNET_SCRIPT_PAYMENT, STAKING_PTR), outputAddress(info, outputs, 1));
  }

  /**
   * (−) A spent input and a reference input at a pointer address carry the pointer too: one entry
   * read from the stored output bytes, the other built from an output a transaction created.
   */
  @ParameterizedTest
  @EnumSource(value = WitnessSet.PlutusScript.Language.class, names = {"V1", "V2", "V3"})
  void aResolvedPointerOutputCarriesItsStakingPtr(WitnessSet.PlutusScript.Language language) {
    boolean v1 = language == WitnessSet.PlutusScript.Language.V1;
    Transaction tx = tx(List.of(), !v1); // a V1 context has no reference-input field
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(
            SPENT,
            ConwayTx.decodeTxOutEntry(txOut(MAINNET_SCRIPT_POINTER, 5_000_000)),
            REFERENCED,
            LedgerValidator.entryOf(
                new Transaction.Output(CIP19_POINTER, Transaction.Value.ada(2_000_000))));

    List<byte[]> info = txInfo(language, tx, utxo);

    assertEquals(address("1", MAINNET_SCRIPT_PAYMENT, STAKING_PTR), inputAddress(info, 0, 0));
    if (!v1) {
      assertEquals(address("0", CIP19_PAYMENT, STAKING_PTR), inputAddress(info, 1, 0));
    }
  }

  /**
   * (−) A pointer with a field outside its width, as pre-Conway outputs still in the UTxO have,
   * reads as the zero pointer ({@code mkPtrNormalized}), not as {@code Nothing}.
   */
  @Test
  void anOverWidePointerHeldInTheUtxoReadsAsTheZeroPointer() {
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(
            SPENT,
            scriptLocked(),
            REFERENCED,
            ConwayTx.decodeTxOutEntry(txOut(MAINNET_OVER_WIDE_POINTER, 5_000_000)));

    List<byte[]> info = txInfo(WitnessSet.PlutusScript.Language.V3, tx(List.of(), true), utxo);

    assertEquals(
        address("0", MAINNET_OVER_WIDE_PAYMENT, "C0[C1[I:0,I:0,I:0]]"), inputAddress(info, 1, 0));
  }

  // ---- the valid neighbours -----------------------------------------------------------------

  /**
   * (+) A base address keeps {@code Just (StakingHash credential)} and an enterprise address keeps
   * {@code Nothing}, created or resolved ({@code transStakeReference}'s other two arms).
   */
  @ParameterizedTest
  @EnumSource(value = WitnessSet.PlutusScript.Language.class, names = {"V1", "V2", "V3"})
  void baseAndEnterpriseAddressesKeepTheirStakeEncodings(
      WitnessSet.PlutusScript.Language language) {
    String pay = "cc".repeat(28);
    String stake = "dd".repeat(28);
    byte[] baseKeyStake = HEX.parseHex("00" + pay + stake);
    byte[] baseScriptStake = HEX.parseHex("20" + pay + stake);
    byte[] enterprise = HEX.parseHex("60" + pay);
    Transaction tx =
        tx(
            List.of(
                new Transaction.Output(baseKeyStake, Transaction.Value.ada(2_000_000)),
                new Transaction.Output(baseScriptStake, Transaction.Value.ada(2_000_000)),
                new Transaction.Output(enterprise, Transaction.Value.ada(2_000_000))),
            false);

    List<byte[]> info =
        txInfo(
            language,
            tx,
            Map.of(SPENT, ConwayTx.decodeTxOutEntry(txOut(baseScriptStake, 5_000_000))));

    String keyStake = "C0[C0[C0[B:" + stake + "]]]"; // Just (StakingHash (PubKeyCredential ..))
    String scriptStake = "C0[C0[C1[B:" + stake + "]]]"; // Just (StakingHash (ScriptCredential ..))
    int outputs = outputsField(language);
    assertEquals(address("0", pay, keyStake), outputAddress(info, outputs, 0));
    assertEquals(address("0", pay, scriptStake), outputAddress(info, outputs, 1));
    assertEquals(address("0", pay, NOTHING), outputAddress(info, outputs, 2));
    assertEquals(address("0", pay, scriptStake), inputAddress(info, 0, 0));
  }
}
