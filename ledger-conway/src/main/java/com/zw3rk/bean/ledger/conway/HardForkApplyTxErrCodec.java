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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Encodes a Conway LocalTxSubmission reject reason as a {@code HardForkApplyTxErr}, the exact wire
 * form cardano-cli decodes for {@code MsgRejectTx = [2, rejectReason]}.
 *
 * <p>The envelope + nesting were traced end-to-end from the pinned reference sources (not
 * inferred); full derivation in {@code
 * lode/research/ouroboros-network/localtxsubmission-reject-reason.md}:
 *
 * <pre>
 *   encodeEitherMismatch [Right]  (Common.hs)  -> encodeListLen 1            -> [ _ ]
 *   encodeNS                      (Common.hs)  -> [eraIndex, eraApplyTxErr]  -> [6, _]
 *   ApplyTxError (enc ver >= 9)   (Mempool.hs) -> list of pred-failures      -> [ pf, ... ]
 *   ConwayLedgerPredFailure.ConwayUtxowFailure (Ledger.hs, Sum 1)            -> [1, _]
 *   ConwayUtxowPredFailure.UtxoFailure          (Utxow.hs, Sum 0)            -> [0, _]
 *   ConwayUtxoPredFailure.BadInputsUTxO         (Utxo.hs,  Sum 1)            -> [1, set]
 *   NonEmptySet TxIn (enc ver >= 9) (Encoder.hs) -> tag 258 + array          -> 258([ [txid,ix],…])
 *   TxIn                           (TxIn.hs)     -> [bstr32 txId, uint index]
 * </pre>
 *
 * <p><b>Deployed Conway-native failures</b> (cardano-ledger master / node 10.6, cardano-cli 10.15):
 * the inner UTXOW/UTXO failures are Conway-native — <b>no</b> Babbage {@code AlonzoInBabbage}
 * wrapper; {@code UtxoFailure} is Sum tag {@code 0} (not Babbage's 2) and {@code BadInputsUTxO} is
 * Sum tag {@code 1} (not Alonzo's 0). And the {@code NonEmptySet} <b>does</b> carry the CBOR set
 * tag {@code 258} (the {@code encodeSet} enc-ver-&ge;9 branch re-adds it). An earlier revision
 * encoded the older Babbage path with an untagged set; the live cardano-cli oracle caught it at
 * byte 11 ("expected bytes") — see {@code
 * lode/research/ouroboros-network/localtxsubmission-reject-reason.md}.
 *
 * <p>The set array uses the ledger length-threshold rule: exact-length for &le; {@value
 * #LENGTH_THRESHOLD} elements, indefinite above; emitted in Haskell {@code Ord TxIn} order (txId
 * unsigned-lexicographic, then index).
 */
public final class HardForkApplyTxErrCodec {

  /** Conway's position in the Cardano HardFork era list (Byron 0 … Conway 6, Dijkstra 7). */
  public static final int CONWAY_ERA_INDEX = 6;

  /** Dijkstra's position in the Cardano HardFork era list (Byron 0 … Conway 6, Dijkstra 7). */
  public static final int DIJKSTRA_ERA_INDEX = 7;

  /** Ledger {@code lengthThreshold}: collections with &gt; 23 elements use indefinite length. */
  private static final int LENGTH_THRESHOLD = 23;

  private static final Comparator<Transaction.Input> TXIN_ORDER =
      Comparator.comparing(Transaction.Input::txId, Arrays::compareUnsigned)
          .thenComparingLong(Transaction.Input::index);

  private HardForkApplyTxErrCodec() {}

  /** Convenience for the single-failure common case. */
  public static byte[] encode(ConwayApplyTxErr failure) {
    return encode(List.of(failure));
  }

  /**
   * Encode a single predicate failure in {@code generation}'s {@code HardForkApplyTxErr} envelope:
   * {@link #encodeDijkstra} under {@link LeiosPrototype#W41} or later, {@link #encode} otherwise.
   */
  public static byte[] encode(ConwayApplyTxErr failure, LeiosPrototype generation) {
    return encode(List.of(failure), generation);
  }

  /**
   * Encode a non-empty list of predicate failures in {@code generation}'s {@code
   * HardForkApplyTxErr} envelope: {@link #encodeDijkstra(List)} under {@link LeiosPrototype#W41} or
   * later, {@link #encode(List)} otherwise.
   */
  public static byte[] encode(List<ConwayApplyTxErr> failures, LeiosPrototype generation) {
    return generation != null && generation.atLeast(LeiosPrototype.W42)
        ? encodeDijkstra(failures)
        : encode(failures);
  }

  /**
   * Encode a single predicate failure in the rc-2026w41 Dijkstra-era {@code HardForkApplyTxErr}
   * envelope ({@code eraIndex = 7}, {@code 505fa722}).
   */
  public static byte[] encodeDijkstra(ConwayApplyTxErr failure) {
    return encodeDijkstra(List.of(failure));
  }

  /**
   * Encode a non-empty list of predicate failures in the rc-2026w41 Dijkstra-era {@code
   * HardForkApplyTxErr} wire form {@code [ [7, [pf, …]] ]} ({@code 505fa722}).
   */
  public static byte[] encodeDijkstra(List<ConwayApplyTxErr> failures) {
    if (failures.isEmpty()) {
      throw new IllegalArgumentException("ApplyTxError must carry >= 1 predicate failure");
    }
    CborWriter w = new CborWriter();
    w.writeArrayHeader(1); // encodeEitherMismatch [Right a]
    w.writeArrayHeader(2); // encodeNS = [eraIndex, eraApplyTxErr]
    w.writeUInt(DIJKSTRA_ERA_INDEX);
    boolean indef = beginColl(w, failures.size());
    for (ConwayApplyTxErr f : failures) {
      w.writeArrayHeader(2).writeUInt(1); // DijkstraMempoolPredFailure.LedgerFailure
      encodeDijkstraLedgerFailure(w, f);
    }
    endColl(w, indef);
    return w.toByteArray();
  }

  /**
   * Encode a non-empty list of Conway ledger predicate failures as the full {@code
   * HardForkApplyTxErr} wire form {@code [ [eraIndex, [pf, …]] ]}.
   */
  public static byte[] encode(List<ConwayApplyTxErr> failures) {
    if (failures.isEmpty()) {
      throw new IllegalArgumentException("ApplyTxError must carry >= 1 predicate failure");
    }
    CborWriter w = new CborWriter();
    w.writeArrayHeader(1); // encodeEitherMismatch [Right a] (HardFork-NTC enabled)
    w.writeArrayHeader(2); // encodeNS = [eraIndex, eraApplyTxErr]
    w.writeUInt(CONWAY_ERA_INDEX);
    boolean indef = beginColl(w, failures.size()); // ApplyTxError = list of predicate failures
    for (ConwayApplyTxErr f : failures) {
      encodeLedgerFailure(w, f);
    }
    endColl(w, indef);
    return w.toByteArray();
  }

  /**
   * Decode the <b>first</b> predicate failure of a {@code HardForkApplyTxErr} reject reason, the
   * inverse of {@link #encode} and {@link #encodeDijkstra} for the cases bean models structurally.
   * The decoder branches the Conway (era 6) or Dijkstra (era 7) predicate-failure tree at each
   * level. Returns {@link Optional#empty()} for any other shape so the caller falls back.
   */
  public static Optional<ConwayApplyTxErr> decodeFirst(byte[] bytes) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(bytes));
      r.readArrayHeader(); // [Right a]            (len 1)
      r.readArrayHeader(); // [eraIndex, ApplyTxError]  (len 2)
      long eraIndex = r.readUInt(); // eraIndex (Conway = 6, Dijkstra = 7)
      // The failure list is definite below LENGTH_THRESHOLD elements and indefinite (0x9f ...
      // 0xff) at and above it, matching cardano-ledger-binary's encodeFoldableEncoder: a bare
      // `readArrayHeader() < 1` check mistakes an indefinite list (header -1) for an empty one.
      long outerListLen = r.readArrayHeader();
      if (outerListLen == 0 || (outerListLen < 0 && r.atBreak())) {
        return Optional.empty(); // empty failure list
      }
      if (eraIndex == DIJKSTRA_ERA_INDEX) {
        return decodeFirstDijkstra(r);
      }
      r.readArrayHeader(); // ConwayLedgerPredFailure  [ledgerTag, …]
      long ledgerTag = r.readUInt();
      if (ledgerTag == 3) { // ConwayGovFailure → ConwayGovPredFailure  [govTag, …]
        long govLen = r.readArrayHeader();
        long govTag = r.readUInt();
        if (govTag == 4
            && govLen == 3) { // ProposalDepositIncorrect [4, provided, required] (ToGroup)
          long provided = r.readUInt();
          long required = r.readUInt();
          return Optional.of(
              new ConwayApplyTxErr.GovernanceProposalDepositMismatch(provided, required));
        }
        if (govTag == 6 && govLen == 2) { // ConflictingCommitteeUpdate [6, Set Credential]
          return Optional.of(new ConwayApplyTxErr.ConflictingCommitteeUpdate(readCredentialSet(r)));
        }
        if (govTag == 10
            && govLen == 4) { // ProposalCantFollow [10, prevgaid, proposedVer, current]
          Transaction.Input prevAction = null;
          if (r.readArrayHeader() != 0) { // StrictMaybe GovActionId
            r.readArrayHeader(); // GovActionId [txId, ix]
            byte[] txId = CborSegments.bytes(r.readByteString());
            prevAction = new Transaction.Input(txId, r.readUInt());
          }
          r.readArrayHeader(); // proposedVer [major, minor]
          long pMaj = r.readUInt();
          long pMin = r.readUInt();
          r.readArrayHeader(); // currentVer [major, minor]
          long cMaj = r.readUInt();
          long cMin = r.readUInt();
          return Optional.of(
              new ConwayApplyTxErr.ProposalCantFollow(prevAction, pMaj, pMin, cMaj, cMin));
        }
        if (govTag == 11 && govLen == 3) { // InvalidGuardrailsScriptHash [11, provided, expected]
          byte[] provided = readStrictMaybeBytes(r);
          byte[] expected = readStrictMaybeBytes(r);
          return Optional.of(new ConwayApplyTxErr.InvalidGuardrailsScriptHash(provided, expected));
        }
        if (govTag == 8) { // InvalidPrevGovActionId [8, ProposalProcedure]
          r.readArrayHeader(); // ProposalProcedure [deposit, returnAddr, govAction, anchor]
          r.skipValue(); // deposit
          r.skipValue(); // returnAddr
          long gaLen = r.readArrayHeader(); // govAction [tag, …body]
          int type = (int) r.readUInt();
          for (long i = 1; i < gaLen; i++) {
            r.skipValue(); // skip the action body
          }
          r.readArrayHeader(); // anchor [url, dataHash]
          String url = r.readTextString();
          byte[] anchorHash = CborSegments.bytes(r.readByteString());
          return Optional.of(new ConwayApplyTxErr.InvalidPrevGovActionId(type, url, anchorHash));
        }
        if (govTag == 15) { // ZeroTreasuryWithdrawals (GovAction arg unread — 3168 needs no data)
          return Optional.of(new ConwayApplyTxErr.ZeroTreasuryWithdrawals());
        }
        if (govTag == 12) { // DisallowedProposalDuringBootstrap (arg unread — 3165 needs no data)
          return Optional.of(new ConwayApplyTxErr.DisallowedProposalDuringBootstrap());
        }
        if (govTag == 2 && govLen == 3) { // ProposalProcedureNetworkIdMismatch [2, account, net]
          byte[] account = CborSegments.bytes(r.readByteString());
          long net = r.readUInt();
          return Optional.of(new ConwayApplyTxErr.ProposalNetworkMismatch(account, net));
        }
        if (govTag == 3 && govLen == 3) { // TreasuryWithdrawalsNetworkIdMismatch [3, Set, net]
          r.readTag(); // 258 (set)
          List<byte[]> accounts = new ArrayList<>();
          readArrayElements(r, () -> accounts.add(CborSegments.bytes(r.readByteString())));
          long net = r.readUInt();
          return Optional.of(new ConwayApplyTxErr.TreasuryWithdrawalNetworkMismatch(accounts, net));
        }
        // NDC-5 ---------------------------------------------------------------------------
        if (govTag == 16 && govLen == 2) { // ProposalReturnAccountDoesNotExist [16, AccountAddress]
          byte[] account = CborSegments.bytes(r.readByteString());
          return Optional.of(new ConwayApplyTxErr.ProposalReturnAccountDoesNotExist(account));
        }
        // END NDC-5 -----------------------------------------------------------------------
        if (govTag == 0 && govLen == 2) { // GovActionsDoNotExist [0, NonEmpty GovActionId]
          List<Transaction.Input> ids = new ArrayList<>();
          readArrayElements(
              r,
              () -> {
                r.readArrayHeader(); // GovActionId [txId, index]
                byte[] txId = CborSegments.bytes(r.readByteString());
                ids.add(new Transaction.Input(txId, r.readUInt()));
              });
          return Optional.of(new ConwayApplyTxErr.GovActionsDoNotExist(ids));
        }
        if (govTag == 14 && govLen == 2) { // VotersDoNotExist [14, NonEmpty Voter]
          List<ConwayApplyTxErr.Voter> voters = new ArrayList<>();
          readArrayElements(
              r,
              () -> {
                r.readArrayHeader(); // Voter [tag, hash]
                int tag = (int) r.readUInt();
                byte[] h = CborSegments.bytes(r.readByteString());
                voters.add(new ConwayApplyTxErr.Voter(tag, h));
              });
          return Optional.of(new ConwayApplyTxErr.VotersDoNotExist(voters));
        }
        // NDC-4 committee: UnelectedCommitteeVoters [18, NonEmpty (Credential HotCommitteeRole)]
        if (govTag == 18 && govLen == 2) {
          return Optional.of(new ConwayApplyTxErr.UnelectedCommitteeVoters(readCredentialList(r)));
        }
        if (govLen == 2 && (govTag == 5 || govTag == 9)) { // (Voter, GovActionId) vote lists
          List<ConwayApplyTxErr.VoterVote> votes = readVotes(r);
          return Optional.of(
              govTag == 5 // DisallowedVoters(5) / VotingOnExpiredGovAction(9)
                  ? new ConwayApplyTxErr.DisallowedVoters(votes)
                  : new ConwayApplyTxErr.VotingOnExpiredActions(votes));
        }
        // NDC-3/4 (GOV): TreasuryWithdrawalReturnAccountsDoNotExist [17, NonEmpty AccountAddress]
        if (govTag == 17 && govLen == 2) {
          return Optional.of(
              new ConwayApplyTxErr.TreasuryWithdrawalReturnAccountsDoNotExist(readPlainList(r)));
        }
        return Optional.empty(); // other GOV failures not yet modelled
      }
      if (ledgerTag == 4) { // ConwayWdrlNotDelegatedToDRep [4, NonEmpty KeyHash] (plain list)
        return Optional.of(new ConwayApplyTxErr.WithdrawalsNotDelegatedToDRep(readPlainList(r)));
      }
      if (ledgerTag == 8) { // ConwayWithdrawalsMissingAccounts [8, {account => coin}]
        List<ConwayApplyTxErr.WithdrawalsMissingAccounts.Entry> entries = new ArrayList<>();
        readMapEntries(
            r,
            () -> {
              byte[] account = CborSegments.bytes(r.readByteString());
              entries.add(
                  new ConwayApplyTxErr.WithdrawalsMissingAccounts.Entry(account, r.readUInt()));
            });
        return Optional.of(new ConwayApplyTxErr.WithdrawalsMissingAccounts(entries));
      }
      if (ledgerTag == 9) { // ConwayIncompleteWithdrawals [9, {account => [supplied, expected]}]
        List<ConwayApplyTxErr.IncompleteWithdrawals.Mismatch> entries = new ArrayList<>();
        readMapEntries(
            r,
            () -> {
              byte[] account = CborSegments.bytes(r.readByteString());
              r.readArrayHeader(); // Mismatch as a value = [supplied, expected]
              long supplied = r.readUInt();
              entries.add(
                  new ConwayApplyTxErr.IncompleteWithdrawals.Mismatch(
                      account, supplied, r.readUInt()));
            });
        return Optional.of(new ConwayApplyTxErr.IncompleteWithdrawals(entries));
      }
      if (ledgerTag == 7) { // ConwayMempoolFailure [7, Text] (Rules/Ledger.hs:273)
        return Optional.of(new ConwayApplyTxErr.MempoolFailure(r.readTextString()));
      }
      if (ledgerTag
          == 6) { // ConwayTxRefScriptsSizeTooBig [6, measured, max] (ToGroup Mismatch Int)
        long measured = r.readUInt();
        long max = r.readUInt();
        return Optional.of(new ConwayApplyTxErr.RefScriptsSizeTooBig(measured, max));
      }
      if (ledgerTag
          == 5) { // ConwayTreasuryValueMismatch [5, computed, provided] (swapped Mismatch)
        long computed = r.readUInt();
        long provided = r.readUInt();
        return Optional.of(new ConwayApplyTxErr.TreasuryValueMismatch(computed, provided));
      }
      if (ledgerTag == 2) { // ConwayCertsFailure → CertFailure(1) → ConwayCertPredFailure[certTag]
        r.readArrayHeader();
        if (r.readUInt() != 1) {
          return Optional.empty(); // only CertFailure
        }
        r.readArrayHeader();
        long certTag = r.readUInt(); // DelegFailure(1) / PoolFailure(2) / GovCertFailure(3)
        if (certTag == 1) { // DelegFailure → ConwayDelegPredFailure [delegTag, …]
          long delegLen = r.readArrayHeader();
          long delegTag = r.readUInt();
          return decodeDelegFailure(r, delegTag, delegLen);
        }
        if (certTag == 2) { // PoolFailure → ShelleyPoolPredFailure [poolTag, …]
          return readPoolFailure(r, false);
        }
        if (certTag == 3) { // GovCertFailure → ConwayGovCertPredFailure [govcertTag, …]
          long govcertLen = r.readArrayHeader();
          long govcertTag = r.readUInt();
          if (govcertTag == 2 && govcertLen == 3) { // DRepIncorrectDeposit [2, provided, expected]
            long provided = r.readUInt();
            long expected = r.readUInt();
            return Optional.of(new ConwayApplyTxErr.DRepIncorrectDeposit(provided, expected));
          }
          if (govcertLen == 2
              && (govcertTag == 0 || govcertTag == 1 || govcertTag == 3 || govcertTag == 5)) {
            ConwayApplyTxErr.Cred cred = readCredential(r);
            return Optional.of(
                switch ((int) govcertTag) {
                  case 0 -> new ConwayApplyTxErr.DRepAlreadyRegistered(cred);
                  case 1 -> new ConwayApplyTxErr.DRepNotRegistered(cred);
                  case 3 -> new ConwayApplyTxErr.CommitteeHasPreviouslyResigned(cred);
                  default -> new ConwayApplyTxErr.UnknownCommitteeMember(cred); // 5
                });
          }
        }
        return Optional.empty(); // other CERTS failures not yet modelled
      }
      if (ledgerTag != 1) {
        return Optional.empty(); // ConwayCertsFailure(2) + other LEDGER failures not yet modelled
      }
      long utxowLen = r.readArrayHeader(); // ConwayUtxowPredFailure  [utxowTag, …]
      long utxowTag = r.readUInt();
      if (utxowTag == 8 && utxowLen == 1) { // InvalidMetadata (UTXOW Sum 8, no args)
        return Optional.of(new ConwayApplyTxErr.InvalidMetadata());
      }
      if (utxowTag == 1 && utxowLen == 2) { // InvalidWitnessesUTXOW (NonEmpty VKey — plain list)
        return Optional.of(new ConwayApplyTxErr.InvalidWitnesses(readPlainList(r)));
      }
      if (utxowLen == 2
          && (utxowTag == 2
              || utxowTag == 3
              || utxowTag == 4
              || utxowTag == 9
              || utxowTag == 16
              || utxowTag == 17)) {
        List<byte[]> hashes = readHashSet(r); // NonEmptySet KeyHash/ScriptHash
        return Optional.of(
            switch ((int) utxowTag) {
              case 2 -> new ConwayApplyTxErr.MissingSignatories(hashes);
              case 3 -> new ConwayApplyTxErr.MissingScripts(hashes);
              case 4 -> new ConwayApplyTxErr.FailingNativeScripts(hashes);
              case 9 -> new ConwayApplyTxErr.ExtraneousScripts(hashes);
              case 16 -> new ConwayApplyTxErr.MalformedScripts(hashes);
              // NDC-2: MalformedReferenceScripts (UTXOW Sum 17)
              default -> new ConwayApplyTxErr.MalformedReferenceScripts(hashes); // 17
            });
      }
      if (utxowLen == 2 && (utxowTag == 5 || utxowTag == 6)) { // single TxAuxDataHash
        byte[] hash = CborSegments.bytes(r.readByteString());
        return Optional.of(
            utxowTag == 5
                ? new ConwayApplyTxErr.MissingMetadataHash(hash)
                : new ConwayApplyTxErr.MissingMetadata(hash));
      }
      if (utxowTag == 7 && utxowLen == 3) { // ConflictingMetadataHash [7, provided, computed]
        byte[] provided = CborSegments.bytes(r.readByteString());
        byte[] computed = CborSegments.bytes(r.readByteString());
        return Optional.of(new ConwayApplyTxErr.ConflictingMetadataHash(provided, computed));
      }
      if (utxowLen == 3 && (utxowTag == 11 || utxowTag == 12)) { // datum failures [tag, setA, setB]
        List<byte[]> a = readHashSet(r);
        List<byte[]> b = readHashSet(r);
        return Optional.of(
            utxowTag == 11
                ? new ConwayApplyTxErr.MissingRequiredDatums(a, b)
                : new ConwayApplyTxErr.NotAllowedSupplementalDatums(a, b));
      }
      if (utxowTag == 13 && utxowLen == 3) { // PPViewHashesDontMatch [13, providedMaybe, computed]
        byte[] provided = readStrictMaybeBytes(r);
        byte[] computed = readStrictMaybeBytes(r);
        return Optional.of(new ConwayApplyTxErr.ScriptIntegrityHashMismatch(provided, computed));
      }
      if (utxowTag == 10 && utxowLen == 2) { // MissingRedeemers [10, NonEmpty (AsItem, ScriptHash)]
        long n = r.readArrayHeader();
        boolean indef = n < 0;
        List<ConwayApplyTxErr.SpendRedeemer> redeemers = new ArrayList<>();
        for (long i = 0; indef ? !r.atBreak() : i < n; i++) {
          r.readArrayHeader(); // (PlutusPurpose AsItem, ScriptHash)
          r.readArrayHeader(); // PlutusPurpose [tag, item]
          if (r.readUInt() != 0) {
            return Optional.empty(); // only Spending modelled; fall back for cert/propose/…
          }
          r.readArrayHeader(); // TxIn [txId, index]
          byte[] txId = CborSegments.bytes(r.readByteString());
          long ix = r.readUInt();
          byte[] scriptHash = CborSegments.bytes(r.readByteString());
          redeemers.add(
              new ConwayApplyTxErr.SpendRedeemer(new Transaction.Input(txId, ix), scriptHash));
        }
        if (indef && !r.tryReadBreak()) {
          throw new CborException("missing break after indefinite-length collection");
        }
        return Optional.of(new ConwayApplyTxErr.MissingRedeemers(redeemers));
      }
      if (utxowTag == 15 && utxowLen == 2) { // ExtraRedeemers [15, NonEmpty PlutusPurpose AsIx]
        List<ConwayApplyTxErr.RedeemerPointer> pointers = new ArrayList<>();
        readArrayElements(
            r,
            () -> {
              r.readArrayHeader(); // [tag, index]
              pointers.add(new ConwayApplyTxErr.RedeemerPointer((int) r.readUInt(), r.readUInt()));
            });
        return Optional.of(new ConwayApplyTxErr.ExtraneousRedeemers(pointers));
      }
      if (utxowTag != 0) {
        return Optional.empty(); // beyond the modelled UTXOW failures: fall back (long tail)
      }
      // UtxoFailure (UTXOW Sum 0) → a specific ConwayUtxoPredFailure.
      long predLen = r.readArrayHeader(); // the specific ConwayUtxoPredFailure array
      long predTag = r.readUInt();
      if (predTag == 0 && predLen == 2) { // UtxosFailure → ConwayUtxosPredFailure [utxosTag, …]
        long utxosLen = r.readArrayHeader();
        long utxosTag = r.readUInt();
        if (utxosTag == 0 && utxosLen == 3) { // ValidationTagMismatch [0, IsValid, descr]
          boolean declaredValid = r.readBool();
          long descrLen = r.readArrayHeader(); // TagMismatchDescription [tag, …]
          long descrTag = r.readUInt();
          if (descrTag == 0 && descrLen == 1) { // PassedUnexpectedly (no args)
            return Optional.of(
                new ConwayApplyTxErr.ValidationTagMismatch(declaredValid, List.of()));
          }
          if (descrTag != 1 || descrLen != 2) {
            return Optional.empty(); // an unmodelled TagMismatchDescription
          }
          long fails = r.readArrayHeader(); // NonEmpty FailureDescription
          boolean failsIndef = fails < 0;
          List<ConwayApplyTxErr.PlutusFailure> failures = new ArrayList<>();
          for (long i = 0; failsIndef ? !r.atBreak() : i < fails; i++) {
            if (r.readArrayHeader() != 3 || r.readUInt() != 1) {
              return Optional.empty(); // only PlutusFailure(1) exists on the wire
            }
            String description = r.readTextString();
            failures.add(
                new ConwayApplyTxErr.PlutusFailure(
                    description, CborSegments.bytes(r.readByteString())));
          }
          if (failsIndef && !r.tryReadBreak()) {
            throw new CborException("missing break after indefinite-length collection");
          }
          return failures.isEmpty() // NonEmpty on the wire; an empty list is PassedUnexpectedly
              ? Optional.empty()
              : Optional.of(new ConwayApplyTxErr.ValidationTagMismatch(declaredValid, failures));
        }
        if (utxosTag != 1) { // beyond ValidationTagMismatch(0) only CollectErrors(1) is modelled
          return Optional.empty();
        }
        long n = r.readArrayHeader(); // NonEmpty CollectError
        boolean collectIndef = n < 0;
        List<Integer> langs = new ArrayList<>();
        byte[] badTranslation = null;
        long collected = 0;
        while (collectIndef ? !r.atBreak() : collected < n) {
          r.readArrayHeader(); // CollectError [tag, arg]
          long collectTag = r.readUInt();
          if (collectTag == 2) { // NoCostModel → Language
            langs.add((int) r.readUInt());
          } else if (collectTag == 3) { // BadTranslation → the era's ContextError
            badTranslation = CborSegments.bytes(r.readRawItem());
          } else {
            r.skipValue(); // other CollectError args (NoRedeemer/NoWitness/BadTranslation)
          }
          collected++;
        }
        if (collectIndef && !r.tryReadBreak()) {
          throw new CborException("missing break after indefinite-length collection");
        }
        // A lone BadTranslation is the era's ContextError; with siblings only languages report.
        if (badTranslation != null && (n == 1 || (collectIndef && collected == 1))) {
          return Optional.of(new ConwayApplyTxErr.BadTranslation(badTranslation));
        }
        return langs.isEmpty()
            ? Optional.empty()
            : Optional.of(new ConwayApplyTxErr.MissingCostModels(langs));
      }
      if (predTag == 5 && predLen == 3) { // FeeTooSmallUTxO [5, minFee, suppliedFee]
        long minFee = r.readUInt();
        long suppliedFee = r.readUInt();
        return Optional.of(new ConwayApplyTxErr.FeeTooSmall(minFee, suppliedFee));
      }
      if (predTag == 1 && predLen == 2) { // BadInputsUTxO [1, 258([ [txId,ix], … ])]
        r.readTag(); // 258 (set)
        List<Transaction.Input> inputs = new ArrayList<>();
        readArrayElements(
            r,
            () -> {
              r.readArrayHeader(); // TxIn = [txId, index]
              byte[] txId = CborSegments.bytes(r.readByteString());
              long index = r.readUInt();
              inputs.add(new Transaction.Input(txId, index));
            });
        if (!inputs.isEmpty()) {
          return Optional.of(new ConwayApplyTxErr.BadInputsUtxo(inputs));
        }
      }
      if (predTag == 4 && predLen == 1) { // InputSetEmptyUTxO (no args)
        return Optional.of(new ConwayApplyTxErr.InputSetEmpty());
      }
      if (predTag == 3 && predLen == 3) { // MaxTxSizeUTxO [3, measured(supplied), max(expected)]
        long measured = r.readUInt();
        long max = r.readUInt();
        return Optional.of(new ConwayApplyTxErr.MaxTxSize(measured, max));
      }
      if (predTag == 19 && predLen == 1) { // NoCollateralInputs (no args)
        return Optional.of(new ConwayApplyTxErr.NoCollateralInputs());
      }
      if (predTag == 2 && predLen == 3) { // OutsideValidityIntervalUTxO [2, ValidityInterval, slot]
        r.readArrayHeader(); // ValidityInterval [invalidBefore, invalidHereafter]
        OptionalLong before = readStrictMaybeSlot(r);
        OptionalLong hereafter = readStrictMaybeSlot(r);
        long currentSlot = r.readUInt();
        return Optional.of(
            new ConwayApplyTxErr.OutsideValidityInterval(before, hereafter, currentSlot));
      }
      if (predTag == 12 && predLen == 3) { // InsufficientCollateral [12, DeltaCoin, Coin]
        long balance = r.readInt(); // DeltaCoin (signed)
        long required = r.readUInt();
        return Optional.of(new ConwayApplyTxErr.InsufficientCollateral(balance, required));
      }
      if (predTag == 20 && predLen == 3) { // IncorrectTotalCollateralField [20, DeltaCoin, Coin]
        long provided = r.readInt(); // DeltaCoin (signed)
        long declared = r.readUInt();
        return Optional.of(new ConwayApplyTxErr.IncorrectTotalCollateral(provided, declared));
      }
      if (predTag == 17 && predLen == 2) { // OutsideForecast [17, SlotNo]
        return Optional.of(new ConwayApplyTxErr.OutsideForecast(r.readUInt()));
      }
      if (predTag == 6 && predLen == 3) { // ValueNotConservedUTxO [6, consumed, produced]
        MaryVal consumed = readMaryValue(r);
        MaryVal produced = readMaryValue(r);
        return Optional.of(
            new ConwayApplyTxErr.ValueNotConserved(
                consumed.coin(), consumed.assets(), produced.coin(), produced.assets()));
      }
      if (predTag == 15 && predLen == 2) { // CollateralContainsNonADA [15, Value]
        MaryVal v = readMaryValue(r);
        return Optional.of(new ConwayApplyTxErr.NonAdaCollateral(v.coin(), v.assets()));
      }
      if (predTag == 14 && predLen == 3) { // ExUnitsTooBigUTxO [14, max, provided] (swapped)
        long[] max = readExUnits(r);
        long[] provided = readExUnits(r);
        return Optional.of(
            new ConwayApplyTxErr.ExecutionUnitsTooLarge(provided[0], provided[1], max[0], max[1]));
      }
      if (predTag == 7 && predLen == 3) { // WrongNetwork [7, Network, NonEmptySet Addr]
        long network = r.readUInt();
        List<byte[]> addrs = readHashSet(r); // tag-258 + array of raw addresses
        return Optional.of(new ConwayApplyTxErr.WrongNetwork((int) network, addrs));
      }
      // NDC-5 ---------------------------------------------------------------------------
      if (predTag == 8 && predLen == 3) { // WrongNetworkWithdrawal [8, Network, NonEmptySet Acct]
        long network = r.readUInt();
        List<byte[]> accounts = readHashSet(r); // tag-258 + array of raw account addresses
        return Optional.of(new ConwayApplyTxErr.WrongNetworkWithdrawal((int) network, accounts));
      }
      if (predTag == 16 && predLen == 3) { // WrongNetworkInTxBody [16, expected, supplied]
        long expected = r.readUInt();
        long supplied = r.readUInt();
        return Optional.of(
            new ConwayApplyTxErr.WrongNetworkInTxBody((int) expected, (int) supplied));
      }
      // END NDC-5 -----------------------------------------------------------------------
      if (predTag == 13 && predLen == 2) { // ScriptsNotPaidUTxO [13, UTxO map {TxIn: TxOut}]
        List<ConwayApplyTxErr.CollateralEntry> entries = new ArrayList<>();
        readMapEntries(
            r,
            () -> {
              r.readArrayHeader(); // TxIn [txId, index]
              byte[] txId = CborSegments.bytes(r.readByteString());
              long ix = r.readUInt();
              ConwayApplyTxErr.OutputTooBig.Output out = readBabbageOutput(r); // TxOut
              entries.add(
                  new ConwayApplyTxErr.CollateralEntry(new Transaction.Input(txId, ix), out));
            });
        return Optional.of(new ConwayApplyTxErr.ScriptsNotPaidUtxo(entries));
      }
      if (predTag == 18 && predLen == 3) { // TooManyCollateralInputs [18, maximum, counted]
        long maximum = r.readUInt();
        long counted = r.readUInt();
        return Optional.of(new ConwayApplyTxErr.TooManyCollateralInputs(maximum, counted));
      }
      if (predTag == 10 && predLen == 2) { // OutputBootAddrAttrsTooBig [10, NonEmpty TxOut]
        List<ConwayApplyTxErr.OutputTooBig.Output> outs = new ArrayList<>();
        readArrayElements(r, () -> outs.add(readBabbageOutput(r)));
        return Optional.of(new ConwayApplyTxErr.BootstrapAddrAttrsTooBig(outs));
      }
      if (predTag == 11 && predLen == 2) { // OutputTooBigUTxO [11, NonEmpty (Int, Int, TxOut)]
        List<ConwayApplyTxErr.OutputTooBig.Output> outs = new ArrayList<>();
        readArrayElements(
            r,
            () -> {
              r.readArrayHeader(); // (Int, Int, TxOut)
              r.readInt();
              r.readInt(); // the two Ints (size / limit)
              outs.add(readBabbageOutput(r));
            });
        return Optional.of(new ConwayApplyTxErr.OutputTooBig(outs));
      }
      if (predTag == 21 && predLen == 2) { // BabbageOutputTooSmallUTxO [21, NonEmpty (TxOut, Coin)]
        List<ConwayApplyTxErr.BabbageOutputTooSmall.Entry> entries = new ArrayList<>();
        readArrayElements(
            r,
            () -> {
              r.readArrayHeader(); // (TxOut, Coin)
              ConwayApplyTxErr.OutputTooBig.Output out = readBabbageOutput(r);
              long minRequired = r.readUInt();
              entries.add(new ConwayApplyTxErr.BabbageOutputTooSmall.Entry(out, minRequired));
            });
        return Optional.of(new ConwayApplyTxErr.BabbageOutputTooSmall(entries));
      }
      if (predTag == 22 && predLen == 2) { // BabbageNonDisjointRefInputs [22, NonEmpty TxIn]
        List<Transaction.Input> inputs = new ArrayList<>();
        readArrayElements(
            r,
            () -> {
              r.readArrayHeader(); // TxIn = [txId, index]
              byte[] txId = CborSegments.bytes(r.readByteString());
              inputs.add(new Transaction.Input(txId, r.readUInt()));
            });
        if (!inputs.isEmpty()) {
          return Optional.of(new ConwayApplyTxErr.BabbageNonDisjointRefInputs(inputs));
        }
      }
      return Optional.empty();
    } catch (RuntimeException unrecognized) {
      return Optional.empty();
    }
  }

  /** Conway sets (enc ver &ge; 9) are prefixed with the CBOR "set" semantic tag (258). */
  private static final long SET_TAG = 258;

  /**
   * The {@link ConwayApplyTxErr.BadTranslation} a PlutusV1 or V2 script of {@code tx} meets at
   * script collection, when {@code tx} carries a Conway-only body field: the {@code
   * ConwayContextError} {@link ScriptContextBuilder#guardConwayFeaturesForPlutusV1V2} raises, in
   * upstream's bytes. Empty when the guard passes, or when the field to encode cannot be read from
   * {@code rawBody} (null for a transaction held without its bytes).
   *
   * <p>The rule: the PlutusV1 and V2 {@code toPlutusTxInfo} call {@code
   * guardConwayFeaturesForPlutusV1V2} before anything else (cardano-ledger {@code a8202cd7f3}
   * {@code eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:368-397, :423, :467}; {@code
   * cardano-ledger-conway-1.22.1.0} {@code :352-381, :405, :442}), and its error is encoded {@code
   * Sum … 11 !> To coin}, {@code 12 !> To votingProcedures}, {@code 13 !> To proposalProcedures},
   * {@code 14 !> To coin} (pin {@code :255-262}; relays {@code :239-246}). The voting procedures
   * are a {@code Map Voter (Map GovActionId VotingProcedure)} re-encoded in key order ({@code
   * Conway/Governance/Procedures.hs:351-355, :394-405, :500-505} at the pin; relays {@code
   * :332-336, :359-370, :458-463}); the proposals an {@code OSet}: the set tag and the list in
   * transaction order ({@code libs/cardano-data/src/Data/OSet/Strict.hs:112-113}, both trees).
   */
  public static Optional<ConwayApplyTxErr> plutusV1V2ContextError(Transaction tx, byte[] rawBody) {
    try {
      ScriptContextBuilder.guardConwayFeaturesForPlutusV1V2(tx);
      return Optional.empty();
    } catch (ScriptContextBuilder.ContextError refused) {
      CborWriter w = new CborWriter().writeArrayHeader(2);
      switch (refused.reason()) {
        case CURRENT_TREASURY_FIELD_NOT_SUPPORTED ->
            w.writeUInt(11).writeUInt(tx.currentTreasuryValue()); // a Word64 coin, raw bits
        case VOTING_PROCEDURES_FIELD_NOT_SUPPORTED -> {
          byte[] votes = bodyField(rawBody, 19);
          if (votes == null) {
            return Optional.empty();
          }
          w.writeUInt(12).writeEncoded(StockCbor.reencode(VOTING_PROCEDURES, votes));
        }
        case PROPOSAL_PROCEDURES_FIELD_NOT_SUPPORTED -> {
          byte[] proposals = bodyField(rawBody, 20);
          if (proposals == null) {
            return Optional.empty();
          }
          w.writeUInt(13).writeEncoded(StockCbor.reencode(PROPOSAL_PROCEDURES, proposals));
        }
        case TREASURY_DONATION_FIELD_NOT_SUPPORTED -> w.writeUInt(14).writeUInt(tx.donation());
        default -> {
          return Optional.empty();
        }
      }
      return Optional.of(new ConwayApplyTxErr.BadTranslation(w.toByteArray()));
    }
  }

  /**
   * Resolve the Conway {@link ConwayApplyTxErr.BadTranslation} for a Phase-2 script-collection
   * {@link ValidationException} raised by {@link Phase2Validator}, inspecting the typed {@link
   * ValidationException#scriptLanguage()} and {@link ValidationException#contextError()} fields
   * before falling back to message inspection.
   */
  public static Optional<ConwayApplyTxErr> conwayContextError(
      ValidationException phase2Exception, Transaction tx, byte[] rawBody) {
    if (phase2Exception == null) {
      return Optional.empty();
    }
    WitnessSet.PlutusScript.Language lang = phase2Exception.scriptLanguage().orElse(null);
    ScriptContextBuilder.ContextError ctxErr = phase2Exception.contextError().orElse(null);
    if (lang == WitnessSet.PlutusScript.Language.V1
        || lang == WitnessSet.PlutusScript.Language.V2) {
      Optional<ConwayApplyTxErr> v1v2 = plutusV1V2ContextError(tx, rawBody);
      if (v1v2.isPresent()) {
        return v1v2;
      }
    }
    if (ctxErr != null) {
      return switch (ctxErr.reason()) {
        case BYRON_TX_OUT_IN_CONTEXT -> {
          byte[] src = encodeTxOutSourceCbor(ctxErr);
          yield src == null
              ? Optional.empty()
              : Optional.of(
                  new ConwayApplyTxErr.BadTranslation(
                      new CborWriter()
                          .writeArrayHeader(2)
                          .writeUInt(8)
                          .writeArrayHeader(2)
                          .writeUInt(0)
                          .writeEncoded(src)
                          .toByteArray()));
        }
        case TIME_TRANSLATION_PAST_HORIZON ->
            Optional.of(
                new ConwayApplyTxErr.BadTranslation(
                    new CborWriter()
                        .writeArrayHeader(2)
                        .writeUInt(8)
                        .writeArrayHeader(2)
                        .writeUInt(7)
                        .writeText(ctxErr.detail())
                        .toByteArray()));
        case REFERENCE_INPUTS_NOT_DISJOINT_FROM_INPUTS ->
            Optional.of(
                new ConwayApplyTxErr.BadTranslation(
                    encodeReferenceInputsNotDisjoint(ctxErr.nonDisjointRefInputs())));
        case REDEEMER_POINTER_POINTS_TO_NOTHING -> {
          WitnessSet.Redeemer.Tag tag = ctxErr.redeemerTag().orElse(null);
          yield tag == null || tag.ordinal() > 5
              ? Optional.empty()
              : Optional.of(
                  new ConwayApplyTxErr.BadTranslation(
                      new CborWriter()
                          .writeArrayHeader(2)
                          .writeUInt(8)
                          .writeArrayHeader(2)
                          .writeUInt(2)
                          .writeArrayHeader(2)
                          .writeUInt(tag.ordinal())
                          .writeUInt(Integer.toUnsignedLong(ctxErr.redeemerIndex()))
                          .toByteArray()));
        }
        case CURRENT_TREASURY_FIELD_NOT_SUPPORTED,
            VOTING_PROCEDURES_FIELD_NOT_SUPPORTED,
            PROPOSAL_PROCEDURES_FIELD_NOT_SUPPORTED,
            TREASURY_DONATION_FIELD_NOT_SUPPORTED ->
            lang == null
                    || lang == WitnessSet.PlutusScript.Language.V1
                    || lang == WitnessSet.PlutusScript.Language.V2
                ? plutusV1V2ContextError(tx, rawBody)
                : Optional.empty();
        default -> Optional.empty();
      };
    }
    if (lang != null) {
      // Language was known (and not V1/V2 above, or V1/V2 had no Conway feature error) and no typed
      // ContextError was attached; inspect only the message detail without re-running the V1/V2
      // feature guard.
      return conwayContextErrorFromDetail(phase2Exception.getMessage());
    }
    return conwayContextError(phase2Exception.getMessage(), tx, rawBody);
  }

  /**
   * Resolve the Conway {@link ConwayApplyTxErr.BadTranslation} for a Phase-2 script-collection
   * {@link ValidationException} message raised by {@link Phase2Validator}. Only PlutusV1 and
   * PlutusV2 scripts run {@link ScriptContextBuilder#guardConwayFeaturesForPlutusV1V2}; a PlutusV3
   * or PlutusV4 script failing context translation (such as {@code ByronTxOutInContext}) on a
   * transaction that also carries a Conway-only body field must encode its own context error rather
   * than a V1/V2 feature refusal.
   */
  public static Optional<ConwayApplyTxErr> conwayContextError(
      String phase2Message, Transaction tx, byte[] rawBody) {
    boolean isV1OrV2 =
        phase2Message == null
            || phase2Message.contains("for the PlutusV1 script")
            || phase2Message.contains("for the PlutusV2 script");
    if (isV1OrV2) {
      Optional<ConwayApplyTxErr> v1v2 = plutusV1V2ContextError(tx, rawBody);
      if (v1v2.isPresent()) {
        return v1v2;
      }
    }
    return conwayContextErrorFromDetail(phase2Message);
  }

  private static Optional<ConwayApplyTxErr> conwayContextErrorFromDetail(String phase2Message) {
    if (phase2Message == null) {
      return Optional.empty();
    }
    String inner = extractBadTranslationDetail(phase2Message);
    if (inner == null) {
      return Optional.empty();
    }
    if (inner.startsWith("ByronTxOutInContext: ")) {
      byte[] src = encodeTxOutSourceCbor(inner.substring("ByronTxOutInContext: ".length()).trim());
      if (src != null) {
        return Optional.of(
            new ConwayApplyTxErr.BadTranslation(
                new CborWriter()
                    .writeArrayHeader(2)
                    .writeUInt(8)
                    .writeArrayHeader(2)
                    .writeUInt(0)
                    .writeEncoded(src)
                    .toByteArray()));
      }
    }
    if (inner.startsWith("TimeTranslationPastHorizon: ")) {
      String detail = inner.substring("TimeTranslationPastHorizon: ".length());
      return Optional.of(
          new ConwayApplyTxErr.BadTranslation(
              new CborWriter()
                  .writeArrayHeader(2)
                  .writeUInt(8)
                  .writeArrayHeader(2)
                  .writeUInt(7)
                  .writeText(detail)
                  .toByteArray()));
    }
    if (inner.startsWith("ReferenceInputsNotDisjointFromInputs: ")) {
      String detail = inner.substring("ReferenceInputsNotDisjointFromInputs: ".length()).trim();
      if (!detail.isEmpty()) {
        try {
          List<Transaction.Input> inputs = new ArrayList<>();
          for (String part : detail.split(", ")) {
            int hash = part.lastIndexOf('#');
            byte[] txId = HexFormat.of().parseHex(part.substring(0, hash));
            long ix = Long.parseUnsignedLong(part.substring(hash + 1));
            inputs.add(new Transaction.Input(txId, ix));
          }
          if (!inputs.isEmpty()) {
            return Optional.of(
                new ConwayApplyTxErr.BadTranslation(encodeReferenceInputsNotDisjoint(inputs)));
          }
        } catch (RuntimeException malformed) {
          return Optional.empty();
        }
      }
    }
    return Optional.empty();
  }

  private static String extractBadTranslationDetail(String msg) {
    String prefix = "CollectErrors [BadTranslation (";
    int start = msg.indexOf(prefix);
    if (start < 0) {
      return null;
    }
    int end = msg.lastIndexOf(")] for the Plutus");
    if (end <= start + prefix.length()) {
      return null;
    }
    return msg.substring(start + prefix.length(), end);
  }

  private static byte[] encodeTxOutSourceCbor(ScriptContextBuilder.ContextError ctxErr) {
    if (ctxErr.sourceInput().isPresent()) {
      Transaction.Input in = ctxErr.sourceInput().get();
      return new CborWriter()
          .writeArrayHeader(2)
          .writeUInt(0)
          .writeArrayHeader(2)
          .writeBytes(in.txId())
          .writeUInt(in.index())
          .toByteArray();
    }
    if (ctxErr.sourceOutputIndex().isPresent()) {
      return new CborWriter()
          .writeArrayHeader(2)
          .writeUInt(1)
          .writeUInt(ctxErr.sourceOutputIndex().getAsInt())
          .toByteArray();
    }
    return encodeTxOutSourceCbor(ctxErr.detail());
  }

  /**
   * Encode {@code ReferenceInputsNotDisjointFromInputs} (Conway {@code ContextError} tag 15) as
   * {@code [15, nonEmptySet<TxIn>]}: the set carries the 258 tag and the inputs in canonical {@code
   * TxIn} order.
   */
  private static byte[] encodeReferenceInputsNotDisjoint(List<Transaction.Input> inputs) {
    CborWriter w = new CborWriter().writeArrayHeader(2).writeUInt(15);
    writeTxInSet(w, inputs);
    return w.toByteArray();
  }

  /** Write a 258-tagged set of TxIns in canonical {@code TxIn} order (definite or indefinite). */
  private static void writeTxInSet(CborWriter w, List<Transaction.Input> inputs) {
    List<Transaction.Input> ordered = inputs.stream().sorted(TXIN_ORDER).toList();
    w.writeTag(SET_TAG);
    boolean indef = beginColl(w, ordered.size());
    for (Transaction.Input in : ordered) {
      w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
    }
    endColl(w, indef);
  }

  /**
   * Read a 258-tagged set of TxIns — definite or indefinite — the inverse of {@link #writeTxInSet}.
   * Upstream also produces the untagged {@code NonEmpty} list form ({@code
   * Cardano/Ledger/Conway/TxInfo.hs:197, 268-287}), so the set tag is consumed only when one is
   * present — never unconditionally.
   */
  private static List<Transaction.Input> readTxInSet(CborReader r) {
    if (r.peekMajorType() == 6) {
      r.readTag(); // 258 (set)
    }
    List<Transaction.Input> inputs = new ArrayList<>();
    readArrayElements(
        r,
        () -> {
          r.readArrayHeader(); // TxIn = [txId, index]
          byte[] txId = CborSegments.bytes(r.readByteString());
          inputs.add(new Transaction.Input(txId, r.readUInt()));
        });
    return inputs;
  }

  /**
   * Read a Conway {@code ContextError} in its wire form. Only tag 15 ({@code
   * ReferenceInputsNotDisjointFromInputs}, {@code [15, nonEmptySet<TxIn>]}) is modelled; any other
   * shape reads as empty.
   */
  public static Optional<ScriptContextBuilder.ContextError> readConwayContextError(CborReader r) {
    long len = r.readArrayHeader();
    if (len != 2 || r.readUInt() != 15) {
      return Optional.empty();
    }
    List<Transaction.Input> inputs = readTxInSet(r);
    return inputs.isEmpty()
        ? Optional.empty()
        : Optional.of(
            ScriptContextBuilder.ContextError.referenceInputsNotDisjointFromInputs(inputs));
  }

  private static byte[] encodeTxOutSourceCbor(String detail) {
    if (detail == null) {
      return null;
    }
    try {
      if (detail.startsWith("TxOutFromOutput ")) {
        long ix = Long.parseUnsignedLong(detail.substring("TxOutFromOutput ".length()).trim());
        return new CborWriter().writeArrayHeader(2).writeUInt(1).writeUInt(ix).toByteArray();
      }
      if (detail.startsWith("TxOutFromInput ")) {
        String ref = detail.substring("TxOutFromInput ".length()).trim();
        int hash = ref.indexOf('#');
        if (hash > 0) {
          byte[] txId = java.util.HexFormat.of().parseHex(ref.substring(0, hash));
          long ix = Long.parseUnsignedLong(ref.substring(hash + 1));
          return new CborWriter()
              .writeArrayHeader(2)
              .writeUInt(0)
              .writeArrayHeader(2)
              .writeBytes(txId)
              .writeUInt(ix)
              .toByteArray();
        }
      }
    } catch (RuntimeException malformed) {
      return null;
    }
    return null;
  }

  /**
   * Wrap a {@code ConwayContextError} (outer tag {@code 0..15}) in {@code DijkstraContextError}'s
   * {@code ConwayContextError} constructor ({@code [16, conwayContextError]}) when surfaced in the
   * Dijkstra era ({@code Dijkstra/TxInfo.hs:157, :263} at {@code 505fa722}). Alonzo-level context
   * errors ({@code [8, [1, ...]]}, {@code [8, [7, ...]]}) and {@code CertificateNotSupported}
   * ({@code [9, cert]}) are re-nested under {@code BabbageContextError(8) -> AlonzoContextError(8)}
   * ({@code [16, [8, [8, ...]]]}) to match rc-2026w41. Already-wrapped {@code DijkstraContextError}
   * payloads (outer tag {@code >= 16}) are returned unchanged.
   */
  public static ConwayApplyTxErr.BadTranslation wrapDijkstraContextError(
      ConwayApplyTxErr.BadTranslation bt) {
    byte[] raw = bt.contextError();
    if (raw == null || raw.length < 2) {
      return bt;
    }
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(raw));
      long len = r.readArrayHeader();
      if (len >= 1) {
        long tag = r.readUInt();
        if (tag >= 16) {
          return bt;
        }
        if (tag == 8 && len == 2) {
          byte[] inner = CborSegments.bytes(r.readRawItem());
          CborReader ir = new CborReader(MemorySegment.ofArray(inner));
          if (ir.readArrayHeader() >= 1) {
            long innerTag = ir.readUInt();
            if (innerTag == 1 || innerTag == 7) {
              return new ConwayApplyTxErr.BadTranslation(
                  new CborWriter()
                      .writeArrayHeader(2)
                      .writeUInt(16)
                      .writeArrayHeader(2)
                      .writeUInt(8)
                      .writeArrayHeader(2)
                      .writeUInt(8)
                      .writeEncoded(inner)
                      .toByteArray());
            }
          }
        }
        if (tag == 9 && len == 2) {
          return new ConwayApplyTxErr.BadTranslation(
              new CborWriter()
                  .writeArrayHeader(2)
                  .writeUInt(16)
                  .writeArrayHeader(2)
                  .writeUInt(8)
                  .writeArrayHeader(2)
                  .writeUInt(8)
                  .writeEncoded(raw)
                  .toByteArray());
        }
        return new ConwayApplyTxErr.BadTranslation(
            new CborWriter().writeArrayHeader(2).writeUInt(16).writeEncoded(raw).toByteArray());
      }
    } catch (RuntimeException ignored) {
    }
    return bt;
  }

  /**
   * {@code Voter = [0|1|2|3|4, hash]}: committee key, committee script, DRep key, DRep script, pool
   * ({@code Conway/Governance/Procedures.hs:394-405} at the pin).
   */
  private static final StockCbor.Shape VOTER =
      StockCbor.sum(
          new StockCbor.Shape[] {StockCbor.BYTES},
          new StockCbor.Shape[] {StockCbor.BYTES},
          new StockCbor.Shape[] {StockCbor.BYTES},
          new StockCbor.Shape[] {StockCbor.BYTES},
          new StockCbor.Shape[] {StockCbor.BYTES});

  /**
   * The derived {@code Ord Voter}: {@code CommitteeVoter < DRepVoter < StakePoolVoter}, and within
   * a credential {@code ScriptHashObj < KeyHashObj} ({@code Procedures.hs:351-355}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:98-101}), then the hash. Over the
   * wire tags that is 1, 0, 3, 2, 4.
   */
  private static final Comparator<byte[]> VOTER_ORDER =
      (a, b) -> {
        CborReader ra = new CborReader(MemorySegment.ofArray(a));
        CborReader rb = new CborReader(MemorySegment.ofArray(b));
        ra.readArrayHeader();
        rb.readArrayHeader();
        int byRank = Integer.compare(voterRank(ra.readUInt()), voterRank(rb.readUInt()));
        return byRank != 0
            ? byRank
            : Arrays.compareUnsigned(
                CborSegments.bytes(ra.readByteString()), CborSegments.bytes(rb.readByteString()));
      };

  private static int voterRank(long tag) {
    return switch ((int) tag) {
      case 1 -> 0; // CommitteeVoter (ScriptHashObj)
      case 0 -> 1; // CommitteeVoter (KeyHashObj)
      case 3 -> 2; // DRepVoter (ScriptHashObj)
      case 2 -> 3; // DRepVoter (KeyHashObj)
      default -> 4; // StakePoolVoter
    };
  }

  /** The derived {@code Ord GovActionId}: the transaction id's bytes, then the index. */
  private static final Comparator<byte[]> GOV_ACTION_ID_ORDER =
      (a, b) -> {
        CborReader ra = new CborReader(MemorySegment.ofArray(a));
        CborReader rb = new CborReader(MemorySegment.ofArray(b));
        ra.readArrayHeader();
        rb.readArrayHeader();
        int byTx =
            Arrays.compareUnsigned(
                CborSegments.bytes(ra.readByteString()), CborSegments.bytes(rb.readByteString()));
        return byTx != 0 ? byTx : Long.compareUnsigned(ra.readUInt(), rb.readUInt());
      };

  /**
   * {@code VotingProcedures}: {@code Map Voter (Map GovActionId VotingProcedure)}, each {@code
   * VotingProcedure = [vote, anchor / null]} ({@code Procedures.hs:428-429, :500-505} at the pin).
   */
  private static final StockCbor.Shape VOTING_PROCEDURES =
      StockCbor.map(
          VOTER,
          StockCbor.map(
              StockShapes.GOV_ACTION_ID,
              StockCbor.rec(StockCbor.UINT, StockCbor.nullable(StockShapes.ANCHOR)),
              GOV_ACTION_ID_ORDER),
          VOTER_ORDER);

  /** {@code OSet ProposalProcedure}: tag 258 and the list in transaction order. */
  private static final StockCbor.Shape PROPOSAL_PROCEDURES =
      (in, out) -> {
        if (in.peekMajorType() == 6) {
          long tag = in.readTag();
          if (tag != SET_TAG) {
            throw new com.zw3rk.bean.cbor.CborException("expected set tag 258, found " + tag);
          }
        }
        List<byte[]> items = new ArrayList<>();
        StockCbor.forEachItem(
            in,
            in.readArrayHeader(),
            () -> items.add(StockCbor.one(StockShapes.PROPOSAL_PROCEDURE, in)));
        out.writeTag(SET_TAG);
        StockCbor.writeList(out, items);
      };

  /** The raw value of top-level {@code transaction_body} key {@code key}, or null. */
  private static byte[] bodyField(byte[] rawBody, long key) {
    if (rawBody == null) {
      return null;
    }
    CborReader r = ConwayTx.bodyReader(rawBody);
    long n = r.readMapHeader();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      long k = r.readUInt();
      if (k == key) {
        return CborSegments.bytes(r.readRawItem());
      }
      r.skipValue();
    }
    return null;
  }

  private static void encodeLedgerFailure(CborWriter w, ConwayApplyTxErr f) {
    switch (f) {
      case ConwayApplyTxErr.BadInputsUtxo b -> {
        beginConwayUtxoFailure(w);
        w.writeArrayHeader(2).writeUInt(1); // ConwayUtxoPredFailure.BadInputsUTxO (Sum tag 1)
        // arg: NonEmptySet TxIn — Conway (enc ver >= 9) prefixes the set with tag 258, then the
        // (exact-len <= 23, else indefinite) array of TxIns.
        List<Transaction.Input> ordered = b.inputs().stream().sorted(TXIN_ORDER).toList();
        w.writeTag(SET_TAG);
        boolean indef = beginColl(w, ordered.size());
        for (Transaction.Input in : ordered) {
          w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index()); // TxIn = [txId, index]
        }
        endColl(w, indef);
      }
      case ConwayApplyTxErr.FeeTooSmall fee -> {
        beginConwayUtxoFailure(w);
        // ConwayUtxoPredFailure.FeeTooSmallUTxO (Sum tag 5) carries a Mismatch RelGTEQ Coin,
        // encoded
        // ToGroup (the two Coins inline) in swapped order => [5, expected(minFee),
        // supplied(theFee)].
        // Oracle-confirmed: cardano-cli 10.15.1 decodes this as Mismatch {supplied, expected}.
        w.writeArrayHeader(3).writeUInt(5).writeUInt(fee.minFee()).writeUInt(fee.suppliedFee());
      }
      case ConwayApplyTxErr.InputSetEmpty ignored -> {
        beginConwayUtxoFailure(w);
        w.writeArrayHeader(1).writeUInt(4); // InputSetEmptyUTxO (Sum 4, no args)
      }
      case ConwayApplyTxErr.MaxTxSize mx -> {
        beginConwayUtxoFailure(w);
        // MaxTxSizeUTxO (Sum 3) !> ToGroup mm (NO swap, unlike FeeTooSmall) —
        // EncCBORGroup(Mismatch)
        // = [mismatchSupplied, mismatchExpected] = [measured, max] (verified vs cardano-ledger).
        w.writeArrayHeader(3).writeUInt(3).writeUInt(mx.measured()).writeUInt(mx.max());
      }
      case ConwayApplyTxErr.InvalidMetadata ignored -> {
        // A UTXOW-level failure (sibling of UtxoFailure), no UtxoFailure wrapper, no args:
        // ConwayLedgerPredFailure.ConwayUtxowFailure(1) →
        // ConwayUtxowPredFailure.InvalidMetadata(8).
        w.writeArrayHeader(2).writeUInt(1);
        w.writeArrayHeader(1).writeUInt(8);
      }
      case ConwayApplyTxErr.MissingCostModels mcm -> {
        w.writeArrayHeader(2).writeUInt(1); // ConwayUtxowFailure
        w.writeArrayHeader(2).writeUInt(0); // UtxoFailure
        w.writeArrayHeader(2).writeUInt(0); // UtxosFailure
        w.writeArrayHeader(2).writeUInt(1); // CollectErrors [1, NonEmpty CollectError]
        boolean indef = beginColl(w, mcm.languages().size());
        for (int lang : mcm.languages()) {
          w.writeArrayHeader(2)
              .writeUInt(2)
              .writeUInt(lang); // CollectError [2=NoCostModel, Language]
        }
        endColl(w, indef);
      }
      case ConwayApplyTxErr.BadTranslation bt -> {
        w.writeArrayHeader(2).writeUInt(1); // ConwayUtxowFailure
        w.writeArrayHeader(2).writeUInt(0); // UtxoFailure
        w.writeArrayHeader(2).writeUInt(0); // UtxosFailure
        w.writeArrayHeader(2).writeUInt(1); // CollectErrors [1, NonEmpty CollectError]
        w.writeArrayHeader(1); // the first script whose translation failed, alone (merge)
        // CollectError [3=BadTranslation, ContextError] (Alonzo/Plutus/Context.hs:431 at the pin)
        w.writeArrayHeader(2).writeUInt(3).writeEncoded(bt.contextError());
      }
      case ConwayApplyTxErr.ValidationTagMismatch vtm -> {
        w.writeArrayHeader(2).writeUInt(1); // ConwayUtxowFailure
        w.writeArrayHeader(2).writeUInt(0); // UtxoFailure
        w.writeArrayHeader(2).writeUInt(0); // UtxosFailure
        // ValidationTagMismatch = Sum 0 !> To IsPhase2Valid !> To TagMismatchDescription.
        // IsPhase2Valid encodes as a plain CBOR bool (EncCBOR = encCBOR . isPhase2Valid).
        w.writeArrayHeader(3).writeUInt(0).writeBool(vtm.declaredValid());
        if (vtm.failures().isEmpty()) {
          w.writeArrayHeader(1).writeUInt(0); // TagMismatchDescription.PassedUnexpectedly (Sum 0)
        } else {
          w.writeArrayHeader(2).writeUInt(1); // FailedUnexpectedly (Sum 1) !> To (NonEmpty …)
          boolean indef = beginColl(w, vtm.failures().size());
          for (ConwayApplyTxErr.PlutusFailure pf : vtm.failures()) {
            // FailureDescription.PlutusFailure = Sum 1 !> To Text !> To ByteString. Tag 1, not 0:
            // upstream kept the numbering of a removed constructor for N2C stability.
            w.writeArrayHeader(3)
                .writeUInt(1)
                .writeText(pf.description())
                .writeBytes(pf.reconstructionDetail());
          }
          endColl(w, indef);
        }
      }
      case ConwayApplyTxErr.MissingRedeemers mr -> {
        w.writeArrayHeader(2).writeUInt(1); // ConwayUtxowFailure
        w.writeArrayHeader(2).writeUInt(10); // MissingRedeemers [10, NonEmpty (AsItem, ScriptHash)]
        boolean indef = beginColl(w, mr.redeemers().size());
        for (ConwayApplyTxErr.SpendRedeemer sr : mr.redeemers()) {
          w.writeArrayHeader(2); // (PlutusPurpose AsItem, ScriptHash)
          w.writeArrayHeader(2).writeUInt(0); // PlutusPurpose [0=Spending, TxIn]
          w.writeArrayHeader(2).writeBytes(sr.input().txId()).writeUInt(sr.input().index()); // TxIn
          w.writeBytes(sr.scriptHash());
        }
        endColl(w, indef);
      }
      case ConwayApplyTxErr.ExtraneousRedeemers er -> {
        w.writeArrayHeader(2).writeUInt(1); // ConwayUtxowFailure
        w.writeArrayHeader(2).writeUInt(15); // ExtraRedeemers [15, NonEmpty PlutusPurpose AsIx]
        boolean indef = beginColl(w, er.pointers().size());
        for (ConwayApplyTxErr.RedeemerPointer p : er.pointers()) {
          w.writeArrayHeader(2).writeUInt(p.purpose()).writeUInt(p.index()); // [tag, index]
        }
        endColl(w, indef);
      }
      case ConwayApplyTxErr.ScriptIntegrityHashMismatch sih -> {
        w.writeArrayHeader(2).writeUInt(1); // ConwayUtxowFailure
        w.writeArrayHeader(3).writeUInt(13); // PPViewHashesDontMatch [13, providedMaybe, computed]
        writeStrictMaybeBytes(w, sih.provided());
        writeStrictMaybeBytes(w, sih.computed());
      }
      case ConwayApplyTxErr.MissingRequiredDatums mrd ->
          encodeUtxowTwoSets(w, 11, mrd.missing(), mrd.received());
      case ConwayApplyTxErr.NotAllowedSupplementalDatums nsd ->
          encodeUtxowTwoSets(w, 12, nsd.notAllowed(), nsd.allowed());
      case ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered vrf -> {
        beginPoolFailure(w);
        writePoolFailure(w, vrf, false);
      }
      case ConwayApplyTxErr.BlsKeyInvalidProofOfPossession pop ->
          throw new IllegalArgumentException(
              "BlsKeyInvalidProofOfPossession exists only in rc-2026w41's DijkstraPoolPredFailure"
                  + " and has no Conway POOL encoding: see encodePoolFailure");
      case ConwayApplyTxErr.MissingScripts ms -> encodeUtxowHashSet(w, 3, ms.scriptHashes());
      case ConwayApplyTxErr.FailingNativeScripts fns ->
          encodeUtxowHashSet(w, 4, fns.scriptHashes());
      case ConwayApplyTxErr.ExtraneousScripts es -> encodeUtxowHashSet(w, 9, es.scriptHashes());
      case ConwayApplyTxErr.MalformedScripts mws -> encodeUtxowHashSet(w, 16, mws.scriptHashes());
      // NDC-2: UTXOW Sum 17, MalformedReferenceScripts (NonEmptySet ScriptHash)
      case ConwayApplyTxErr.MalformedReferenceScripts mrs ->
          encodeUtxowHashSet(w, 17, mrs.scriptHashes());
      case ConwayApplyTxErr.MissingMetadataHash mmh ->
          encodeUtxowSingleHash(w, 5, mmh.auxDataHash());
      case ConwayApplyTxErr.MissingMetadata mm -> encodeUtxowSingleHash(w, 6, mm.auxDataHash());
      case ConwayApplyTxErr.MissingSignatories sig -> encodeUtxowHashSet(w, 2, sig.keyHashes());
      case ConwayApplyTxErr.NoCollateralInputs ignored -> {
        beginConwayUtxoFailure(w);
        w.writeArrayHeader(1).writeUInt(19); // NoCollateralInputs (UTXO Sum 19, no args)
      }
      case ConwayApplyTxErr.InvalidWitnesses iw -> encodeUtxowList(w, 1, iw.vkeys());
      case ConwayApplyTxErr.ConflictingMetadataHash cmh -> {
        // UTXOW Sum 7 !> ToGroup mm (no swap) → [7, supplied(provided), expected(computed)].
        w.writeArrayHeader(2).writeUInt(1); // ConwayLedgerPredFailure.ConwayUtxowFailure
        w.writeArrayHeader(3).writeUInt(7).writeBytes(cmh.provided()).writeBytes(cmh.computed());
      }
      case ConwayApplyTxErr.InsufficientCollateral ic -> {
        beginConwayUtxoFailure(w);
        // [12, DeltaCoin balanceComputed (signed), Coin required] (To a !> To b).
        w.writeArrayHeader(3).writeUInt(12).writeInt(ic.balanceComputed()).writeUInt(ic.required());
      }
      case ConwayApplyTxErr.IncorrectTotalCollateral itc -> {
        beginConwayUtxoFailure(w);
        // [20, DeltaCoin collateralProvided (signed), Coin declared] (To c1 !> To c2).
        w.writeArrayHeader(3)
            .writeUInt(20)
            .writeInt(itc.collateralProvided())
            .writeUInt(itc.declared());
      }
      case ConwayApplyTxErr.OutsideForecast ofc -> {
        beginConwayUtxoFailure(w);
        w.writeArrayHeader(2).writeUInt(17).writeUInt(ofc.slot()); // [17, SlotNo]
      }
      case ConwayApplyTxErr.ValueNotConserved v -> {
        beginConwayUtxoFailure(w);
        // ValueNotConservedUTxO Sum 6 !> ToGroup mm → [6, consumed, produced] (Mismatch inline).
        w.writeArrayHeader(3).writeUInt(6);
        writeMaryValue(w, v.consumedCoin(), v.consumed());
        writeMaryValue(w, v.producedCoin(), v.produced());
      }
      case ConwayApplyTxErr.NonAdaCollateral nac -> {
        beginConwayUtxoFailure(w);
        w.writeArrayHeader(2).writeUInt(15); // CollateralContainsNonADA [15, Value]
        writeMaryValue(w, nac.coin(), nac.assets());
      }
      case ConwayApplyTxErr.ExecutionUnitsTooLarge e -> {
        beginConwayUtxoFailure(w);
        // ExUnitsTooBigUTxO Sum 14 !> ToGroup (swapMismatch mm) → [14, max, provided] (swapped).
        w.writeArrayHeader(3).writeUInt(14);
        writeExUnits(w, e.maxMem(), e.maxSteps()); // expected = max (first)
        writeExUnits(w, e.providedMem(), e.providedSteps()); // supplied = provided (second)
      }
      case ConwayApplyTxErr.ConflictingCommitteeUpdate ccu -> {
        // ConwayGovFailure(3) → ConflictingCommitteeUpdate (GOV Sum 6) [6, Set Credential].
        w.writeArrayHeader(2).writeUInt(3);
        w.writeArrayHeader(2).writeUInt(6);
        w.writeTag(SET_TAG);
        boolean indef = beginColl(w, ccu.members().size());
        for (ConwayApplyTxErr.Cred c : ccu.members()) {
          w.writeArrayHeader(2).writeUInt(c.kind()).writeBytes(c.hash()); // [kind, hash]
        }
        endColl(w, indef);
      }
      // NDC-4 committee. ConwayGovFailure(3) → UnelectedCommitteeVoters (GOV Sum 18)
      // [18, NonEmpty (Credential HotCommitteeRole)]. A NonEmpty is a plain list (EncCBOR NonEmpty
      // = encCBOR . toList), not the tag-258 set ConflictingCommitteeUpdate writes; the elements
      // are the Set's ascending order (data Credential = ScriptHashObj | KeyHashObj, derived Ord):
      // script (wire kind 1) before key (kind 0), then the hash bytes. The Dijkstra encoder falls
      // through to this arm: DijkstraGovPredFailure Sum 18 has the identical shape.
      case ConwayApplyTxErr.UnelectedCommitteeVoters ucv -> {
        w.writeArrayHeader(2).writeUInt(3);
        w.writeArrayHeader(2).writeUInt(18);
        List<ConwayApplyTxErr.Cred> ordered = new ArrayList<>(ucv.hotCredentials());
        ordered.sort(
            Comparator.comparingInt((ConwayApplyTxErr.Cred c) -> c.kind() == 1 ? 0 : 1)
                .thenComparing(ConwayApplyTxErr.Cred::hash, Arrays::compareUnsigned));
        boolean indef = beginColl(w, ordered.size());
        for (ConwayApplyTxErr.Cred c : ordered) {
          w.writeArrayHeader(2).writeUInt(c.kind()).writeBytes(c.hash()); // [kind, hash]
        }
        endColl(w, indef);
      }
      case ConwayApplyTxErr.StakeKeyAlreadyRegistered sar -> {
        beginDelegFailure(w);
        w.writeArrayHeader(2).writeUInt(2); // [2, Credential]
        w.writeArrayHeader(2).writeUInt(sar.cred().kind()).writeBytes(sar.cred().hash());
      }
      case ConwayApplyTxErr.StakeKeyNotRegistered snr -> {
        beginDelegFailure(w);
        w.writeArrayHeader(2).writeUInt(3); // [3, Credential]
        w.writeArrayHeader(2).writeUInt(snr.cred().kind()).writeBytes(snr.cred().hash());
      }
      case ConwayApplyTxErr.DelegateeDRepNotRegistered ddr -> {
        beginDelegFailure(w);
        w.writeArrayHeader(2).writeUInt(5); // [5, Credential DRep]
        w.writeArrayHeader(2).writeUInt(ddr.drep().kind()).writeBytes(ddr.drep().hash());
      }
      case ConwayApplyTxErr.WrongNetworkPool wnp -> {
        beginPoolFailure(w);
        writePoolFailure(w, wnp, false);
      }
      case ConwayApplyTxErr.ProposalCantFollow pcf -> {
        w.writeArrayHeader(2).writeUInt(3); // ConwayGovFailure
        // [10, StrictMaybe GovActionId, proposedVer, currentVer] (ToGroup Mismatch ProtVer
        // inlined).
        w.writeArrayHeader(4).writeUInt(10);
        if (pcf.prevAction() != null) {
          w.writeArrayHeader(1)
              .writeArrayHeader(2)
              .writeBytes(pcf.prevAction().txId())
              .writeUInt(pcf.prevAction().index());
        } else {
          w.writeArrayHeader(0);
        }
        w.writeArrayHeader(2).writeUInt(pcf.proposedMajor()).writeUInt(pcf.proposedMinor());
        w.writeArrayHeader(2).writeUInt(pcf.currentMajor()).writeUInt(pcf.currentMinor());
      }
      case ConwayApplyTxErr.InvalidGuardrailsScriptHash ig -> {
        w.writeArrayHeader(2).writeUInt(3); // ConwayGovFailure
        // [11, StrictMaybe ScriptHash provided, StrictMaybe ScriptHash expected].
        w.writeArrayHeader(3).writeUInt(11);
        writeStrictMaybeBytes(w, ig.provided());
        writeStrictMaybeBytes(w, ig.expected());
      }
      case ConwayApplyTxErr.InvalidPrevGovActionId ip -> {
        w.writeArrayHeader(2).writeUInt(3); // ConwayGovFailure
        w.writeArrayHeader(2).writeUInt(8); // InvalidPrevGovActionId [8, ProposalProcedure]
        w.writeArrayHeader(4); // ProposalProcedure [deposit, returnAddr, govAction, anchor]
        w.writeUInt(0); // deposit (dropped on decode)
        w.writeBytes(new byte[29]); // returnAddr — minimal RewardAccount (dropped on decode)
        w.writeArrayHeader(1).writeUInt(ip.govActionType()); // govAction [tag] (body dropped)
        w.writeArrayHeader(2).writeText(ip.anchorUrl()).writeBytes(ip.anchorHash()); // anchor
      }
      case ConwayApplyTxErr.ZeroTreasuryWithdrawals() ->
          // ConwayGovFailure(3) → ZeroTreasuryWithdrawals (GOV Sum 15); GovAction arg dropped.
          w.writeArrayHeader(2).writeUInt(3).writeArrayHeader(1).writeUInt(15);
      // NDC-3/4 (GOV): ConwayGovFailure(3) → TreasuryWithdrawalReturnAccountsDoNotExist (GOV
      // Sum 17) [17, NonEmpty AccountAddress]; a NonEmpty is a plain list, as GovActionsDoNotExist.
      case ConwayApplyTxErr.TreasuryWithdrawalReturnAccountsDoNotExist twr -> {
        w.writeArrayHeader(2).writeUInt(3);
        w.writeArrayHeader(2).writeUInt(17);
        boolean indef = beginColl(w, twr.rewardAccounts().size());
        for (byte[] account : twr.rewardAccounts()) {
          w.writeBytes(account);
        }
        endColl(w, indef);
      }
      case ConwayApplyTxErr.DisallowedProposalDuringBootstrap() ->
          // ConwayGovFailure(3) → DisallowedProposalDuringBootstrap (GOV Sum 12); arg dropped.
          w.writeArrayHeader(2).writeUInt(3).writeArrayHeader(1).writeUInt(12);
      case ConwayApplyTxErr.ProposalNetworkMismatch pnm -> {
        w.writeArrayHeader(2).writeUInt(3); // ConwayGovFailure
        // ProposalProcedureNetworkIdMismatch (GOV Sum 2) [2, rewardAccount, expectedNet].
        w.writeArrayHeader(3)
            .writeUInt(2)
            .writeBytes(pnm.rewardAccount())
            .writeUInt(pnm.expectedNetwork());
      }
      case ConwayApplyTxErr.TreasuryWithdrawalNetworkMismatch twm -> {
        w.writeArrayHeader(2).writeUInt(3); // ConwayGovFailure
        // TreasuryWithdrawalsNetworkIdMismatch (GOV Sum 3) [3, NonEmptySet account, expectedNet].
        w.writeArrayHeader(3).writeUInt(3);
        w.writeTag(SET_TAG);
        boolean indef = beginColl(w, twm.rewardAccounts().size());
        for (byte[] acct : twm.rewardAccounts()) {
          w.writeBytes(acct);
        }
        endColl(w, indef);
        w.writeUInt(twm.expectedNetwork());
      }
      // NDC-5 -----------------------------------------------------------------------------
      case ConwayApplyTxErr.ProposalReturnAccountDoesNotExist prd -> {
        w.writeArrayHeader(2).writeUInt(3); // ConwayGovFailure
        // ProposalReturnAccountDoesNotExist (GOV Sum 16) !> To AccountAddress → [16, account].
        w.writeArrayHeader(2).writeUInt(16).writeBytes(prd.rewardAccount());
      }
      // END NDC-5 -------------------------------------------------------------------------
      case ConwayApplyTxErr.StakeKeyNonZeroBalance snb -> {
        beginDelegFailure(w);
        w.writeArrayHeader(2).writeUInt(4).writeUInt(snb.balance()); // [4, Coin]
      }
      case ConwayApplyTxErr.DelegateeStakePoolNotRegistered dsp -> {
        beginDelegFailure(w);
        w.writeArrayHeader(2).writeUInt(6).writeBytes(dsp.poolKeyHash()); // [6, KeyHash]
      }
      case ConwayApplyTxErr.DelegDepositMismatch ddm -> {
        // DepositIncorrectDELEG (constructor tag 7) carries a nested Mismatch [provided,
        // expected] (Mismatch Word64, Conway/Rules/Deleg.hs:143-157).
        beginDelegFailure(w);
        w.writeArrayHeader(2).writeUInt(7);
        writeMismatch(w, ddm.provided(), ddm.expected());
      }
      case ConwayApplyTxErr.PoolNotRegistered pnr -> {
        beginPoolFailure(w);
        writePoolFailure(w, pnr, false);
      }
      case ConwayApplyTxErr.StakePoolCostTooLow sct -> {
        beginPoolFailure(w);
        writePoolFailure(w, sct, false);
      }
      case ConwayApplyTxErr.StakePoolRetirementWrongEpoch re -> {
        beginPoolFailure(w);
        writePoolFailure(w, re, false);
      }
      case ConwayApplyTxErr.PoolMetadataHashTooBig mh -> {
        beginPoolFailure(w);
        writePoolFailure(w, mh, false);
      }
      case ConwayApplyTxErr.DRepAlreadyRegistered dar -> writeGovCertCred(w, 0, dar.drep());
      case ConwayApplyTxErr.DRepNotRegistered dnr -> writeGovCertCred(w, 1, dnr.drep());
      case ConwayApplyTxErr.UnknownCommitteeMember ucm -> writeGovCertCred(w, 5, ucm.member());
      case ConwayApplyTxErr.CommitteeHasPreviouslyResigned chr ->
          writeGovCertCred(w, 3, chr.member());
      case ConwayApplyTxErr.DRepIncorrectDeposit did -> {
        // CERTS(2)→CertFailure(1)→GovCertFailure(3)→ConwayDRepIncorrectDeposit(2) !> ToGroup mm.
        w.writeArrayHeader(2).writeUInt(2);
        w.writeArrayHeader(2).writeUInt(1);
        w.writeArrayHeader(2).writeUInt(3);
        w.writeArrayHeader(3).writeUInt(2).writeUInt(did.provided()).writeUInt(did.expected());
      }
      case ConwayApplyTxErr.WithdrawalsMissingAccounts wm -> {
        // ConwayLedgerPredFailure.ConwayWithdrawalsMissingAccounts (LEDGER Sum 8) !> To w, where
        // w :: Withdrawals = newtype over Map AccountAddress Coin deriving newtype EncCBOR — i.e. a
        // plain CBOR map {29-byte account => coin}. Keys sorted for canonical map ordering.
        w.writeArrayHeader(2).writeUInt(8);
        List<ConwayApplyTxErr.WithdrawalsMissingAccounts.Entry> entries =
            wm.withdrawals().stream()
                .sorted((a, b) -> Arrays.compareUnsigned(a.rewardAccount(), b.rewardAccount()))
                .toList();
        w.writeMapHeader(entries.size());
        for (ConwayApplyTxErr.WithdrawalsMissingAccounts.Entry e : entries) {
          w.writeBytes(e.rewardAccount()).writeUInt(e.declared());
        }
      }
      case ConwayApplyTxErr.IncompleteWithdrawals iw -> {
        // ConwayLedgerPredFailure.ConwayIncompleteWithdrawals (LEDGER Sum 9) !> To w, where
        // w :: Map AccountAddress (Mismatch RelEQ Coin). Mismatch encoded as a VALUE (To, not
        // ToGroup) is `Rec Mismatch !> To supplied !> To expected` => the 2-element array
        // [supplied, expected]. Keys sorted for canonical map ordering.
        w.writeArrayHeader(2).writeUInt(9);
        List<ConwayApplyTxErr.IncompleteWithdrawals.Mismatch> entries =
            iw.withdrawals().stream()
                .sorted((a, b) -> Arrays.compareUnsigned(a.rewardAccount(), b.rewardAccount()))
                .toList();
        w.writeMapHeader(entries.size());
        for (ConwayApplyTxErr.IncompleteWithdrawals.Mismatch m : entries) {
          w.writeBytes(m.rewardAccount());
          w.writeArrayHeader(2).writeUInt(m.supplied()).writeUInt(m.expected());
        }
      }
      case ConwayApplyTxErr.ExceededBalancesInWithdrawals ew -> {
        // The Dijkstra w36 shape, NOT a Conway LEDGER tag: DijkstraLedgerPredFailure
        // .DijkstraEntitiesFailure (Sum 2, Rules/Ledger.hs:251) wrapping
        // EntitiesPredFailure.ExceededBalancesInWithdrawals (Sum 3, Rules/Entities.hs:161/:182),
        // whose argument is a Map AccountAddress (Mismatch RelLTEQ Coin) — the same
        // [supplied, expected] 2-element array the exact-drain failure uses. Keys sorted for
        // canonical map ordering.
        //
        // The ENCLOSING era envelope is still the Conway one bean emits for every failure; making
        // the whole Dijkstra-era reject encoding faithful is a separate, pre-existing fidelity gap
        // (the withdrawal failures are simply the first place it becomes visible). What matters
        // here is that the failure encodes at all, and that it does NOT masquerade as
        // ConwayIncompleteWithdrawals (LEDGER Sum 9), which would tell a client the account must be
        // drained exactly when the network says the opposite.
        w.writeArrayHeader(2).writeUInt(2);
        w.writeArrayHeader(2).writeUInt(3);
        List<ConwayApplyTxErr.IncompleteWithdrawals.Mismatch> exceeded =
            ew.withdrawals().stream()
                .sorted((a, b) -> Arrays.compareUnsigned(a.rewardAccount(), b.rewardAccount()))
                .toList();
        w.writeMapHeader(exceeded.size());
        for (ConwayApplyTxErr.IncompleteWithdrawals.Mismatch m : exceeded) {
          w.writeBytes(m.rewardAccount());
          w.writeArrayHeader(2).writeUInt(m.supplied()).writeUInt(m.expected());
        }
      }
      case ConwayApplyTxErr.WithdrawalsNotDelegatedToDRep wd -> {
        // ConwayLedgerPredFailure.ConwayWdrlNotDelegatedToDRep(4) [4, NonEmpty KeyHash] (plain
        // list).
        w.writeArrayHeader(2).writeUInt(4);
        boolean indef = beginColl(w, wd.stakeKeyHashes().size());
        for (byte[] h : wd.stakeKeyHashes()) {
          w.writeBytes(h);
        }
        endColl(w, indef);
      }
      case ConwayApplyTxErr.GovernanceProposalDepositMismatch g -> {
        // ConwayLedgerPredFailure.ConwayGovFailure(3) →
        // ConwayGovPredFailure.ProposalDepositIncorrect
        // (GOV Sum 4) !> ToGroup mm (no swap) → [provided(supplied), required(expected)].
        w.writeArrayHeader(2).writeUInt(3);
        w.writeArrayHeader(3).writeUInt(4).writeUInt(g.provided()).writeUInt(g.required());
      }
      case ConwayApplyTxErr.GovActionsDoNotExist ga -> {
        // ConwayGovFailure(3) → GovActionsDoNotExist (GOV Sum 0) [0, NonEmpty GovActionId].
        w.writeArrayHeader(2).writeUInt(3);
        w.writeArrayHeader(2).writeUInt(0);
        boolean indef = beginColl(w, ga.govActions().size());
        for (Transaction.Input id : ga.govActions()) {
          w.writeArrayHeader(2)
              .writeBytes(id.txId())
              .writeUInt(id.index()); // GovActionId [txId, ix]
        }
        endColl(w, indef);
      }
      case ConwayApplyTxErr.VotersDoNotExist vdn -> {
        // ConwayGovFailure(3) → VotersDoNotExist (GOV Sum 14) [14, NonEmpty Voter].
        w.writeArrayHeader(2).writeUInt(3);
        w.writeArrayHeader(2).writeUInt(14);
        boolean indef = beginColl(w, vdn.voters().size());
        for (ConwayApplyTxErr.Voter v : vdn.voters()) {
          w.writeArrayHeader(2).writeUInt(v.tag()).writeBytes(v.hash()); // Voter [tag, hash]
        }
        endColl(w, indef);
      }
      case ConwayApplyTxErr.DisallowedVoters dv -> writeVotes(w, 5, dv.votes());
      case ConwayApplyTxErr.VotingOnExpiredActions ve -> writeVotes(w, 9, ve.votes());
      case ConwayApplyTxErr.RefScriptsSizeTooBig rs ->
          // ConwayTxRefScriptsSizeTooBig (LEDGER Sum 6) !> ToGroup mm (no swap) → [6, measured,
          // max].
          w.writeArrayHeader(3).writeUInt(6).writeUInt(rs.measured()).writeUInt(rs.max());
      case ConwayApplyTxErr.TreasuryValueMismatch tv ->
          // ConwayTreasuryValueMismatch (LEDGER Sum 5) !> ToGroup(swapMismatch) → [5, computed,
          // prov].
          w.writeArrayHeader(3).writeUInt(5).writeUInt(tv.computed()).writeUInt(tv.provided());
      case ConwayApplyTxErr.MempoolFailure mf ->
          // NDC-4 (committee) ConwayMempoolFailure Text (LEDGER Sum 7) !> To t → [7, text]
          // (a8202cd7f3 Rules/Ledger.hs:254).
          w.writeArrayHeader(2).writeUInt(7).writeText(mf.text());
      case ConwayApplyTxErr.ScriptsNotPaidUtxo snp -> {
        beginConwayUtxoFailure(w);
        // ScriptsNotPaidUTxO [13, UTxO]; UTxO = CBOR map {TxIn: TxOut}.
        w.writeArrayHeader(2).writeUInt(13);
        w.writeMapHeader(snp.entries().size());
        for (ConwayApplyTxErr.CollateralEntry e : snp.entries()) {
          w.writeArrayHeader(2).writeBytes(e.input().txId()).writeUInt(e.input().index()); // TxIn
          writeBabbageOutput(w, e.output()); // TxOut
        }
      }
      case ConwayApplyTxErr.TooManyCollateralInputs tmc -> {
        beginConwayUtxoFailure(w);
        // TooManyCollateralInputs (UTXO Sum 18, reversed Mismatch) → [18, maximum, counted].
        w.writeArrayHeader(3).writeUInt(18).writeUInt(tmc.maximum()).writeUInt(tmc.counted());
      }
      case ConwayApplyTxErr.BootstrapAddrAttrsTooBig boot -> {
        beginConwayUtxoFailure(w);
        // OutputBootAddrAttrsTooBig (UTXO Sum 10) [10, NonEmpty TxOut] (plain list).
        w.writeArrayHeader(2).writeUInt(10);
        boolean indef = beginColl(w, boot.outputs().size());
        for (ConwayApplyTxErr.OutputTooBig.Output out : boot.outputs()) {
          writeBabbageOutput(w, out);
        }
        endColl(w, indef);
      }
      case ConwayApplyTxErr.OutputTooBig o -> {
        beginConwayUtxoFailure(w);
        // OutputTooBigUTxO [11, NonEmpty (Int, Int, TxOut)]; each TxOut a Babbage map
        // {0:addr,1:val}.
        w.writeArrayHeader(2).writeUInt(11);
        boolean indef = beginColl(w, o.outputs().size());
        for (ConwayApplyTxErr.OutputTooBig.Output out : o.outputs()) {
          w.writeArrayHeader(3).writeUInt(0).writeUInt(0); // (Int, Int) — size/limit (unused)
          writeBabbageOutput(w, out);
        }
        endColl(w, indef);
      }
      case ConwayApplyTxErr.BabbageOutputTooSmall b -> {
        beginConwayUtxoFailure(w);
        // BabbageOutputTooSmallUTxO [21, NonEmpty (TxOut, Coin)].
        w.writeArrayHeader(2).writeUInt(21);
        boolean indef = beginColl(w, b.entries().size());
        for (ConwayApplyTxErr.BabbageOutputTooSmall.Entry e : b.entries()) {
          w.writeArrayHeader(2); // (TxOut, Coin)
          writeBabbageOutput(w, e.output());
          w.writeUInt(e.minimumRequired());
        }
        endColl(w, indef);
      }
      case ConwayApplyTxErr.BabbageNonDisjointRefInputs nd -> {
        beginConwayUtxoFailure(w);
        // BabbageNonDisjointRefInputs [22, NonEmpty TxIn] (plain list, no set tag; insertion
        // order).
        w.writeArrayHeader(2).writeUInt(22);
        boolean indef = beginColl(w, nd.inputs().size());
        for (Transaction.Input in : nd.inputs()) {
          w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index()); // TxIn = [txId, index]
        }
        endColl(w, indef);
      }
      case ConwayApplyTxErr.WrongNetwork wn -> {
        beginConwayUtxoFailure(w);
        // WrongNetwork [7, Network, NonEmptySet Addr]; Addr set is tag-258 + array of raw
        // addresses.
        w.writeArrayHeader(3).writeUInt(7).writeUInt(wn.network());
        w.writeTag(SET_TAG);
        boolean indef = beginColl(w, wn.addresses().size());
        for (byte[] a : wn.addresses()) {
          w.writeBytes(a);
        }
        endColl(w, indef);
      }
      // NDC-5 -----------------------------------------------------------------------------
      case ConwayApplyTxErr.WrongNetworkWithdrawal wnw -> {
        beginConwayUtxoFailure(w);
        // WrongNetworkWithdrawal (UTXO Sum 8) !> To net !> To (NonEmptySet AccountAddress).
        w.writeArrayHeader(3).writeUInt(8).writeUInt(wnw.network());
        w.writeTag(SET_TAG);
        boolean indef = beginColl(w, wnw.rewardAccounts().size());
        for (byte[] account : wnw.rewardAccounts()) {
          w.writeBytes(account);
        }
        endColl(w, indef);
      }
      case ConwayApplyTxErr.WrongNetworkInTxBody wnb -> {
        beginConwayUtxoFailure(w);
        // WrongNetworkInTxBody (UTXO Sum 16) !> ToGroup (swapMismatch mm) → [16, expected,
        // supplied].
        w.writeArrayHeader(3).writeUInt(16).writeUInt(wnb.expected()).writeUInt(wnb.supplied());
      }
      // END NDC-5 -------------------------------------------------------------------------
      case ConwayApplyTxErr.OutsideValidityInterval ovi -> {
        beginConwayUtxoFailure(w);
        // OutsideValidityIntervalUTxO [2, ValidityInterval, currentSlot]; ValidityInterval =
        // encodeListLen 2 of StrictMaybe SlotNo (each []/[slot]).
        w.writeArrayHeader(3).writeUInt(2);
        w.writeArrayHeader(2);
        writeStrictMaybeSlot(w, ovi.invalidBefore());
        writeStrictMaybeSlot(w, ovi.invalidHereafter());
        w.writeUInt(ovi.currentSlot());
      }
    }
  }

  /**
   * A MaryValue: just the {@code coin} (CBOR uint) when ada-only, else {@code [coin, {policy:
   * {asset: qty}}]}. Policy/asset keys are emitted in canonical unsigned-byte order.
   */
  private static void writeMaryValue(CborWriter w, long coin, MultiAsset assets) {
    if (assets.isEmpty()) {
      w.writeUInt(coin);
      return;
    }
    NavigableMap<byte[], NavigableMap<byte[], BigInteger>> grouped =
        assets.grouped(Arrays::compareUnsigned);
    w.writeArrayHeader(2).writeUInt(coin);
    w.writeMapHeader(grouped.size());
    for (Map.Entry<byte[], NavigableMap<byte[], BigInteger>> pe : grouped.entrySet()) {
      w.writeBytes(pe.getKey());
      w.writeMapHeader(pe.getValue().size());
      for (Map.Entry<byte[], BigInteger> ae : pe.getValue().entrySet()) {
        w.writeBytes(ae.getKey()).writeInteger(ae.getValue());
      }
    }
  }

  /** An ExUnits pair {@code [memory, steps]} (the {@code Rec ExUnits} 2-array encoding). */
  private static void writeExUnits(CborWriter w, long memory, long steps) {
    w.writeArrayHeader(2).writeUInt(memory).writeUInt(steps);
  }

  /** Read an ExUnits {@code [memory, steps]} → {@code long[]{memory, steps}}. */
  private static long[] readExUnits(CborReader r) {
    r.readArrayHeader(); // [memory, steps]
    return new long[] {r.readUInt(), r.readUInt()};
  }

  /** Write a Babbage-style TxOut map keeping just {@code {0: address, 1: value}}. */
  private static void writeBabbageOutput(CborWriter w, ConwayApplyTxErr.OutputTooBig.Output out) {
    w.writeMapHeader(2);
    w.writeUInt(0).writeBytes(out.address()); // 0: address
    w.writeUInt(1); // 1: value
    writeMaryValue(w, out.coin(), out.assets());
  }

  /**
   * Read a Babbage-style TxOut map, keeping the address (key 0) + value (key 1) — the fields the
   * Ogmios {@code TransactionOutput} needs; datum/script (keys 2/3) are skipped.
   */
  private static ConwayApplyTxErr.OutputTooBig.Output readBabbageOutput(CborReader r) {
    byte[][] address = {new byte[0]};
    long[] coin = {0};
    MultiAsset[] assets = {MultiAsset.EMPTY};
    readMapEntries(
        r,
        () -> {
          long key = r.readUInt();
          if (key == 0) {
            address[0] = CborSegments.bytes(r.readByteString());
          } else if (key == 1) {
            MaryVal v = readMaryValue(r);
            coin[0] = v.coin();
            assets[0] = v.assets();
          } else {
            r.skipValue(); // datum / script reference
          }
        });
    return new ConwayApplyTxErr.OutputTooBig.Output(address[0], coin[0], assets[0]);
  }

  /** A decoded MaryValue (coin + asset bundle), the read counterpart of {@link #writeMaryValue}. */
  private record MaryVal(long coin, MultiAsset assets) {}

  /** Read a MaryValue: a bare uint (ada-only) or {@code [coin, {policy:{asset:qty}}]}. */
  private static MaryVal readMaryValue(CborReader r) {
    if (r.peekMajorType() != 4) {
      return new MaryVal(r.readUInt(), MultiAsset.EMPTY);
    }
    r.readArrayHeader(); // [coin, multiasset]
    long coin = r.readUInt();
    Map<AssetId, BigInteger> q = new LinkedHashMap<>();
    readMapEntries(
        r,
        () -> {
          byte[] policy = CborSegments.bytes(r.readByteString());
          readMapEntries(
              r,
              () -> {
                byte[] name = CborSegments.bytes(r.readByteString());
                q.put(new AssetId(policy, name), readAssetQuantity(r));
              });
        });
    return new MaryVal(coin, new MultiAsset(q));
  }

  private static BigInteger readAssetQuantity(CborReader r) {
    if (r.peekMajorType() == 6) {
      long tag = r.readTag();
      byte[] mag = CborSegments.bytes(r.readByteString());
      BigInteger u = new BigInteger(1, mag);
      if (tag == 2) {
        return u;
      }
      if (tag == 3) {
        return BigInteger.valueOf(-1).subtract(u);
      }
      throw new IllegalArgumentException("unexpected integer bignum tag: " + tag);
    }
    return r.readBigInteger();
  }

  /** A {@code StrictMaybe SlotNo}: {@code []} (SNothing) or {@code [slot]} (SJust). */
  private static void writeStrictMaybeSlot(CborWriter w, OptionalLong slot) {
    if (slot.isPresent()) {
      w.writeArrayHeader(1).writeUInt(slot.getAsLong());
    } else {
      w.writeArrayHeader(0);
    }
  }

  /** Write a {@code StrictMaybe} byte string: {@code []} (null) or {@code [bytes]}. */
  private static void writeStrictMaybeBytes(CborWriter w, byte[] bytes) {
    if (bytes != null) {
      w.writeArrayHeader(1).writeBytes(bytes);
    } else {
      w.writeArrayHeader(0);
    }
  }

  /** Read a {@code StrictMaybe} byte string ({@code []} → null, {@code [bytes]} → the bytes). */
  private static byte[] readStrictMaybeBytes(CborReader r) {
    return r.readArrayHeader() == 0 ? null : CborSegments.bytes(r.readByteString());
  }

  /**
   * A UTXOW failure carrying a {@code NonEmpty} (plain CBOR list, <b>no</b> set tag, insertion
   * order) of byte strings: {@code ConwayUtxowFailure(1) → [utxowTag, [item, …]]}. Uses the same
   * length-threshold rule as the failure list itself.
   */
  private static void encodeUtxowList(CborWriter w, int utxowTag, List<byte[]> items) {
    w.writeArrayHeader(2).writeUInt(1); // ConwayLedgerPredFailure.ConwayUtxowFailure
    w.writeArrayHeader(2).writeUInt(utxowTag);
    boolean indef = beginColl(w, items.size());
    for (byte[] item : items) {
      w.writeBytes(item);
    }
    endColl(w, indef);
  }

  /**
   * A UTXOW failure carrying a {@code NonEmptySet} of hashes: {@code ConwayUtxowFailure(1) →
   * [utxowTag, 258([hash, …])]}. The set is emitted in Haskell {@code Ord} order
   * (unsigned-lexicographic), with the same length-threshold rule as {@link #encode}'s TxIn set.
   */
  private static void encodeUtxowHashSet(CborWriter w, int utxowTag, List<byte[]> hashes) {
    w.writeArrayHeader(2).writeUInt(1); // ConwayLedgerPredFailure.ConwayUtxowFailure
    w.writeArrayHeader(2).writeUInt(utxowTag); // the specific ConwayUtxowPredFailure [tag, set]
    writeHashSetBody(w, hashes);
  }

  /**
   * A UTXOW failure carrying two {@code Set}s: {@code ConwayUtxowFailure(1) → [tag, setA, setB]}.
   */
  private static void encodeUtxowTwoSets(
      CborWriter w, int utxowTag, List<byte[]> a, List<byte[]> b) {
    w.writeArrayHeader(2).writeUInt(1); // ConwayLedgerPredFailure.ConwayUtxowFailure
    w.writeArrayHeader(3).writeUInt(utxowTag); // [tag, setA, setB]
    writeHashSetBody(w, a);
    writeHashSetBody(w, b);
  }

  /** Write a {@code Set} body: tag 258 + the hashes in Haskell {@code Ord} (unsigned-lex) order. */
  private static void writeHashSetBody(CborWriter w, List<byte[]> hashes) {
    w.writeTag(SET_TAG);
    List<byte[]> ordered = hashes.stream().sorted(Arrays::compareUnsigned).toList();
    boolean indef = beginColl(w, ordered.size());
    for (byte[] h : ordered) {
      w.writeBytes(h);
    }
    endColl(w, indef);
  }

  /** A UTXOW failure carrying a single hash: {@code ConwayUtxowFailure(1) → [utxowTag, hash]}. */
  private static void encodeUtxowSingleHash(CborWriter w, int utxowTag, byte[] hash) {
    w.writeArrayHeader(2).writeUInt(1); // ConwayLedgerPredFailure.ConwayUtxowFailure
    w.writeArrayHeader(2).writeUInt(utxowTag).writeBytes(hash);
  }

  /** Read a CBOR {@code NonEmptySet} of byte-string hashes ({@code 258([h, …])}). */
  private static List<byte[]> readHashSet(CborReader r) {
    r.readTag(); // 258 (set)
    return readPlainList(r);
  }

  /** Read a {@code StrictMaybe SlotNo}: {@code []} → empty, {@code [slot]} → the slot. */
  private static OptionalLong readStrictMaybeSlot(CborReader r) {
    long n = r.readArrayHeader();
    return n == 0 ? OptionalLong.empty() : OptionalLong.of(r.readUInt());
  }

  /**
   * Read a {@code NonEmpty Credential} (a plain list of {@code [kind, hash]}); kind 0=key,
   * 1=script.
   */
  private static List<ConwayApplyTxErr.Cred> readCredentialList(CborReader r) {
    long n = r.readArrayHeader();
    List<ConwayApplyTxErr.Cred> creds = new ArrayList<>();
    for (long i = 0; i < n; i++) {
      creds.add(readCredential(r));
    }
    return creds;
  }

  /** Read a {@code Set Credential} ({@code 258([ [kind, hash], … ])}); kind 0=key, 1=script. */
  private static List<ConwayApplyTxErr.Cred> readCredentialSet(CborReader r) {
    r.readTag(); // 258 (set)
    List<ConwayApplyTxErr.Cred> creds = new ArrayList<>();
    readArrayElements(r, () -> creds.add(readCredential(r)));
    return creds;
  }

  /**
   * Write a GOV {@code (Voter, GovActionId)} vote list under {@code [3, [govTag, NonEmpty …]]} —
   * the shape shared by {@code DisallowedVoters}(5) and {@code VotingOnExpiredGovAction}(9).
   */
  private static void writeVotes(CborWriter w, int govTag, List<ConwayApplyTxErr.VoterVote> votes) {
    w.writeArrayHeader(2).writeUInt(3); // ConwayGovFailure
    w.writeArrayHeader(2).writeUInt(govTag);
    boolean indef = beginColl(w, votes.size());
    for (ConwayApplyTxErr.VoterVote vote : votes) {
      w.writeArrayHeader(2); // (Voter, GovActionId) tuple
      w.writeArrayHeader(2).writeUInt(vote.voter().tag()).writeBytes(vote.voter().hash());
      w.writeArrayHeader(2).writeBytes(vote.proposal().txId()).writeUInt(vote.proposal().index());
    }
    endColl(w, indef);
  }

  /**
   * Read a {@code NonEmpty (Voter, GovActionId)} vote list (the inverse of {@link #writeVotes}).
   */
  private static List<ConwayApplyTxErr.VoterVote> readVotes(CborReader r) {
    List<ConwayApplyTxErr.VoterVote> votes = new ArrayList<>();
    readArrayElements(
        r,
        () -> {
          r.readArrayHeader(); // (Voter, GovActionId) tuple
          r.readArrayHeader(); // Voter [tag, hash]
          int tag = (int) r.readUInt();
          byte[] vh = CborSegments.bytes(r.readByteString());
          r.readArrayHeader(); // GovActionId [txId, index]
          byte[] txId = CborSegments.bytes(r.readByteString());
          long ix = r.readUInt();
          votes.add(
              new ConwayApplyTxErr.VoterVote(
                  new ConwayApplyTxErr.Voter(tag, vh), new Transaction.Input(txId, ix)));
        });
    return votes;
  }

  /**
   * Decode a {@code ConwayDelegPredFailure} {@code [delegTag, …]} (the DELEG sub-rule, reached via
   * CERTS→CertFailure→DelegFailure). Tags from cardano-ledger Conway {@code Rules/Deleg.hs}.
   */
  private static Optional<ConwayApplyTxErr> decodeDelegFailure(
      CborReader r, long delegTag, long delegLen) {
    if (delegTag == 7) {
      // DepositIncorrectDELEG [7, [provided, expected]] (nested Mismatch). The historical flat
      // [7, provided, expected] encoding stays readable.
      if (delegLen == 2) {
        long[] mm = readMismatch(r);
        return Optional.of(new ConwayApplyTxErr.DelegDepositMismatch(mm[0], mm[1]));
      }
      if (delegLen == 3) { // legacy flat form (ToGroup)
        long provided = r.readUInt();
        long expected = r.readUInt();
        return Optional.of(new ConwayApplyTxErr.DelegDepositMismatch(provided, expected));
      }
      return Optional.empty();
    }
    if (delegLen != 2) {
      return Optional.empty();
    }
    return switch ((int) delegTag) {
      case 2 -> Optional.of(new ConwayApplyTxErr.StakeKeyAlreadyRegistered(readCredential(r)));
      case 3 -> Optional.of(new ConwayApplyTxErr.StakeKeyNotRegistered(readCredential(r)));
      case 4 -> Optional.of(new ConwayApplyTxErr.StakeKeyNonZeroBalance(r.readUInt())); // Coin
      case 5 -> Optional.of(new ConwayApplyTxErr.DelegateeDRepNotRegistered(readCredential(r)));
      case 6 -> // DelegateeStakePoolNotRegisteredDELEG (KeyHash StakePool)
          Optional.of(
              new ConwayApplyTxErr.DelegateeStakePoolNotRegistered(
                  CborSegments.bytes(r.readByteString())));
      default -> Optional.empty();
    };
  }

  /** Read a single {@code Credential} {@code [kind, hash]} (kind 0=KeyHashObj, 1=ScriptHashObj). */
  private static ConwayApplyTxErr.Cred readCredential(CborReader r) {
    r.readArrayHeader(); // [kind, hash]
    int kind = (int) r.readUInt();
    byte[] hash = CborSegments.bytes(r.readByteString());
    return new ConwayApplyTxErr.Cred(kind, hash);
  }

  /** Write the {@code ConwayCertsFailure(2) → CertFailure(1) → DelegFailure(1)} envelope prefix. */
  private static void beginDelegFailure(CborWriter w) {
    w.writeArrayHeader(2).writeUInt(2); // ConwayCertsFailure
    w.writeArrayHeader(2).writeUInt(1); // CertFailure
    w.writeArrayHeader(2).writeUInt(1); // DelegFailure
  }

  /**
   * LF4 (rc-2026w41 step 7b): one POOL predicate failure on its own, in the shape {@code
   * generation}'s Dijkstra POOL rule encodes it.
   *
   * <ul>
   *   <li><b>Before {@link LeiosPrototype#W41}</b> — {@code ShelleyPoolPredFailure}'s flat encoder,
   *       which the Dijkstra POOL rule of the w36 line used ({@code d93c6546}) and which the
   *       envelope of {@link #encode} carries for every era today: {@code [1, gtExpected,
   *       ltSupplied, ltExpected]}, {@code [3, supplied, expected]}, {@code [4, expected, supplied,
   *       pool]} (cardano-ledger {@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/
   *       Pool.hs:153-170}, the same lines at {@code d93c6546} and {@code 505fa722}).
   *   <li><b>{@link LeiosPrototype#W41}</b> — {@code DijkstraPoolPredFailure} (cardano-ledger
   *       {@code 505fa722}, {@code eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/
   *       Pool.hs:99-148}): each {@code Mismatch} nested as {@code [supplied, expected]}, so {@code
   *       [1, [declared, current], [declared, limit]]}, {@code [3, [declared, minimum]]}, {@code
   *       [4, [supplied, expected], pool]}; tags 0, 5 and 6 as before; and the new {@code [7, pool,
   *       [blsPubKey96, possessionProof48]]}.
   * </ul>
   *
   * Only the POOL failure is written, without the era envelope around it: bean's {@link #encode}
   * still wraps every failure in the Conway envelope, and the Dijkstra one is a separate step.
   *
   * @throws IllegalArgumentException when {@code failure} is not a POOL failure, or has no encoding
   *     in {@code generation}'s shape ({@code BlsKeyInvalidProofOfPossession} before W41)
   */
  public static byte[] encodePoolFailure(ConwayApplyTxErr failure, LeiosPrototype generation) {
    CborWriter w = new CborWriter();
    writePoolFailure(w, failure, generation.atLeast(LeiosPrototype.W42));
    return w.toByteArray();
  }

  /**
   * The inverse of {@link #encodePoolFailure}: read one POOL predicate failure in {@code
   * generation}'s shape, refusing a tag, a list length or a mismatch shape that shape does not
   * have. Empty when the bytes are not such a failure, or carry trailing bytes.
   */
  public static Optional<ConwayApplyTxErr> decodePoolFailure(
      byte[] bytes, LeiosPrototype generation) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(bytes));
      Optional<ConwayApplyTxErr> failure =
          readPoolFailure(r, generation.atLeast(LeiosPrototype.W42));
      return r.hasRemaining() ? Optional.empty() : failure;
    } catch (RuntimeException malformed) {
      return Optional.empty();
    }
  }

  /**
   * Write one POOL failure array: the Shelley flat shape, or, when {@code dijkstraW41}, the
   * rc-2026w41 {@code DijkstraPoolPredFailure} shape (see {@link #encodePoolFailure}).
   */
  private static void writePoolFailure(CborWriter w, ConwayApplyTxErr f, boolean dijkstraW41) {
    switch (f) {
      case ConwayApplyTxErr.PoolNotRegistered pnr ->
          w.writeArrayHeader(2).writeUInt(0).writeBytes(pnr.poolKeyHash()); // [0, KeyHash]
      case ConwayApplyTxErr.StakePoolRetirementWrongEpoch re -> {
        if (dijkstraW41) {
          // [1, Mismatch RelGT EpochNo, Mismatch RelLTEQ EpochNo], each [supplied, expected]
          // (Rules/Pool.hs:103-107, :316-326 at 505fa722): supplied is the declared epoch.
          w.writeArrayHeader(3).writeUInt(1);
          w.writeArrayHeader(2).writeUInt(re.declaredEpoch()).writeUInt(re.currentEpoch());
          w.writeArrayHeader(2).writeUInt(re.declaredEpoch()).writeUInt(re.firstInvalidEpoch());
        } else {
          // [1, gtExpected=current, ltSupplied=declared, ltExpected=firstInvalid].
          w.writeArrayHeader(4)
              .writeUInt(1)
              .writeUInt(re.currentEpoch())
              .writeUInt(re.declaredEpoch())
              .writeUInt(re.firstInvalidEpoch());
        }
      }
      case ConwayApplyTxErr.StakePoolCostTooLow sct -> {
        if (dijkstraW41) {
          // [3, Mismatch RelGTEQ Coin] = [3, [supplied, expected]] (Rules/Pool.hs:108-109).
          w.writeArrayHeader(2).writeUInt(3);
          w.writeArrayHeader(2).writeUInt(sct.declared()).writeUInt(sct.minimum());
        } else {
          w.writeArrayHeader(3).writeUInt(3).writeUInt(sct.declared()).writeUInt(sct.minimum());
        }
      }
      case ConwayApplyTxErr.WrongNetworkPool wnp -> {
        if (dijkstraW41) {
          // [4, Mismatch RelEQ Network, pool] = [4, [supplied, expected], pool] (:110-111).
          w.writeArrayHeader(3).writeUInt(4);
          w.writeArrayHeader(2).writeUInt(wnp.suppliedNetId()).writeUInt(wnp.expectedNetId());
          w.writeBytes(wnp.poolKeyHash());
        } else {
          // [4, expectedNetId, suppliedNetId, poolKeyHash].
          w.writeArrayHeader(4)
              .writeUInt(4)
              .writeUInt(wnp.expectedNetId())
              .writeUInt(wnp.suppliedNetId())
              .writeBytes(wnp.poolKeyHash());
        }
      }
      case ConwayApplyTxErr.PoolMetadataHashTooBig mh ->
          w.writeArrayHeader(3)
              .writeUInt(5)
              .writeBytes(mh.poolKeyHash())
              .writeUInt(mh.computedSize());
      case ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered vrf ->
          w.writeArrayHeader(3)
              .writeUInt(6)
              .writeBytes(vrf.poolKeyHash())
              .writeBytes(vrf.vrfKeyHash());
      case ConwayApplyTxErr.BlsKeyInvalidProofOfPossession pop -> {
        if (!dijkstraW41) {
          throw new IllegalArgumentException(
              "BlsKeyInvalidProofOfPossession has no POOL encoding before rc-2026w41");
        }
        // [7, pool, BlsKey] with EncCBOR BlsKey = [vk, proof] (Rules/Pool.hs:116-117;
        // libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:517-521).
        w.writeArrayHeader(3).writeUInt(7).writeBytes(pop.poolKeyHash());
        w.writeArrayHeader(2).writeBytes(pop.blsPubKey()).writeBytes(pop.possessionProof());
      }
      default -> throw new IllegalArgumentException("not a POOL predicate failure: " + f);
    }
  }

  /**
   * Read one POOL failure array, the inverse of {@link #writePoolFailure}: the Shelley flat shape,
   * or, when {@code dijkstraW41}, the {@code DijkstraPoolPredFailure} shape, whose decoder fixes
   * the list length of each tag ({@code decodeRecordSum}, {@code Rules/Pool.hs:119-148} at {@code
   * 505fa722}). Empty for a tag or a length the shape does not have.
   */
  private static Optional<ConwayApplyTxErr> readPoolFailure(CborReader r, boolean dijkstraW41) {
    long poolLen = r.readArrayHeader();
    long poolTag = r.readUInt();
    if (poolTag == 0 && poolLen == 2) { // StakePoolNotRegisteredOnKeyPOOL [0, KeyHash]
      return Optional.of(
          new ConwayApplyTxErr.PoolNotRegistered(CborSegments.bytes(r.readByteString())));
    }
    if (poolTag == 5 && poolLen == 3) { // PoolMedataHashTooBig [5, poolKeyHash, size]
      byte[] poolKeyHash = CborSegments.bytes(r.readByteString());
      long size = r.readUInt();
      return Optional.of(new ConwayApplyTxErr.PoolMetadataHashTooBig(poolKeyHash, size));
    }
    if (poolTag == 6 && poolLen == 3) { // VRFKeyHashAlreadyRegistered [6, poolId, vrfKeyHash]
      byte[] poolKeyHash = CborSegments.bytes(r.readByteString());
      byte[] vrfKeyHash = CborSegments.bytes(r.readByteString());
      return Optional.of(
          new ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered(poolKeyHash, vrfKeyHash));
    }
    return dijkstraW41
        ? readDijkstraPoolFailure(r, poolTag, poolLen)
        : readShelleyPool(r, poolTag, poolLen);
  }

  /** The tags whose Shelley flat shape differs from the Dijkstra one: 1, 3 and 4. */
  private static Optional<ConwayApplyTxErr> readShelleyPool(
      CborReader r, long poolTag, long poolLen) {
    if (poolTag == 3 && poolLen == 3) { // StakePoolCostTooLowPOOL [3, declared, minimum]
      long declared = r.readUInt();
      long minimum = r.readUInt();
      return Optional.of(new ConwayApplyTxErr.StakePoolCostTooLow(declared, minimum));
    }
    if (poolTag == 1 && poolLen == 4) { // StakePoolRetirementWrongEpochPOOL [1, cur, decl, inv]
      long currentEpoch = r.readUInt();
      long declaredEpoch = r.readUInt();
      long firstInvalidEpoch = r.readUInt();
      return Optional.of(
          new ConwayApplyTxErr.StakePoolRetirementWrongEpoch(
              currentEpoch, declaredEpoch, firstInvalidEpoch));
    }
    if (poolTag == 4 && poolLen == 4) { // WrongNetworkPOOL [4, expectedNet, suppliedNet, pool]
      long expectedNetId = r.readUInt();
      long suppliedNetId = r.readUInt();
      byte[] poolKeyHash = CborSegments.bytes(r.readByteString());
      return Optional.of(
          new ConwayApplyTxErr.WrongNetworkPool(expectedNetId, suppliedNetId, poolKeyHash));
    }
    return Optional.empty();
  }

  /**
   * Tags 1, 3, 4 and 7 of {@code DijkstraPoolPredFailure} (cardano-ledger {@code 505fa722}, {@code
   * Rules/Pool.hs:125-147}). A retirement failure whose two mismatches supply different epochs has
   * no {@link ConwayApplyTxErr.StakePoolRetirementWrongEpoch}, which carries one declared epoch, so
   * it reads as unmodelled (empty); the rule itself always supplies the same epoch twice ({@code
   * :316-326}).
   */
  private static Optional<ConwayApplyTxErr> readDijkstraPoolFailure(
      CborReader r, long poolTag, long poolLen) {
    if (poolTag == 1 && poolLen == 3) { // [1, [declared, current], [declared, limit]]
      long[] gt = readMismatch(r);
      long[] lt = readMismatch(r);
      return gt[0] != lt[0]
          ? Optional.empty()
          : Optional.of(new ConwayApplyTxErr.StakePoolRetirementWrongEpoch(gt[1], gt[0], lt[1]));
    }
    if (poolTag == 3 && poolLen == 2) { // [3, [declared, minimum]]
      long[] cost = readMismatch(r);
      return Optional.of(new ConwayApplyTxErr.StakePoolCostTooLow(cost[0], cost[1]));
    }
    if (poolTag == 4 && poolLen == 3) { // [4, [supplied, expected], pool]
      long[] network = readMismatch(r);
      byte[] poolKeyHash = CborSegments.bytes(r.readByteString());
      return Optional.of(
          new ConwayApplyTxErr.WrongNetworkPool(network[1], network[0], poolKeyHash));
    }
    if (poolTag == 7 && poolLen == 3) { // [7, pool, [blsPubKey, possessionProof]]
      byte[] poolKeyHash = CborSegments.bytes(r.readByteString());
      if (r.readArrayHeader() != 2) {
        return Optional.empty(); // decodeRecordNamed "BlsKey" (const 2)
      }
      byte[] blsPubKey = CborSegments.bytes(r.readByteString());
      byte[] possessionProof = CborSegments.bytes(r.readByteString());
      if (blsPubKey.length != PoolParameters.LEIOS_PUBKEY_SIZE
          || possessionProof.length != PoolParameters.LEIOS_POSSESSION_PROOF_SIZE) {
        return Optional.empty(); // decodeFixedSized: 96 and 48 bytes exactly
      }
      return Optional.of(
          new ConwayApplyTxErr.BlsKeyInvalidProofOfPossession(
              poolKeyHash, blsPubKey, possessionProof));
    }
    return Optional.empty();
  }

  /**
   * {@code DecCBOR (Mismatch r a)}: {@code RecD Mismatch <! From <! From}, {@code [supplied,
   * expected]}.
   */
  private static long[] readMismatch(CborReader r) {
    if (r.readArrayHeader() != 2) {
      throw new IllegalArgumentException("a Mismatch is [supplied, expected]");
    }
    return new long[] {r.readUInt(), r.readUInt()};
  }

  /**
   * {@code EncCBOR (Mismatch r a)}: {@code RecD Mismatch <! From <! From}, {@code [supplied,
   * expected]} — the inverse of {@link #readMismatch}.
   */
  private static void writeMismatch(CborWriter w, long supplied, long expected) {
    w.writeArrayHeader(2).writeUInt(supplied).writeUInt(expected);
  }

  /** Write the {@code ConwayCertsFailure(2) → CertFailure(1) → PoolFailure(2)} envelope prefix. */
  private static void beginPoolFailure(CborWriter w) {
    w.writeArrayHeader(2).writeUInt(2); // ConwayCertsFailure
    w.writeArrayHeader(2).writeUInt(1); // CertFailure
    w.writeArrayHeader(2).writeUInt(2); // PoolFailure
  }

  /**
   * Write a GOVCERT failure carrying a single credential: {@code ConwayCertsFailure(2) →
   * CertFailure(1) → GovCertFailure(3) → [govcertTag, [kind, hash]]}.
   */
  private static void writeGovCertCred(CborWriter w, int govcertTag, ConwayApplyTxErr.Cred c) {
    w.writeArrayHeader(2).writeUInt(2); // ConwayLedgerPredFailure.ConwayCertsFailure
    w.writeArrayHeader(2).writeUInt(1); // ConwayCertsPredFailure.CertFailure
    w.writeArrayHeader(2).writeUInt(3); // ConwayCertPredFailure.GovCertFailure
    w.writeArrayHeader(2).writeUInt(govcertTag); // ConwayGovCertPredFailure [tag, cred]
    w.writeArrayHeader(2).writeUInt(c.kind()).writeBytes(c.hash());
  }

  /** Read a plain CBOR list of byte strings ({@code NonEmpty}/list — no set tag). */
  private static List<byte[]> readPlainList(CborReader r) {
    List<byte[]> items = new ArrayList<>();
    readArrayElements(r, () -> items.add(CborSegments.bytes(r.readByteString())));
    return items;
  }

  /**
   * Read the elements of a CBOR array that is definite or indefinite. The encoder ({@link
   * #beginColl}) writes a collection with more than {@code LENGTH_THRESHOLD} (23) elements as an
   * indefinite-length array ({@code 0x9f ... 0xff}), for which {@code readArrayHeader} returns
   * {@code -1}: a {@code for} loop over that count reads zero elements and leaves the items
   * unconsumed, so the decode fails. Definite arrays read exactly as before.
   */
  private static void readArrayElements(CborReader r, Runnable element) {
    long n = r.readArrayHeader();
    if (n < 0) {
      while (!r.atBreak()) {
        element.run();
      }
      if (!r.tryReadBreak()) {
        throw new CborException("missing break after indefinite-length collection");
      }
    } else {
      for (long i = 0; i < n; i++) {
        element.run();
      }
    }
  }

  /**
   * As {@link #readArrayElements} for a CBOR map: definite or indefinite ({@code 0xbf ... 0xff}).
   * Definite maps read exactly as before.
   */
  private static void readMapEntries(CborReader r, Runnable entry) {
    long n = r.readMapHeader();
    if (n < 0) {
      while (!r.atBreak()) {
        entry.run();
      }
      if (!r.tryReadBreak()) {
        throw new CborException("missing break after indefinite-length map");
      }
    } else {
      for (long i = 0; i < n; i++) {
        entry.run();
      }
    }
  }

  /**
   * Open the Conway-native envelope shared by every {@code ConwayUtxoPredFailure}: {@code
   * ConwayLedgerPredFailure.ConwayUtxowFailure(1) → ConwayUtxowPredFailure.UtxoFailure(0)}. The
   * deployed Conway ledger uses Conway-native UTXOW/UTXO failures — <b>no</b> Babbage {@code
   * AlonzoInBabbage} wrapper, and {@code UtxoFailure} is tag <b>0</b> (not Babbage's 2). The caller
   * then writes the specific {@code ConwayUtxoPredFailure} array (e.g. {@code [1, 258(set)]}).
   */
  private static void beginConwayUtxoFailure(CborWriter w) {
    w.writeArrayHeader(2).writeUInt(1); // ConwayLedgerPredFailure.ConwayUtxowFailure
    w.writeArrayHeader(2).writeUInt(0); //   ConwayUtxowPredFailure.UtxoFailure
  }

  /** Open a collection header per the ledger threshold rule; returns whether it is indefinite. */
  private static boolean beginColl(CborWriter w, int size) {
    if (size <= LENGTH_THRESHOLD) {
      w.writeArrayHeader(size);
      return false;
    }
    w.beginIndefiniteArray();
    return true;
  }

  private static void endColl(CborWriter w, boolean indef) {
    if (indef) {
      w.writeBreak();
    }
  }

  /**
   * Decode the first predicate failure of a Dijkstra-era {@code HardForkApplyTxErr} ({@code
   * eraIndex == 7}, cardano-ledger {@code 505fa722}).
   */
  private static Optional<ConwayApplyTxErr> decodeFirstDijkstra(CborReader r) {
    long mempoolLen = r.readArrayHeader(); // DijkstraMempoolPredFailure [mempoolTag, …]
    long mempoolTag = r.readUInt();
    if (mempoolTag != 1 || mempoolLen != 2) {
      return Optional.empty();
    }
    r.readArrayHeader(); // DijkstraLedgerPredFailure [ledgerTag, …]
    long ledgerTag = r.readUInt();
    if (ledgerTag == 3) { // DijkstraGovFailure → DijkstraGovPredFailure [govTag, …]
      long govLen = r.readArrayHeader();
      long govTag = r.readUInt();
      if (govTag == 4 && govLen == 2) { // ProposalDepositIncorrect [4, [provided, required]]
        long[] mm = readMismatch(r);
        return Optional.of(new ConwayApplyTxErr.GovernanceProposalDepositMismatch(mm[0], mm[1]));
      }
      if (govTag == 6 && govLen == 2) {
        return Optional.of(new ConwayApplyTxErr.ConflictingCommitteeUpdate(readCredentialSet(r)));
      }
      if (govTag == 10 && govLen == 3) { // ProposalCantFollow [10, prevgaid, [proposed, current]]
        Transaction.Input prevAction = null;
        if (r.readArrayHeader() != 0) {
          r.readArrayHeader();
          byte[] txId = CborSegments.bytes(r.readByteString());
          prevAction = new Transaction.Input(txId, r.readUInt());
        }
        r.readArrayHeader(); // Mismatch ProtVer [proposedVer, currentVer]
        r.readArrayHeader();
        long pMaj = r.readUInt();
        long pMin = r.readUInt();
        r.readArrayHeader();
        long cMaj = r.readUInt();
        long cMin = r.readUInt();
        return Optional.of(
            new ConwayApplyTxErr.ProposalCantFollow(prevAction, pMaj, pMin, cMaj, cMin));
      }
      if (govTag == 11 && govLen == 3) {
        byte[] provided = readStrictMaybeBytes(r);
        byte[] expected = readStrictMaybeBytes(r);
        return Optional.of(new ConwayApplyTxErr.InvalidGuardrailsScriptHash(provided, expected));
      }
      if (govTag == 8) {
        r.readArrayHeader();
        r.skipValue();
        r.skipValue();
        long gaLen = r.readArrayHeader();
        int type = (int) r.readUInt();
        if (gaLen < 0) {
          while (!r.atBreak()) {
            r.skipValue();
          }
          if (!r.tryReadBreak()) {
            throw new CborException("missing break after indefinite-length collection");
          }
        } else {
          for (long i = 1; i < gaLen; i++) {
            r.skipValue();
          }
        }
        r.readArrayHeader();
        String url = r.readTextString();
        byte[] anchorHash = CborSegments.bytes(r.readByteString());
        return Optional.of(new ConwayApplyTxErr.InvalidPrevGovActionId(type, url, anchorHash));
      }
      if (govTag == 15) {
        return Optional.of(new ConwayApplyTxErr.ZeroTreasuryWithdrawals());
      }
      if (govTag == 12) {
        return Optional.of(new ConwayApplyTxErr.DisallowedProposalDuringBootstrap());
      }
      if (govTag == 2 && govLen == 3) {
        byte[] account = CborSegments.bytes(r.readByteString());
        long net = r.readUInt();
        return Optional.of(new ConwayApplyTxErr.ProposalNetworkMismatch(account, net));
      }
      if (govTag == 3 && govLen == 3) {
        r.readTag();
        List<byte[]> accounts = new ArrayList<>();
        readArrayElements(r, () -> accounts.add(CborSegments.bytes(r.readByteString())));
        long net = r.readUInt();
        return Optional.of(new ConwayApplyTxErr.TreasuryWithdrawalNetworkMismatch(accounts, net));
      }
      // NDC-5 -----------------------------------------------------------------------------
      if (govTag == 16 && govLen == 2) { // ProposalReturnAccountDoesNotExist [16, AccountAddress]
        byte[] account = CborSegments.bytes(r.readByteString());
        return Optional.of(new ConwayApplyTxErr.ProposalReturnAccountDoesNotExist(account));
      }
      // END NDC-5 -------------------------------------------------------------------------
      if (govTag == 0 && govLen == 2) {
        List<Transaction.Input> ids = new ArrayList<>();
        readArrayElements(
            r,
            () -> {
              r.readArrayHeader();
              byte[] txId = CborSegments.bytes(r.readByteString());
              ids.add(new Transaction.Input(txId, r.readUInt()));
            });
        return Optional.of(new ConwayApplyTxErr.GovActionsDoNotExist(ids));
      }
      if (govTag == 14 && govLen == 2) {
        List<ConwayApplyTxErr.Voter> voters = new ArrayList<>();
        readArrayElements(
            r,
            () -> {
              r.readArrayHeader();
              int tag = (int) r.readUInt();
              byte[] h = CborSegments.bytes(r.readByteString());
              voters.add(new ConwayApplyTxErr.Voter(tag, h));
            });
        return Optional.of(new ConwayApplyTxErr.VotersDoNotExist(voters));
      }
      // NDC-4 committee: DijkstraGovPredFailure.UnelectedCommitteeVoters [18, NonEmpty Credential]
      if (govTag == 18 && govLen == 2) {
        return Optional.of(new ConwayApplyTxErr.UnelectedCommitteeVoters(readCredentialList(r)));
      }
      if (govLen == 2 && (govTag == 5 || govTag == 9)) {
        List<ConwayApplyTxErr.VoterVote> votes = readVotes(r);
        return Optional.of(
            govTag == 5
                ? new ConwayApplyTxErr.DisallowedVoters(votes)
                : new ConwayApplyTxErr.VotingOnExpiredActions(votes));
      }
      // NDC-3/4 (GOV): TreasuryWithdrawalReturnAccountsDoNotExist [17, NonEmpty AccountAddress]
      if (govTag == 17 && govLen == 2) {
        return Optional.of(
            new ConwayApplyTxErr.TreasuryWithdrawalReturnAccountsDoNotExist(readPlainList(r)));
      }
      return Optional.empty();
    }
    if (ledgerTag == 4) { // DijkstraTreasuryValueMismatch [4, [provided, computed]]
      long[] mm = readMismatch(r);
      return Optional.of(new ConwayApplyTxErr.TreasuryValueMismatch(mm[1], mm[0]));
    }
    if (ledgerTag == 5) { // DijkstraTxRefScriptsSizeTooBig [5, [measured, max]]
      long[] mm = readMismatch(r);
      return Optional.of(new ConwayApplyTxErr.RefScriptsSizeTooBig(mm[0], mm[1]));
    }
    if (ledgerTag == 2) { // DijkstraEntitiesFailure → EntitiesPredFailure [entTag, …]
      long entLen = r.readArrayHeader();
      long entTag = r.readUInt();
      if (entTag == 0 && entLen == 2) { // CertsFailure [0, [1, certPredFailure]]
        r.readArrayHeader();
        if (r.readUInt() != 1) {
          return Optional.empty();
        }
        r.readArrayHeader();
        long certTag = r.readUInt();
        if (certTag == 1) { // DelegFailure → DijkstraDelegPredFailure [delegTag, …]
          long delegLen = r.readArrayHeader();
          long delegTag = r.readUInt();
          if (delegTag == 7 && delegLen == 2) { // DepositIncorrectDELEG [7, [provided, expected]]
            long[] mm = readMismatch(r);
            return Optional.of(new ConwayApplyTxErr.DelegDepositMismatch(mm[0], mm[1]));
          }
          return decodeDelegFailure(r, delegTag, delegLen);
        }
        if (certTag == 2) { // PoolFailure → DijkstraPoolPredFailure
          return readPoolFailure(r, true);
        }
        if (certTag == 3) { // GovCertFailure → DijkstraGovCertPredFailure [govcertTag, …]
          long govcertLen = r.readArrayHeader();
          long govcertTag = r.readUInt();
          if (govcertTag == 2 && govcertLen == 2) { // DijkstraDRepIncorrectDeposit [2, [prov, exp]]
            long[] mm = readMismatch(r);
            return Optional.of(new ConwayApplyTxErr.DRepIncorrectDeposit(mm[0], mm[1]));
          }
          if (govcertLen == 2
              && (govcertTag == 0 || govcertTag == 1 || govcertTag == 3 || govcertTag == 5)) {
            ConwayApplyTxErr.Cred cred = readCredential(r);
            return Optional.of(
                switch ((int) govcertTag) {
                  case 0 -> new ConwayApplyTxErr.DRepAlreadyRegistered(cred);
                  case 1 -> new ConwayApplyTxErr.DRepNotRegistered(cred);
                  case 3 -> new ConwayApplyTxErr.CommitteeHasPreviouslyResigned(cred);
                  default -> new ConwayApplyTxErr.UnknownCommitteeMember(cred);
                });
          }
        }
        return Optional.empty();
      }
      if (entTag == 2 && entLen == 2) { // WithdrawalAccountsMissing [2, {account => coin}]
        List<ConwayApplyTxErr.WithdrawalsMissingAccounts.Entry> entries = new ArrayList<>();
        readMapEntries(
            r,
            () -> {
              byte[] account = CborSegments.bytes(r.readByteString());
              entries.add(
                  new ConwayApplyTxErr.WithdrawalsMissingAccounts.Entry(account, r.readUInt()));
            });
        return Optional.of(new ConwayApplyTxErr.WithdrawalsMissingAccounts(entries));
      }
      if (entTag == 4 && entLen == 2) { // WithdrawalAmountsInexactInLegacyMode [4, {acct => mm}]
        List<ConwayApplyTxErr.IncompleteWithdrawals.Mismatch> entries = new ArrayList<>();
        readMapEntries(
            r,
            () -> {
              byte[] account = CborSegments.bytes(r.readByteString());
              long[] mm = readMismatch(r);
              entries.add(
                  new ConwayApplyTxErr.IncompleteWithdrawals.Mismatch(account, mm[0], mm[1]));
            });
        return Optional.of(new ConwayApplyTxErr.IncompleteWithdrawals(entries));
      }
      if ((entTag == 3 || entTag == 5) && entLen == 2) {
        // WithdrawalAmountsExceedingOriginalBalance (5 at 505fa722, 3 at d93c6546)
        List<ConwayApplyTxErr.IncompleteWithdrawals.Mismatch> entries = new ArrayList<>();
        readMapEntries(
            r,
            () -> {
              byte[] account = CborSegments.bytes(r.readByteString());
              long[] mm = readMismatch(r);
              entries.add(
                  new ConwayApplyTxErr.IncompleteWithdrawals.Mismatch(account, mm[0], mm[1]));
            });
        return Optional.of(new ConwayApplyTxErr.ExceededBalancesInWithdrawals(entries));
      }
      return Optional.empty();
    }
    if (ledgerTag != 1) {
      return Optional.empty();
    }
    long utxowLen = r.readArrayHeader(); // DijkstraUtxowPredFailure [utxowTag, …]
    long utxowTag = r.readUInt();
    if (utxowTag == 8 && utxowLen == 1) {
      return Optional.of(new ConwayApplyTxErr.InvalidMetadata());
    }
    if (utxowTag == 1 && utxowLen == 2) {
      return Optional.of(new ConwayApplyTxErr.InvalidWitnesses(readPlainList(r)));
    }
    if (utxowLen == 2
        && (utxowTag == 2
            || utxowTag == 3
            || utxowTag == 4
            || utxowTag == 9
            || utxowTag == 16
            || utxowTag == 17)) {
      List<byte[]> hashes = readHashSet(r);
      return Optional.of(
          switch ((int) utxowTag) {
            case 2 -> new ConwayApplyTxErr.MissingSignatories(hashes);
            case 3 -> new ConwayApplyTxErr.MissingScripts(hashes);
            case 4 -> new ConwayApplyTxErr.FailingNativeScripts(hashes);
            case 9 -> new ConwayApplyTxErr.ExtraneousScripts(hashes);
            case 16 -> new ConwayApplyTxErr.MalformedScripts(hashes);
            // NDC-2: MalformedReferenceScripts (UTXOW Sum 17)
            default -> new ConwayApplyTxErr.MalformedReferenceScripts(hashes);
          });
    }
    if (utxowLen == 2 && (utxowTag == 5 || utxowTag == 6)) {
      byte[] hash = CborSegments.bytes(r.readByteString());
      return Optional.of(
          utxowTag == 5
              ? new ConwayApplyTxErr.MissingMetadataHash(hash)
              : new ConwayApplyTxErr.MissingMetadata(hash));
    }
    if (utxowTag == 7 && utxowLen == 2) { // ConflictingMetadataHash [7, [provided, computed]]
      if (r.readArrayHeader() != 2) {
        return Optional.empty();
      }
      byte[] provided = CborSegments.bytes(r.readByteString());
      byte[] computed = CborSegments.bytes(r.readByteString());
      return Optional.of(new ConwayApplyTxErr.ConflictingMetadataHash(provided, computed));
    }
    if (utxowLen == 3 && (utxowTag == 11 || utxowTag == 12)) {
      List<byte[]> a = readHashSet(r);
      List<byte[]> b = readHashSet(r);
      return Optional.of(
          utxowTag == 11
              ? new ConwayApplyTxErr.MissingRequiredDatums(a, b)
              : new ConwayApplyTxErr.NotAllowedSupplementalDatums(a, b));
    }
    if (utxowTag == 13 && utxowLen == 2) { // PPViewHashesDontMatch [13, [providedMaybe, computed]]
      if (r.readArrayHeader() != 2) {
        return Optional.empty();
      }
      byte[] provided = readStrictMaybeBytes(r);
      byte[] computed = readStrictMaybeBytes(r);
      return Optional.of(new ConwayApplyTxErr.ScriptIntegrityHashMismatch(provided, computed));
    }
    if (utxowTag == 10 && utxowLen == 2) {
      long n = r.readArrayHeader();
      boolean indef = n < 0;
      List<ConwayApplyTxErr.SpendRedeemer> redeemers = new ArrayList<>();
      for (long i = 0; indef ? !r.atBreak() : i < n; i++) {
        r.readArrayHeader();
        r.readArrayHeader();
        if (r.readUInt() != 0) {
          return Optional.empty();
        }
        r.readArrayHeader();
        byte[] txId = CborSegments.bytes(r.readByteString());
        long ix = r.readUInt();
        byte[] scriptHash = CborSegments.bytes(r.readByteString());
        redeemers.add(
            new ConwayApplyTxErr.SpendRedeemer(new Transaction.Input(txId, ix), scriptHash));
      }
      if (indef && !r.tryReadBreak()) {
        throw new CborException("missing break after indefinite-length collection");
      }
      return Optional.of(new ConwayApplyTxErr.MissingRedeemers(redeemers));
    }
    if (utxowTag == 15 && utxowLen == 2) {
      List<ConwayApplyTxErr.RedeemerPointer> pointers = new ArrayList<>();
      readArrayElements(
          r,
          () -> {
            r.readArrayHeader();
            pointers.add(new ConwayApplyTxErr.RedeemerPointer((int) r.readUInt(), r.readUInt()));
          });
      return Optional.of(new ConwayApplyTxErr.ExtraneousRedeemers(pointers));
    }
    if (utxowTag != 0) {
      return Optional.empty();
    }
    // UtxoFailure (UTXOW Sum 0) → DijkstraUtxoPredFailure [predTag, …]
    long predLen = r.readArrayHeader();
    long predTag = r.readUInt();
    if (predTag == 0 && predLen == 2) { // UtxosFailure
      long utxosLen = r.readArrayHeader();
      long utxosTag = r.readUInt();
      if (utxosTag == 0 && utxosLen == 3) {
        boolean declaredValid = r.readBool();
        long descrLen = r.readArrayHeader();
        long descrTag = r.readUInt();
        if (descrTag == 0 && descrLen == 1) {
          return Optional.of(new ConwayApplyTxErr.ValidationTagMismatch(declaredValid, List.of()));
        }
        if (descrTag != 1 || descrLen != 2) {
          return Optional.empty();
        }
        long fails = r.readArrayHeader();
        boolean failsIndef = fails < 0;
        List<ConwayApplyTxErr.PlutusFailure> failures = new ArrayList<>();
        for (long i = 0; failsIndef ? !r.atBreak() : i < fails; i++) {
          if (r.readArrayHeader() != 3 || r.readUInt() != 1) {
            return Optional.empty();
          }
          String description = r.readTextString();
          failures.add(
              new ConwayApplyTxErr.PlutusFailure(
                  description, CborSegments.bytes(r.readByteString())));
        }
        if (failsIndef && !r.tryReadBreak()) {
          throw new CborException("missing break after indefinite-length collection");
        }
        return failures.isEmpty()
            ? Optional.empty()
            : Optional.of(new ConwayApplyTxErr.ValidationTagMismatch(declaredValid, failures));
      }
      if (utxosTag != 1) {
        return Optional.empty();
      }
      long n = r.readArrayHeader();
      boolean collectIndef = n < 0;
      List<Integer> langs = new ArrayList<>();
      byte[] badTranslation = null;
      long collected = 0;
      while (collectIndef ? !r.atBreak() : collected < n) {
        r.readArrayHeader();
        long collectTag = r.readUInt();
        if (collectTag == 2) {
          langs.add((int) r.readUInt());
        } else if (collectTag == 3) {
          badTranslation = CborSegments.bytes(r.readRawItem());
        } else {
          r.skipValue();
        }
        collected++;
      }
      if (collectIndef && !r.tryReadBreak()) {
        throw new CborException("missing break after indefinite-length collection");
      }
      if (badTranslation != null && (n == 1 || (collectIndef && collected == 1))) {
        return Optional.of(new ConwayApplyTxErr.BadTranslation(badTranslation));
      }
      return langs.isEmpty()
          ? Optional.empty()
          : Optional.of(new ConwayApplyTxErr.MissingCostModels(langs));
    }
    if (predTag == 1 && predLen == 2) { // BadInputsUTxO [1, 258([[txId,ix], …])]
      r.readTag();
      List<Transaction.Input> inputs = new ArrayList<>();
      readArrayElements(
          r,
          () -> {
            r.readArrayHeader();
            byte[] txId = CborSegments.bytes(r.readByteString());
            inputs.add(new Transaction.Input(txId, r.readUInt()));
          });
      if (!inputs.isEmpty()) {
        return Optional.of(new ConwayApplyTxErr.BadInputsUtxo(inputs));
      }
    }
    if (predTag == 2 && predLen == 3) { // OutsideValidityIntervalUTxO
      r.readArrayHeader();
      OptionalLong before = readStrictMaybeSlot(r);
      OptionalLong hereafter = readStrictMaybeSlot(r);
      return Optional.of(
          new ConwayApplyTxErr.OutsideValidityInterval(before, hereafter, r.readUInt()));
    }
    if (predTag == 3 && predLen == 2) { // MaxTxSizeUTxO [3, [measured, max]]
      long[] mm = readMismatch(r);
      return Optional.of(new ConwayApplyTxErr.MaxTxSize(mm[0], mm[1]));
    }
    if (predTag == 4 && predLen == 1) { // InputSetEmptyUTxO
      return Optional.of(new ConwayApplyTxErr.InputSetEmpty());
    }
    if (predTag == 5 && predLen == 2) { // FeeTooSmallUTxO [5, [suppliedFee, minFee]]
      long[] mm = readMismatch(r);
      return Optional.of(new ConwayApplyTxErr.FeeTooSmall(mm[1], mm[0]));
    }
    if (predTag == 6 && predLen == 2) { // ValueNotConservedUTxO [6, [consumed, produced]]
      if (r.readArrayHeader() != 2) {
        return Optional.empty();
      }
      MaryVal consumed = readMaryValue(r);
      MaryVal produced = readMaryValue(r);
      return Optional.of(
          new ConwayApplyTxErr.ValueNotConserved(
              consumed.coin(), consumed.assets(), produced.coin(), produced.assets()));
    }
    if (predTag == 7 && predLen == 3) { // WrongNetwork
      long network = r.readUInt();
      List<byte[]> addrs = readHashSet(r);
      return Optional.of(new ConwayApplyTxErr.WrongNetwork((int) network, addrs));
    }
    // NDC-5 ---------------------------------------------------------------------------------
    if (predTag == 15 && predLen == 2) { // WrongNetworkInTxBody [15, [supplied, expected]]
      long[] mm = readMismatch(r);
      return Optional.of(new ConwayApplyTxErr.WrongNetworkInTxBody((int) mm[1], (int) mm[0]));
    }
    // END NDC-5 -----------------------------------------------------------------------------
    if (predTag == 9 && predLen == 2) { // OutputBootAddrAttrsTooBig [9, NonEmpty TxOut]
      List<ConwayApplyTxErr.OutputTooBig.Output> outs = new ArrayList<>();
      readArrayElements(r, () -> outs.add(readBabbageOutput(r)));
      return Optional.of(new ConwayApplyTxErr.BootstrapAddrAttrsTooBig(outs));
    }
    if (predTag == 10 && predLen == 2) { // OutputTooBigUTxO [10, NonEmpty (Int, Int, TxOut)]
      List<ConwayApplyTxErr.OutputTooBig.Output> outs = new ArrayList<>();
      readArrayElements(
          r,
          () -> {
            r.readArrayHeader();
            r.readInt();
            r.readInt();
            outs.add(readBabbageOutput(r));
          });
      return Optional.of(new ConwayApplyTxErr.OutputTooBig(outs));
    }
    if (predTag == 11 && predLen == 3) { // InsufficientCollateral [11, DeltaCoin, Coin]
      long balance = r.readInt();
      long required = r.readUInt();
      return Optional.of(new ConwayApplyTxErr.InsufficientCollateral(balance, required));
    }
    if (predTag == 12 && predLen == 2) { // ScriptsNotPaidUTxO [12, UTxO]
      List<ConwayApplyTxErr.CollateralEntry> entries = new ArrayList<>();
      readMapEntries(
          r,
          () -> {
            r.readArrayHeader();
            byte[] txId = CborSegments.bytes(r.readByteString());
            long ix = r.readUInt();
            ConwayApplyTxErr.OutputTooBig.Output out = readBabbageOutput(r);
            entries.add(new ConwayApplyTxErr.CollateralEntry(new Transaction.Input(txId, ix), out));
          });
      return Optional.of(new ConwayApplyTxErr.ScriptsNotPaidUtxo(entries));
    }
    if (predTag == 13 && predLen == 2) { // ExUnitsTooBigUTxO [13, [provided, max]]
      if (r.readArrayHeader() != 2) {
        return Optional.empty();
      }
      long[] provided = readExUnits(r);
      long[] max = readExUnits(r);
      return Optional.of(
          new ConwayApplyTxErr.ExecutionUnitsTooLarge(provided[0], provided[1], max[0], max[1]));
    }
    if (predTag == 14 && predLen == 2) { // CollateralContainsNonADA [14, Value]
      MaryVal v = readMaryValue(r);
      return Optional.of(new ConwayApplyTxErr.NonAdaCollateral(v.coin(), v.assets()));
    }
    if (predTag == 16 && predLen == 2) { // OutsideForecast [16, SlotNo]
      return Optional.of(new ConwayApplyTxErr.OutsideForecast(r.readUInt()));
    }
    if (predTag == 17 && predLen == 2) { // TooManyCollateralInputs [17, [counted, maximum]]
      long[] mm = readMismatch(r);
      return Optional.of(new ConwayApplyTxErr.TooManyCollateralInputs(mm[1], mm[0]));
    }
    if (predTag == 18 && predLen == 1) { // NoCollateralInputs [18]
      return Optional.of(new ConwayApplyTxErr.NoCollateralInputs());
    }
    if (predTag == 19 && predLen == 3) { // IncorrectTotalCollateralField [19, DeltaCoin, Coin]
      long provided = r.readInt();
      long declared = r.readUInt();
      return Optional.of(new ConwayApplyTxErr.IncorrectTotalCollateral(provided, declared));
    }
    if (predTag == 20 && predLen == 2) { // BabbageOutputTooSmallUTxO [20, NonEmpty (TxOut, Coin)]
      List<ConwayApplyTxErr.BabbageOutputTooSmall.Entry> entries = new ArrayList<>();
      readArrayElements(
          r,
          () -> {
            r.readArrayHeader();
            ConwayApplyTxErr.OutputTooBig.Output out = readBabbageOutput(r);
            entries.add(new ConwayApplyTxErr.BabbageOutputTooSmall.Entry(out, r.readUInt()));
          });
      return Optional.of(new ConwayApplyTxErr.BabbageOutputTooSmall(entries));
    }
    if (predTag == 21 && predLen == 2) { // BabbageNonDisjointRefInputs [21, NonEmpty TxIn]
      List<Transaction.Input> inputs = new ArrayList<>();
      readArrayElements(
          r,
          () -> {
            r.readArrayHeader();
            byte[] txId = CborSegments.bytes(r.readByteString());
            inputs.add(new Transaction.Input(txId, r.readUInt()));
          });
      if (!inputs.isEmpty()) {
        return Optional.of(new ConwayApplyTxErr.BabbageNonDisjointRefInputs(inputs));
      }
    }
    return Optional.empty();
  }

  /**
   * Encode one predicate failure in the rc-2026w41 {@code DijkstraLedgerPredFailure} tree ({@code
   * 505fa722}).
   */
  private static void encodeDijkstraLedgerFailure(CborWriter w, ConwayApplyTxErr f) {
    switch (f) {
      case ConwayApplyTxErr.FeeTooSmall fee -> {
        beginConwayUtxoFailure(w);
        // DijkstraUtxoPredFailure.FeeTooSmallUTxO (Sum 5) !> To mm -> [5, [suppliedFee, minFee]]
        w.writeArrayHeader(2).writeUInt(5);
        w.writeArrayHeader(2).writeUInt(fee.suppliedFee()).writeUInt(fee.minFee());
      }
      case ConwayApplyTxErr.MaxTxSize mx -> {
        beginConwayUtxoFailure(w);
        // MaxTxSizeUTxO (Sum 3) !> To mm -> [3, [measured, max]]
        w.writeArrayHeader(2).writeUInt(3);
        w.writeArrayHeader(2).writeUInt(mx.measured()).writeUInt(mx.max());
      }
      case ConwayApplyTxErr.ValueNotConserved v -> {
        beginConwayUtxoFailure(w);
        // ValueNotConservedUTxO (Sum 6) !> To mm -> [6, [consumed, produced]]
        w.writeArrayHeader(2).writeUInt(6);
        w.writeArrayHeader(2);
        writeMaryValue(w, v.consumedCoin(), v.consumed());
        writeMaryValue(w, v.producedCoin(), v.produced());
      }
      case ConwayApplyTxErr.BootstrapAddrAttrsTooBig boot -> {
        beginConwayUtxoFailure(w);
        w.writeArrayHeader(2).writeUInt(9);
        boolean indef = beginColl(w, boot.outputs().size());
        for (ConwayApplyTxErr.OutputTooBig.Output out : boot.outputs()) {
          writeBabbageOutput(w, out);
        }
        endColl(w, indef);
      }
      case ConwayApplyTxErr.OutputTooBig o -> {
        beginConwayUtxoFailure(w);
        w.writeArrayHeader(2).writeUInt(10);
        boolean indef = beginColl(w, o.outputs().size());
        for (ConwayApplyTxErr.OutputTooBig.Output out : o.outputs()) {
          w.writeArrayHeader(3).writeUInt(0).writeUInt(0);
          writeBabbageOutput(w, out);
        }
        endColl(w, indef);
      }
      case ConwayApplyTxErr.InsufficientCollateral ic -> {
        beginConwayUtxoFailure(w);
        w.writeArrayHeader(3).writeUInt(11).writeInt(ic.balanceComputed()).writeUInt(ic.required());
      }
      case ConwayApplyTxErr.ScriptsNotPaidUtxo snp -> {
        beginConwayUtxoFailure(w);
        w.writeArrayHeader(2).writeUInt(12);
        w.writeMapHeader(snp.entries().size());
        for (ConwayApplyTxErr.CollateralEntry e : snp.entries()) {
          w.writeArrayHeader(2).writeBytes(e.input().txId()).writeUInt(e.input().index());
          writeBabbageOutput(w, e.output());
        }
      }
      case ConwayApplyTxErr.ExecutionUnitsTooLarge e -> {
        beginConwayUtxoFailure(w);
        // ExUnitsTooBigUTxO (Sum 13) !> To mm -> [13, [provided, max]]
        w.writeArrayHeader(2).writeUInt(13);
        w.writeArrayHeader(2);
        writeExUnits(w, e.providedMem(), e.providedSteps());
        writeExUnits(w, e.maxMem(), e.maxSteps());
      }
      case ConwayApplyTxErr.NonAdaCollateral nac -> {
        beginConwayUtxoFailure(w);
        w.writeArrayHeader(2).writeUInt(14);
        writeMaryValue(w, nac.coin(), nac.assets());
      }
      // NDC-5 -----------------------------------------------------------------------------
      case ConwayApplyTxErr.WrongNetworkInTxBody wnb -> {
        beginConwayUtxoFailure(w);
        // DijkstraUtxoPredFailure.WrongNetworkInTxBody (Sum 15) !> To mm → [15, [supplied,
        // expected]].
        w.writeArrayHeader(2).writeUInt(15);
        w.writeArrayHeader(2).writeUInt(wnb.supplied()).writeUInt(wnb.expected());
      }
      // END NDC-5 -------------------------------------------------------------------------
      case ConwayApplyTxErr.OutsideForecast ofc -> {
        beginConwayUtxoFailure(w);
        w.writeArrayHeader(2).writeUInt(16).writeUInt(ofc.slot());
      }
      case ConwayApplyTxErr.TooManyCollateralInputs tmc -> {
        beginConwayUtxoFailure(w);
        // TooManyCollateralInputs (Sum 17) !> To mm -> [17, [counted, maximum]]
        w.writeArrayHeader(2).writeUInt(17);
        w.writeArrayHeader(2).writeUInt(tmc.counted()).writeUInt(tmc.maximum());
      }
      case ConwayApplyTxErr.NoCollateralInputs ignored -> {
        beginConwayUtxoFailure(w);
        w.writeArrayHeader(1).writeUInt(18);
      }
      case ConwayApplyTxErr.IncorrectTotalCollateral itc -> {
        beginConwayUtxoFailure(w);
        w.writeArrayHeader(3)
            .writeUInt(19)
            .writeInt(itc.collateralProvided())
            .writeUInt(itc.declared());
      }
      case ConwayApplyTxErr.BabbageOutputTooSmall b -> {
        beginConwayUtxoFailure(w);
        w.writeArrayHeader(2).writeUInt(20);
        boolean indef = beginColl(w, b.entries().size());
        for (ConwayApplyTxErr.BabbageOutputTooSmall.Entry e : b.entries()) {
          w.writeArrayHeader(2);
          writeBabbageOutput(w, e.output());
          w.writeUInt(e.minimumRequired());
        }
        endColl(w, indef);
      }
      case ConwayApplyTxErr.BabbageNonDisjointRefInputs nd -> {
        beginConwayUtxoFailure(w);
        w.writeArrayHeader(2).writeUInt(21);
        boolean indef = beginColl(w, nd.inputs().size());
        for (Transaction.Input in : nd.inputs()) {
          w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
        }
        endColl(w, indef);
      }
      case ConwayApplyTxErr.ConflictingMetadataHash cmh -> {
        w.writeArrayHeader(2).writeUInt(1); // DijkstraUtxowFailure
        w.writeArrayHeader(2).writeUInt(7); // ConflictingMetadataHash [7, [provided, computed]]
        w.writeArrayHeader(2).writeBytes(cmh.provided()).writeBytes(cmh.computed());
      }
      case ConwayApplyTxErr.ScriptIntegrityHashMismatch sih -> {
        w.writeArrayHeader(2).writeUInt(1); // DijkstraUtxowFailure
        w.writeArrayHeader(2).writeUInt(13); // PPViewHashesDontMatch [13, [provided, computed]]
        w.writeArrayHeader(2);
        writeStrictMaybeBytes(w, sih.provided());
        writeStrictMaybeBytes(w, sih.computed());
      }
      case ConwayApplyTxErr.TreasuryValueMismatch tv -> {
        // DijkstraTreasuryValueMismatch (LEDGER Sum 4) !> To mm -> [4, [provided, computed]]
        w.writeArrayHeader(2).writeUInt(4);
        w.writeArrayHeader(2).writeUInt(tv.provided()).writeUInt(tv.computed());
      }
      case ConwayApplyTxErr.RefScriptsSizeTooBig rs -> {
        // DijkstraTxRefScriptsSizeTooBig (LEDGER Sum 5) !> To mm -> [5, [measured, max]]
        w.writeArrayHeader(2).writeUInt(5);
        w.writeArrayHeader(2).writeUInt(rs.measured()).writeUInt(rs.max());
      }
      case ConwayApplyTxErr.GovernanceProposalDepositMismatch g -> {
        w.writeArrayHeader(2).writeUInt(3); // DijkstraGovFailure
        w.writeArrayHeader(2).writeUInt(4); // ProposalDepositIncorrect [4, [provided, required]]
        w.writeArrayHeader(2).writeUInt(g.provided()).writeUInt(g.required());
      }
      case ConwayApplyTxErr.ProposalCantFollow pcf -> {
        w.writeArrayHeader(2).writeUInt(3); // DijkstraGovFailure
        w.writeArrayHeader(3).writeUInt(10); // ProposalCantFollow [10, prev, [proposed, current]]
        if (pcf.prevAction() != null) {
          w.writeArrayHeader(1)
              .writeArrayHeader(2)
              .writeBytes(pcf.prevAction().txId())
              .writeUInt(pcf.prevAction().index());
        } else {
          w.writeArrayHeader(0);
        }
        w.writeArrayHeader(2);
        w.writeArrayHeader(2).writeUInt(pcf.proposedMajor()).writeUInt(pcf.proposedMinor());
        w.writeArrayHeader(2).writeUInt(pcf.currentMajor()).writeUInt(pcf.currentMinor());
      }
      case ConwayApplyTxErr.StakeKeyAlreadyRegistered sar -> {
        beginDijkstraDelegFailure(w);
        w.writeArrayHeader(2).writeUInt(2);
        w.writeArrayHeader(2).writeUInt(sar.cred().kind()).writeBytes(sar.cred().hash());
      }
      case ConwayApplyTxErr.StakeKeyNotRegistered snr -> {
        beginDijkstraDelegFailure(w);
        w.writeArrayHeader(2).writeUInt(3);
        w.writeArrayHeader(2).writeUInt(snr.cred().kind()).writeBytes(snr.cred().hash());
      }
      case ConwayApplyTxErr.StakeKeyNonZeroBalance snb -> {
        beginDijkstraDelegFailure(w);
        w.writeArrayHeader(2).writeUInt(4).writeUInt(snb.balance());
      }
      case ConwayApplyTxErr.DelegateeDRepNotRegistered ddr -> {
        beginDijkstraDelegFailure(w);
        w.writeArrayHeader(2).writeUInt(5);
        w.writeArrayHeader(2).writeUInt(ddr.drep().kind()).writeBytes(ddr.drep().hash());
      }
      case ConwayApplyTxErr.DelegateeStakePoolNotRegistered dsp -> {
        beginDijkstraDelegFailure(w);
        w.writeArrayHeader(2).writeUInt(6).writeBytes(dsp.poolKeyHash());
      }
      case ConwayApplyTxErr.DelegDepositMismatch ddm -> {
        beginDijkstraDelegFailure(w);
        w.writeArrayHeader(2).writeUInt(7);
        w.writeArrayHeader(2).writeUInt(ddm.provided()).writeUInt(ddm.expected());
      }
      case ConwayApplyTxErr.PoolNotRegistered pnr -> {
        beginDijkstraPoolFailure(w);
        writePoolFailure(w, pnr, true);
      }
      case ConwayApplyTxErr.StakePoolCostTooLow sct -> {
        beginDijkstraPoolFailure(w);
        writePoolFailure(w, sct, true);
      }
      case ConwayApplyTxErr.StakePoolRetirementWrongEpoch re -> {
        beginDijkstraPoolFailure(w);
        writePoolFailure(w, re, true);
      }
      case ConwayApplyTxErr.WrongNetworkPool wnp -> {
        beginDijkstraPoolFailure(w);
        writePoolFailure(w, wnp, true);
      }
      case ConwayApplyTxErr.PoolMetadataHashTooBig mh -> {
        beginDijkstraPoolFailure(w);
        writePoolFailure(w, mh, true);
      }
      case ConwayApplyTxErr.StakePoolVrfKeyAlreadyRegistered vrf -> {
        beginDijkstraPoolFailure(w);
        writePoolFailure(w, vrf, true);
      }
      case ConwayApplyTxErr.BlsKeyInvalidProofOfPossession pop -> {
        beginDijkstraPoolFailure(w);
        writePoolFailure(w, pop, true);
      }
      case ConwayApplyTxErr.DRepAlreadyRegistered dar -> writeDijkstraGovCertCred(w, 0, dar.drep());
      case ConwayApplyTxErr.DRepNotRegistered dnr -> writeDijkstraGovCertCred(w, 1, dnr.drep());
      case ConwayApplyTxErr.CommitteeHasPreviouslyResigned chr ->
          writeDijkstraGovCertCred(w, 3, chr.member());
      case ConwayApplyTxErr.UnknownCommitteeMember ucm ->
          writeDijkstraGovCertCred(w, 5, ucm.member());
      case ConwayApplyTxErr.DRepIncorrectDeposit did -> {
        w.writeArrayHeader(2).writeUInt(2); // DijkstraEntitiesFailure
        w.writeArrayHeader(2).writeUInt(0); // CertsFailure
        w.writeArrayHeader(2).writeUInt(1); // CertFailure
        w.writeArrayHeader(2).writeUInt(3); // GovCertFailure
        w.writeArrayHeader(2).writeUInt(2); // DijkstraDRepIncorrectDeposit [2, [prov, exp]]
        w.writeArrayHeader(2).writeUInt(did.provided()).writeUInt(did.expected());
      }
      case ConwayApplyTxErr.WithdrawalsMissingAccounts wm -> {
        w.writeArrayHeader(2).writeUInt(2); // DijkstraEntitiesFailure
        w.writeArrayHeader(2).writeUInt(2); // WithdrawalAccountsMissing (Entities Sum 2)
        List<ConwayApplyTxErr.WithdrawalsMissingAccounts.Entry> entries =
            wm.withdrawals().stream()
                .sorted((a, b) -> Arrays.compareUnsigned(a.rewardAccount(), b.rewardAccount()))
                .toList();
        w.writeMapHeader(entries.size());
        for (ConwayApplyTxErr.WithdrawalsMissingAccounts.Entry e : entries) {
          w.writeBytes(e.rewardAccount()).writeUInt(e.declared());
        }
      }
      case ConwayApplyTxErr.IncompleteWithdrawals iw -> {
        w.writeArrayHeader(2).writeUInt(2); // DijkstraEntitiesFailure
        w.writeArrayHeader(2).writeUInt(4); // WithdrawalAmountsInexactInLegacyMode (Entities Sum 4)
        List<ConwayApplyTxErr.IncompleteWithdrawals.Mismatch> entries =
            iw.withdrawals().stream()
                .sorted((a, b) -> Arrays.compareUnsigned(a.rewardAccount(), b.rewardAccount()))
                .toList();
        w.writeMapHeader(entries.size());
        for (ConwayApplyTxErr.IncompleteWithdrawals.Mismatch m : entries) {
          w.writeBytes(m.rewardAccount());
          w.writeArrayHeader(2).writeUInt(m.supplied()).writeUInt(m.expected());
        }
      }
      case ConwayApplyTxErr.ExceededBalancesInWithdrawals ew -> {
        w.writeArrayHeader(2).writeUInt(2); // DijkstraEntitiesFailure
        w.writeArrayHeader(2).writeUInt(5); // WithdrawalAmountsExceedingOriginalBalance (Sum 5)
        List<ConwayApplyTxErr.IncompleteWithdrawals.Mismatch> exceeded =
            ew.withdrawals().stream()
                .sorted((a, b) -> Arrays.compareUnsigned(a.rewardAccount(), b.rewardAccount()))
                .toList();
        w.writeMapHeader(exceeded.size());
        for (ConwayApplyTxErr.IncompleteWithdrawals.Mismatch m : exceeded) {
          w.writeBytes(m.rewardAccount());
          w.writeArrayHeader(2).writeUInt(m.supplied()).writeUInt(m.expected());
        }
      }
      case ConwayApplyTxErr.BadTranslation bt ->
          encodeLedgerFailure(w, wrapDijkstraContextError(bt));
      default -> encodeLedgerFailure(w, f);
    }
  }

  private static void beginDijkstraDelegFailure(CborWriter w) {
    w.writeArrayHeader(2).writeUInt(2); // DijkstraEntitiesFailure
    w.writeArrayHeader(2).writeUInt(0); // CertsFailure
    w.writeArrayHeader(2).writeUInt(1); // CertFailure
    w.writeArrayHeader(2).writeUInt(1); // DelegFailure
  }

  private static void beginDijkstraPoolFailure(CborWriter w) {
    w.writeArrayHeader(2).writeUInt(2); // DijkstraEntitiesFailure
    w.writeArrayHeader(2).writeUInt(0); // CertsFailure
    w.writeArrayHeader(2).writeUInt(1); // CertFailure
    w.writeArrayHeader(2).writeUInt(2); // PoolFailure
  }

  private static void writeDijkstraGovCertCred(
      CborWriter w, int govcertTag, ConwayApplyTxErr.Cred c) {
    w.writeArrayHeader(2).writeUInt(2); // DijkstraEntitiesFailure
    w.writeArrayHeader(2).writeUInt(0); // CertsFailure
    w.writeArrayHeader(2).writeUInt(1); // CertFailure
    w.writeArrayHeader(2).writeUInt(3); // GovCertFailure
    w.writeArrayHeader(2).writeUInt(govcertTag);
    w.writeArrayHeader(2).writeUInt(c.kind()).writeBytes(c.hash());
  }
}
