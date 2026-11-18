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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.WitnessSet.PlutusScript;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * Production CBOR encoders of the typed objects bean's wire decoders build (NDC-13). Each method
 * serialises the DECODED TYPED OBJECT field by field, the way the reference's {@code EncCBOR}
 * instance serialises its Haskell value, and never echoes the bytes the object was decoded from:
 * records are definite; sets and sequences ({@code Set}, {@code OSet}, {@code StrictSeq}) are
 * definite up to 23 elements and indefinite above, as upstream's {@code variableListLenEncoding}
 * writes them; integer heads are minimal and {@code Word*} fields unsigned.
 *
 * <p><b>These encoders are never a verdict input and never a hash input.</b> The transaction id,
 * script hash, datum hash, auxiliary-data hash and {@code script_data_hash} are computed over the
 * bytes the decoder retained ({@code DecodedTransaction.rawBody/rawWitnessSet/rawAuxiliaryData},
 * {@code NativeScriptWitness.rawScript}, {@code Redeemer.redeemerCbor}, {@code OutputDatum.inline},
 * {@code BlockHeader.rawHeader}). Nothing on the validation, forwarding or forge path calls this
 * class: its consumers are the CBOR conformance report and tests. Diffusion keeps forwarding the
 * wire bytes.
 *
 * <h2>Upstream basis</h2>
 *
 * Citations: {@code A} = cardano-ledger {@code a8202cd7f3}, {@code B} = {@code
 * cardano-ledger-conway-1.22.1.0}; the two revisions agree on every arm, only the offsets differ.
 *
 * <table>
 *   <caption>Encoder, upstream encoding, memoisation</caption>
 *   <tr><th>method</th><th>upstream</th><th>memoised?</th></tr>
 *   <tr><td>{@link #certificate}</td><td>{@code ConwayTxCert}: A {@code
 *       eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:490-536} (delegation), {@code
 *       :646-673} (governance); B {@code :587-614}</td><td>no</td></tr>
 *   <tr><td>{@link #certificates}</td><td>{@code OSet}: A {@code libs/cardano-data/src/Data/OSet/
 *       Strict.hs:112-113} ({@code #6.258} and the sequence, insertion order)</td><td>no</td></tr>
 *   <tr><td>{@link #drep}</td><td>{@code DRep}: A {@code libs/cardano-ledger-core/src/Cardano/Ledger/
 *       DRep.hs:74-88}; B {@code :71-85}</td><td>no</td></tr>
 *   <tr><td>{@link #votingProcedure}</td><td>{@code VotingProcedure}: A {@code
 *       eras/conway/impl/src/Cardano/Ledger/Conway/Governance/Procedures.hs:500-505} ({@code Vote} is
 *       {@code encodeEnum}); B {@code :391-392}</td><td>no</td></tr>
 *   <tr><td>{@link #transactionInput}</td><td>{@code TxIn}: A {@code
 *       libs/cardano-ledger-core/src/Cardano/Ledger/TxIn.hs:120-124}; B {@code :97-103}
 *       ({@code encodeListLen 2})</td><td>no</td></tr>
 *   <tr><td>{@link #datumOption}</td><td>{@code Datum}: A {@code
 *       eras/alonzo/impl/src/Cardano/Ledger/Plutus/Data.hs:297-301}; B {@code :231-233}. The inline
 *       {@code BinaryData} is {@code encodeTag 24 <> encCBOR sbs} of the bytes it decoded (B
 *       {@code :151-152})</td><td>the inline data is</td></tr>
 *   <tr><td>{@link #redeemer}</td><td>the dataset tool's {@code ConwaySingleRedeemer} record; {@code
 *       Data} is {@code MemoBytes} (B {@code Data.hs:95})</td><td>the data is</td></tr>
 *   <tr><td>{@link #referenceScript}, {@link #plutusScript}, {@link #nativeScript}</td><td>{@code
 *       AlonzoScript}: A {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:709-726}; B
 *       {@code :600-613}. {@code Timelock}: A {@code Allegra/Scripts.hs:223-232}; Dijkstra adds
 *       {@code RequireGuard}, tag 6 ({@code d93c6546 eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/
 *       Scripts.hs:289})</td><td>the {@code Timelock} is (B {@code Allegra/Scripts.hs:187,199});
 *       {@code rawScript} is that memo, and the typed tree must agree with it</td></tr>
 * </table>
 *
 * <p>The transaction ({@link ConwayTx#encodeTransaction}) and the block ({@code
 * BlockView.blockBytes}) are records of memoised parts and are assembled from the retained parts.
 *
 * <p>An object that holds contradictory fields (a datum with both or neither of hash and inline
 * data; an output with two reference scripts or none) is refused with {@link
 * IllegalStateException}: the encoder never guesses a byte the typed object cannot give.
 */
public final class ConwayEncoders {

  private ConwayEncoders() {}

  /** Upstream's {@code lengthThreshold}: longer sets and sequences are written indefinite. */
  private static final int SEQUENCE_DEFINITE_LIMIT = 23;

  /** Bound on the nesting of a native script tree: a guard against a stack overflow. */
  private static final int MAX_NATIVE_DEPTH = 256;

  /**
   * {@code TxIn = [tx_id : bytes, index : uint]} (A {@code TxIn.hs:120-124}; {@code TxIx} Word16).
   */
  public static byte[] transactionInput(Transaction.Input input) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2);
    w.writeBytes(input.txId());
    w.writeUInt(input.index());
    return w.toByteArray();
  }

  /**
   * {@code DRep}: {@code [0, key_hash]}, {@code [1, script_hash]}, {@code [2]} (always abstain),
   * {@code [3]} (always no confidence) (A {@code DRep.hs:74-88}).
   */
  public static byte[] drep(Cert.DRep drep) {
    CborWriter w = new CborWriter();
    writeDRep(w, drep);
    return w.toByteArray();
  }

  /** {@code credential = [0, key_hash] / [1, script_hash]}. */
  public static byte[] credential(Credential credential) {
    CborWriter w = new CborWriter();
    writeCredential(w, credential);
    return w.toByteArray();
  }

  /** {@code voting_procedure = [vote, anchor / nil]} (A {@code Procedures.hs:500-505}). */
  public static byte[] votingProcedure(Governance.Vote vote, Cert.Anchor anchor) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2);
    w.writeUInt(vote.ordinal()); // NO 0, YES 1, ABSTAIN 2: encodeEnum on Vote
    writeAnchorOrNil(w, anchor);
    return w.toByteArray();
  }

  /**
   * {@code datum_option = [0, hash32] / [1, #6.24(bytes .cbor plutus_data)]} (A {@code
   * Plutus/Data.hs:297-301}). The inline bytes are the {@code BinaryData} bytes bean retained.
   */
  public static byte[] datumOption(Transaction.Output.OutputDatum datum) {
    if (datum == null || (datum.hash() == null) == (datum.inline() == null)) {
      throw new IllegalStateException("a datum_option holds exactly one of hash and inline");
    }
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2);
    if (datum.hash() != null) {
      w.writeUInt(0);
      w.writeBytes(datum.hash());
    } else {
      w.writeUInt(1);
      w.writeCborInCbor(datum.inline());
    }
    return w.toByteArray();
  }

  /**
   * The reference script of an output as the {@code script} item {@code [0, native_script] / [1 | 2
   * | 3 | 4, plutus_bytes]} (A {@code Alonzo/Scripts.hs:709-726}), from its typed script. Refused
   * when the output holds no typed script (an unreadable stored script, or a Dijkstra guard script
   * the typed reader keeps as a hash only) or two.
   */
  public static byte[] referenceScript(Transaction.Output output) {
    PlutusScript plutus = output.referenceScript();
    WitnessSet.NativeScriptWitness nativeScript = output.referenceNativeScript();
    if ((plutus == null) == (nativeScript == null)) {
      throw new IllegalStateException(
          "the output holds "
              + (plutus == null ? "no typed reference script" : "two reference scripts"));
    }
    return plutus != null ? plutusScript(plutus) : nativeScriptItem(nativeScript.script());
  }

  /** {@code script = [1 | 2 | 3 | 4, plutus_bytes]} for PlutusV1 .. V4. */
  public static byte[] plutusScript(PlutusScript script) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2);
    w.writeUInt(script.language().ordinal() + 1L); // V1 1 .. V4 4
    w.writeBytes(script.cbor());
    return w.toByteArray();
  }

  /** {@code script = [0, native_script]}, the native part from the typed tree. */
  public static byte[] nativeScriptItem(NativeScript script) {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2);
    w.writeUInt(0);
    writeNative(w, script, 0);
    return w.toByteArray();
  }

  /**
   * The native script (timelock) tree alone, one constructor at a time (A {@code
   * Allegra/Scripts.hs:223-232}; Dijkstra {@code Scripts.hs:289}).
   */
  public static byte[] nativeScript(NativeScript script) {
    CborWriter w = new CborWriter();
    writeNative(w, script, 0);
    return w.toByteArray();
  }

  /**
   * One redeemer {@code [tag, index, plutus_data, [mem, steps]]}. The record is built from fields
   * ({@code ConwaySingleRedeemer}, the dataset tool's own type); the {@code plutus_data} is the
   * {@code Data} item as bean retained it (memoised upstream).
   */
  public static byte[] redeemer(WitnessSet.Redeemer redeemer) {
    if (redeemer.redeemerCbor() == null) {
      throw new IllegalStateException("the redeemer retained no plutus_data item");
    }
    CborWriter w = new CborWriter();
    w.writeArrayHeader(4);
    w.writeUInt(redeemer.tag().ordinal()); // purpose tags 0 .. 5 (Conway), 6 guarding (Dijkstra)
    w.writeUInt(redeemer.index() & 0xffffffffL); // a Word32, held in a signed int
    w.writeEncoded(redeemer.redeemerCbor());
    w.writeArrayHeader(2);
    w.writeUInt(redeemer.exUnitsMem());
    w.writeUInt(redeemer.exUnitsSteps());
    return w.toByteArray();
  }

  /**
   * One certificate, from bean's typed {@link Cert} (A {@code Conway/TxCert.hs:490-536}, {@code
   * :646-673}); the pool registration follows A {@code State/StakePool.hs:649-694}. Refused: a pool
   * registration that was built rather than decoded (it holds no exact margin or wire relays), and
   * a Leios key registration, whose tag 19 is in neither pinned ledger.
   */
  public static byte[] certificate(Cert cert) {
    CborWriter w = new CborWriter();
    switch (cert) {
      case Cert.RegStaking c -> {
        if (c.deposit().isPresent()) { // ConwayRegCert cred (SJust deposit)
          head(w, 3, 7);
          writeCredential(w, c.stake());
          w.writeUInt(c.deposit().getAsLong());
        } else {
          head(w, 2, 0);
          writeCredential(w, c.stake());
        }
      }
      case Cert.UnRegStaking c -> {
        if (c.refund().isPresent()) {
          head(w, 3, 8);
          writeCredential(w, c.stake());
          w.writeUInt(c.refund().getAsLong());
        } else {
          head(w, 2, 1);
          writeCredential(w, c.stake());
        }
      }
      case Cert.DelegStaking c -> {
        switch (c.delegatee()) {
          case Cert.Delegatee.Stake d -> {
            head(w, 3, 2);
            writeCredential(w, c.stake());
            w.writeBytes(d.poolId());
          }
          case Cert.Delegatee.Vote d -> {
            head(w, 3, 9);
            writeCredential(w, c.stake());
            writeDRep(w, d.drep());
          }
          case Cert.Delegatee.StakeVote d -> {
            head(w, 4, 10);
            writeCredential(w, c.stake());
            w.writeBytes(d.poolId());
            writeDRep(w, d.drep());
          }
        }
      }
      case Cert.RegDeleg c -> {
        switch (c.delegatee()) {
          case Cert.Delegatee.Stake d -> {
            head(w, 4, 11);
            writeCredential(w, c.stake());
            w.writeBytes(d.poolId());
          }
          case Cert.Delegatee.Vote d -> {
            head(w, 4, 12);
            writeCredential(w, c.stake());
            writeDRep(w, d.drep());
          }
          case Cert.Delegatee.StakeVote d -> {
            head(w, 5, 13);
            writeCredential(w, c.stake());
            w.writeBytes(d.poolId());
            writeDRep(w, d.drep());
          }
        }
        w.writeUInt(c.deposit());
      }
      case Cert.AuthHotCommittee c -> {
        head(w, 3, 14);
        writeCredential(w, c.cold());
        writeCredential(w, c.hot());
      }
      case Cert.ResignColdCommittee c -> { // ConwayResignCommitteeColdKey cold (StrictMaybe Anchor)
        head(w, 3, 15);
        writeCredential(w, c.cold());
        writeAnchorOrNil(w, c.anchor().orElse(null));
      }
      case Cert.RegDRep c -> {
        head(w, 4, 16);
        writeCredential(w, c.drep());
        w.writeUInt(c.deposit());
        writeAnchorOrNil(w, c.anchor().orElse(null));
      }
      case Cert.UnRegDRep c -> {
        head(w, 3, 17);
        writeCredential(w, c.drep());
        w.writeUInt(c.refund());
      }
      case Cert.UpdateDRep c -> { // ConwayUpdateDRep drep (StrictMaybe Anchor)
        head(w, 3, 18);
        writeCredential(w, c.drep());
        writeAnchorOrNil(w, c.anchor().orElse(null));
      }
      case Cert.PoolRegister c -> writePoolRegistration(w, c);
      case Cert.PoolRetire c -> {
        head(w, 3, 4);
        w.writeBytes(c.poolId());
        w.writeUInt(c.epoch());
      }
      // PLT37-1: pre-Conway genesis delegation (tag 5) and MIR (tag 6) carry fields the
      // decoder does not model (only their positions), so they cannot be written back. Refusing
      // is loud and local — the same posture as the tag-19 arm below.
      case Cert.GenesisDelegCert ignored ->
          throw new IllegalStateException(
              "tag 5 (genesis_key_delegation) is pre-Conway only and carries no re-encodable"
                  + " fields");
      case Cert.MirCert ignored ->
          throw new IllegalStateException(
              "tag 6 (move_instantaneous_rewards) is pre-Conway only and carries no re-encodable"
                  + " fields");
      case Cert.LeiosKeyRegister c ->
          // cardano-ledger#6048 (still open): neither a8202cd7f3 nor the Dijkstra pin d93c6546
          // (Dijkstra/TxCert.hs:185-188: DijkstraTxCertDeleg | Pool | Gov) has a tag-19
          // certificate, so there is no upstream encoding to follow and none is guessed.
          throw new IllegalStateException(
              "tag 19 (bls_key_registration) is not a certificate of the pinned ledgers");
    }
    return w.toByteArray();
  }

  /**
   * A certificate set, {@code #6.258([* certificate])}, in the order the transaction carries them:
   * upstream's {@code OSet} writes the set tag and a strict sequence ({@code Data/OSet/Strict.hs:
   * 112-113}, cardano-ledger {@code a8202cd7f3}), insertion order kept, no sorting. The sequence is
   * definite up to 23 certificates and indefinite above ({@code encodeStrictSeq}).
   */
  public static byte[] certificates(List<Cert> certs) {
    CborWriter w = new CborWriter();
    w.writeTag(258);
    beginSequence(w, certs.size());
    for (Cert cert : certs) {
      w.writeEncoded(certificate(cert));
    }
    endSequence(w, certs.size());
    return w.toByteArray();
  }

  // ---- pool registration -----------------------------------------------------------------

  /**
   * {@code pool_registration = [3, operator, vrf, ? leios_key, pledge, cost, margin,
   * reward_account, owners, relays, metadata / nil]} (A {@code State/StakePool.hs:649-694}, {@code
   * withStakePoolParamsFlatEncoding}, flat in the certificate; B {@code :552-573}, no Leios slot).
   * Field by field: the {@code leios_key} slot only when the decoded certificate carried a key
   * (upstream omits it for {@code SNothing}, a decoded {@code nil} slot included), the margin as
   * the reduced {@code #6.30([num, den])}, the owners as a {@code #6.258} set in unsigned byte
   * order, the relays as a sequence (both definite up to 23 elements, indefinite above). Refused
   * for a registration that was built rather than decoded, which holds neither the exact margin nor
   * the wire relays.
   */
  private static void writePoolRegistration(CborWriter w, Cert.PoolRegister c) {
    if (c.marginExact() == null || c.wireRelays() == null) {
      throw new IllegalStateException(
          "a pool registration that was not decoded from the wire holds the margin as a double and"
              + " the relays as strings; it cannot reproduce the certificate's bytes");
    }
    Optional<byte[]> leiosKey = c.leiosKeySlot();
    head(w, leiosKey.isPresent() ? 11 : 10, 3);
    w.writeBytes(c.poolId());
    w.writeBytes(c.vrfKeyHash());
    leiosKey.ifPresent(slot -> writeLeiosKey(w, slot));
    w.writeUInt(c.pledge());
    w.writeUInt(c.cost());
    w.writeTag(30); // unit_interval = #6.30([num, den]); Ratio is reduced, as Rational is
    w.writeArrayHeader(2);
    w.writeInteger(c.marginExact().numerator());
    w.writeInteger(c.marginExact().denominator());
    w.writeBytes(c.rewardAccount());
    List<byte[]> owners = new ArrayList<>(c.owners());
    owners.sort(Arrays::compareUnsigned); // Set (KeyHash Staking): ascending by hash bytes
    w.writeTag(258);
    beginSequence(w, owners.size());
    for (byte[] owner : owners) {
      w.writeBytes(owner);
    }
    endSequence(w, owners.size());
    beginSequence(w, c.wireRelays().size());
    for (Cert.PoolRelay relay : c.wireRelays()) {
      writeRelay(w, relay);
    }
    endSequence(w, c.wireRelays().size());
    Cert.PoolRegister.MetadataRef metadata = c.metadata();
    if (metadata == null) {
      w.writeNull();
    } else {
      w.writeArrayHeader(2);
      w.writeText(metadata.url());
      w.writeBytes(metadata.hash());
    }
  }

  /**
   * The {@code leios_key = [bstr96, bstr48]} slot from the verbatim bytes the decoder captured,
   * written definite: the captured item may be an indefinite array or hold chunked strings.
   */
  private static void writeLeiosKey(CborWriter w, byte[] captured) {
    CborReader r = new CborReader(MemorySegment.ofArray(captured));
    long n = r.readArrayHeader();
    if (n != 2 && n != -1) {
      throw new IllegalStateException("leios_key slot is not a two-element array");
    }
    byte[] publicKey = CborSegments.bytes(r.readByteString());
    byte[] possessionProof = CborSegments.bytes(r.readByteString());
    if ((n == -1 && !r.tryReadBreak()) || r.hasRemaining()) {
      throw new IllegalStateException("leios_key slot holds more than [public_key, proof]");
    }
    w.writeArrayHeader(2);
    w.writeBytes(publicKey);
    w.writeBytes(possessionProof);
  }

  /** {@code StakePoolRelay} (A {@code State/StakePool.hs:419-433}). */
  private static void writeRelay(CborWriter w, Cert.PoolRelay relay) {
    switch (relay) {
      case Cert.PoolRelay.SingleHostAddr a -> {
        w.writeArrayHeader(4);
        w.writeUInt(0);
        writePortOrNil(w, a.port());
        writeBytesOrNil(w, a.ipv4());
        writeBytesOrNil(w, a.ipv6());
      }
      case Cert.PoolRelay.SingleHostName h -> {
        w.writeArrayHeader(3);
        w.writeUInt(1);
        writePortOrNil(w, h.port());
        w.writeText(h.dnsName());
      }
      case Cert.PoolRelay.MultiHostName m -> {
        w.writeArrayHeader(2);
        w.writeUInt(2);
        w.writeText(m.dnsName());
      }
    }
  }

  private static void writePortOrNil(CborWriter w, OptionalInt port) {
    if (port.isPresent()) {
      w.writeUInt(port.getAsInt());
    } else {
      w.writeNull();
    }
  }

  private static void writeBytesOrNil(CborWriter w, byte[] bytes) {
    if (bytes == null) {
      w.writeNull();
    } else {
      w.writeBytes(bytes);
    }
  }

  // ---- shared pieces -----------------------------------------------------------------------

  /**
   * Opens a {@code Set}, {@code OSet} or {@code StrictSeq} of {@code n} elements the way upstream's
   * {@code variableListLenEncoding} does: a definite array up to {@code lengthThreshold} = 23
   * elements, an indefinite array above (A {@code libs/cardano-ledger-binary/src/Cardano/Ledger/
   * Binary/Encoding/Encoder.hs:442-468}, used by {@code encodeSet}, {@code encodeSeq} and {@code
   * encodeStrictSeq}). Records ({@code encodeListLen}) stay definite and do not use this.
   */
  private static void beginSequence(CborWriter w, int n) {
    if (n <= SEQUENCE_DEFINITE_LIMIT) {
      w.writeArrayHeader(n);
    } else {
      w.beginIndefiniteArray();
    }
  }

  /** Closes what {@link #beginSequence} opened: the break of an indefinite array, else nothing. */
  private static void endSequence(CborWriter w, int n) {
    if (n > SEQUENCE_DEFINITE_LIMIT) {
      w.writeBreak();
    }
  }

  /** The array header of a certificate of {@code size} elements and its tag. */
  private static void head(CborWriter w, int size, int tag) {
    w.writeArrayHeader(size);
    w.writeUInt(tag);
  }

  /** {@code credential = [0, key_hash] / [1, script_hash]}. */
  private static void writeCredential(CborWriter w, Credential c) {
    w.writeArrayHeader(2);
    w.writeUInt(c.isScript() ? 1 : 0);
    w.writeBytes(c.hash());
  }

  private static void writeDRep(CborWriter w, Cert.DRep drep) {
    switch (drep) {
      case Cert.DRep.Cred c -> writeCredential(w, c.credential());
      case Cert.DRep.AlwaysAbstain a -> {
        w.writeArrayHeader(1);
        w.writeUInt(2);
      }
      case Cert.DRep.AlwaysNoConfidence a -> {
        w.writeArrayHeader(1);
        w.writeUInt(3);
      }
    }
  }

  /**
   * {@code proposal_procedure = [deposit : coin, reward_account, gov_action, anchor]} of a typed
   * procedure, as the stock node encodes it: written from the typed fields, then re-encoded through
   * {@link StockShapes#proposalProcedure} (map order, container framing, rational form), the {@code
   * EncCBOR (ProposalProcedure era)} of cardano-ledger {@code a8202cd7f3} {@code
   * Conway/Governance/Procedures.hs:574-581}. Throws {@link IllegalStateException} when the typed
   * procedure lacks a byte upstream needs (an absent anchor: upstream's is mandatory).
   */
  public static byte[] proposalProcedure(Governance.ProposalProcedure p) {
    Cert.Anchor anchor =
        p.anchor()
            .orElseThrow(
                () -> new IllegalStateException("proposal_procedure: the typed anchor is absent"));
    CborWriter w = new CborWriter();
    w.writeArrayHeader(4).writeUInt(p.deposit()).writeBytes(p.rewardAccount());
    writeGovAction(w, p.action());
    writeAnchorOrNil(w, anchor);
    return StockCbor.reencode(
        StockShapes.proposalProcedure(LeiosPrototype.active()), w.toByteArray());
  }

  /** {@code gov_action} (Conway CDDL tags 0..6) of a typed action. */
  private static void writeGovAction(CborWriter w, Governance.GovAction action) {
    switch (action) {
      case Governance.GovAction.ParameterChange a -> {
        w.writeArrayHeader(4).writeUInt(0);
        writeOptGovActionId(w, a.prevActionId());
        w.writeEncoded(a.protocolParamUpdate());
        writeOptHash(w, a.guardrailScriptHash());
      }
      case Governance.GovAction.HardForkInitiation a -> {
        w.writeArrayHeader(3).writeUInt(1);
        writeOptGovActionId(w, a.prevActionId());
        w.writeArrayHeader(2)
            .writeUInt(a.protocolVersion().major())
            .writeInteger(a.protocolVersion().exactMinor());
      }
      case Governance.GovAction.TreasuryWithdrawals a -> {
        if (a.coins() == null || a.coins().size() != a.rewardAccounts().size()) {
          throw new IllegalStateException("treasury_withdrawals: no per-account coins");
        }
        w.writeArrayHeader(3).writeUInt(2).writeMapHeader(a.rewardAccounts().size());
        for (int i = 0; i < a.rewardAccounts().size(); i++) {
          w.writeBytes(a.rewardAccounts().get(i)).writeUInt(a.coins().get(i));
        }
        writeOptHash(w, a.guardrailScriptHash());
      }
      case Governance.GovAction.NoConfidence a -> {
        w.writeArrayHeader(2).writeUInt(3);
        writeOptGovActionId(w, a.prevActionId());
      }
      case Governance.GovAction.UpdateCommittee a -> {
        w.writeArrayHeader(5).writeUInt(4);
        writeOptGovActionId(w, a.prevActionId());
        w.writeArrayHeader(a.removed().size());
        for (Credential c : a.removed()) {
          w.writeEncoded(credential(c));
        }
        w.writeMapHeader(a.added().size());
        for (Governance.CommitteeMember m : a.added()) {
          w.writeEncoded(credential(m.coldCredential())).writeUInt(m.epoch());
        }
        w.writeTag(30)
            .writeArrayHeader(2)
            .writeInteger(a.quorum().numerator())
            .writeInteger(a.quorum().denominator());
      }
      case Governance.GovAction.NewConstitution a -> {
        w.writeArrayHeader(3).writeUInt(5);
        writeOptGovActionId(w, a.prevActionId());
        w.writeArrayHeader(2);
        writeAnchorOrNil(
            w,
            a.anchor()
                .orElseThrow(
                    () -> new IllegalStateException("new_constitution: the anchor is absent")));
        writeOptHash(w, a.scriptHash());
      }
      case Governance.GovAction.InfoAction ignored -> w.writeArrayHeader(1).writeUInt(6);
    }
  }

  private static void writeOptGovActionId(CborWriter w, Optional<Governance.GovActionId> id) {
    if (id.isPresent()) {
      w.writeArrayHeader(2).writeBytes(id.get().txId()).writeUInt(id.get().index());
    } else {
      w.writeNull();
    }
  }

  private static void writeOptHash(CborWriter w, Optional<byte[]> hash) {
    if (hash.isPresent()) {
      w.writeBytes(hash.get());
    } else {
      w.writeNull();
    }
  }

  /** {@code anchor / nil}; {@code anchor = [url : text, data_hash : bytes]}. */
  private static void writeAnchorOrNil(CborWriter w, Cert.Anchor anchor) {
    if (anchor == null) {
      w.writeNull();
      return;
    }
    w.writeArrayHeader(2);
    w.writeText(anchor.url());
    w.writeBytes(anchor.hash());
  }

  /** The timelock tree, one constructor at a time. */
  private static void writeNative(CborWriter w, NativeScript script, int depth) {
    if (depth > MAX_NATIVE_DEPTH) {
      throw new IllegalStateException("native script nested deeper than " + MAX_NATIVE_DEPTH);
    }
    switch (script) {
      case NativeScript.Signature s -> {
        w.writeArrayHeader(2);
        w.writeUInt(0);
        w.writeBytes(s.keyHash());
      }
      case NativeScript.All a -> writeNativeList(w, 1, a.scripts(), depth);
      case NativeScript.Any a -> writeNativeList(w, 2, a.scripts(), depth);
      case NativeScript.MOf m -> {
        w.writeArrayHeader(3);
        w.writeUInt(3);
        w.writeInt(m.required()); // RequireMOf !Int: signed
        writeNativeScripts(w, m.scripts(), depth);
      }
      case NativeScript.InvalidBefore b -> {
        w.writeArrayHeader(2);
        w.writeUInt(4);
        w.writeUInt(b.slot()); // SlotNo: Word64
      }
      case NativeScript.InvalidHereafter h -> {
        w.writeArrayHeader(2);
        w.writeUInt(5);
        w.writeUInt(h.slot());
      }
      case NativeScript.RequireGuard g -> { // Dijkstra only: [6, credential]
        w.writeArrayHeader(2);
        w.writeUInt(6);
        writeCredential(w, g.credential());
      }
    }
  }

  private static void writeNativeList(
      CborWriter w, int tag, List<NativeScript> scripts, int depth) {
    w.writeArrayHeader(2);
    w.writeUInt(tag);
    writeNativeScripts(w, scripts, depth);
  }

  private static void writeNativeScripts(CborWriter w, List<NativeScript> scripts, int depth) {
    beginSequence(w, scripts.size());
    for (NativeScript s : scripts) {
      writeNative(w, s, depth + 1);
    }
    endSequence(w, scripts.size());
  }
}
