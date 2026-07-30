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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.http.scan.ScanGovApi;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.era.Era;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongSupplier;
import java.util.function.ToLongFunction;

/** Small deterministic builders shared across bean-index tests. */
public final class Fixtures {

  private Fixtures() {}

  /** Convert a raw ledger fixture credential to the owner-neutral registry projection value. */
  public static com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential
      registryCredential(Credential credential) {
    return new com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential(
        credential.isScript(), credential.hash());
  }

  /**
   * Exercise the real package-private legacy governance adapter while exposing only its neutral
   * query service to HTTP-package and regression tests.
   */
  public static ScanGovApi.GovernanceQueryService legacyGovernanceQueries(
      LedgerProjection ledger,
      GovernanceStateTracker governance,
      ToLongFunction<Credential> stakeOf,
      CommitteeStateTracker committee,
      LongSupplier currentEpoch,
      LedgerAccountingProjection accounting) {
    return LegacyGovernanceAccountingAdapter.createForTesting(
        ledger, governance, stakeOf, committee, currentEpoch, accounting);
  }

  public static byte[] bytes(int len, int fill) {
    byte[] b = new byte[len];
    Arrays.fill(b, (byte) fill);
    return b;
  }

  /** A 32-byte transaction id / block hash filled with {@code fill}. */
  public static byte[] txId(int fill) {
    return bytes(32, fill);
  }

  /** A 32-byte hash. */
  public static byte[] hash32(int fill) {
    return bytes(32, fill);
  }

  /** A 28-byte credential / policy / script hash. */
  public static byte[] hash28(int fill) {
    return bytes(28, fill);
  }

  public static IndexPoint point(long slot, int hashFill) {
    return new IndexPoint(slot, hash32(hashFill));
  }

  /** An asset under a one-byte-repeated policy id with a UTF-8 asset name. */
  public static AssetId asset(int policyFill, String name) {
    return new AssetId(hash28(policyFill), name.getBytes(StandardCharsets.UTF_8));
  }

  /** A single-asset bundle of {@code qty}. */
  public static MultiAsset oneAsset(AssetId id, long qty) {
    Map<AssetId, BigInteger> m = new LinkedHashMap<>();
    m.put(id, BigInteger.valueOf(qty));
    return new MultiAsset(m);
  }

  /** A fake but well-formed Shelley base-address byte string (header + payment + stake). */
  public static byte[] baseAddress(int paymentFill, int stakeFill) {
    byte[] a = new byte[1 + 28 + 28];
    a[0] = 0x00; // type 0: payment key-hash + stake key-hash, testnet
    System.arraycopy(hash28(paymentFill), 0, a, 1, 28);
    System.arraycopy(hash28(stakeFill), 0, a, 29, 28);
    return a;
  }

  // ---- transaction / block builders ------------------------------------------------------------

  public static Transaction.Input input(int txidFill, long index) {
    return new Transaction.Input(txId(txidFill), index);
  }

  public static Transaction.Output adaOut(byte[] address, long coin) {
    return new Transaction.Output(address, Transaction.Value.ada(coin));
  }

  public static Transaction.Output assetOut(byte[] address, long coin, MultiAsset assets) {
    return new Transaction.Output(address, new Transaction.Value(coin, assets));
  }

  public static Transaction.Output datumOut(
      byte[] address, long coin, Transaction.Output.OutputDatum datum) {
    return new Transaction.Output(address, Transaction.Value.ada(coin), 0, 0, null, datum);
  }

  /** A plain transaction with no mint / certificates / collateral. */
  public static Transaction tx(
      int txidFill, List<Transaction.Input> inputs, List<Transaction.Output> outputs) {
    return new Transaction(txId(txidFill), inputs, outputs, 0L);
  }

  /** A transaction that mints/burns {@code mint}. */
  public static Transaction txMint(
      int txidFill,
      List<Transaction.Input> inputs,
      List<Transaction.Output> outputs,
      MultiAsset mint) {
    return new Transaction(
        txId(txidFill),
        inputs,
        outputs,
        0L,
        0L,
        0L,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        mint);
  }

  /**
   * A 29-byte reward account (header {@code 0xE0} stake key-hash, testnet) over the stake
   * credential {@code hash28(stakeFill)} — the shape a {@code withdrawal} entry carries.
   */
  public static byte[] rewardAccount(int stakeFill) {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0; // reward account, stake key-hash, testnet
    System.arraycopy(hash28(stakeFill), 0, a, 1, 28);
    return a;
  }

  /** A transaction that withdraws {@code entries} from reward accounts (tx_body key 5). */
  public static Transaction txWithdraw(int txidFill, List<Transaction.Withdrawal> entries) {
    long total = entries.stream().mapToLong(Transaction.Withdrawal::coin).sum();
    return new Transaction(
        txId(txidFill),
        List.of(), // inputs
        List.of(), // outputs
        0L, // fee
        total, // withdrawals sum (tx_body key 5)
        0L, // donation
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(), // requiredSigners
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(), // referenceInputs
        -1, // networkId (absent)
        -1L, // currentTreasuryValue (absent)
        List.of(), // requiredKeyWitnesses
        entries); // withdrawalEntries
  }

  /** A transaction carrying certificates (the count fields are irrelevant to the projection). */
  public static Transaction txCerts(int txidFill, List<Cert> certs) {
    return new Transaction(
        txId(txidFill),
        List.of(),
        List.of(),
        0L,
        0L,
        0L,
        new Certificates(0, 0, false, 0, 0, certs));
  }

  /** A transaction carrying governance (proposals + votes) for the projection's anchor feed. */
  public static Transaction txGov(int txidFill, Governance.TxGovernance governance) {
    return new Transaction(
        txId(txidFill),
        List.of(),
        List.of(),
        0L,
        0L,
        0L,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(),
        Transaction.ValidityInterval.ALWAYS,
        MultiAsset.EMPTY,
        List.of(),
        0,
        0L,
        List.of(),
        List.of(),
        List.of(),
        true,
        governance);
  }

  /** A transaction with collateral (for the phase-2-failed / invalid path). */
  public static Transaction txWithCollateral(
      int txidFill, List<Transaction.Output> outputs, Transaction.Collateral collateral) {
    return new Transaction(
        txId(txidFill), List.of(), outputs, 0L, 0L, 0L, Certificates.NONE, collateral);
  }

  public static WitnessSet emptyWits() {
    return new WitnessSet(List.of());
  }

  /** A projection restored from an owner-neutral governance/registry snapshot. */
  public static LedgerProjection neutralGovernanceLedger(
      LedgerProjection.GovernanceState governance,
      java.util.Set<com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential>
          dreps) {
    LedgerProjection ledger = new LedgerProjection();
    ledger.restore(
        new LedgerProjection.Snapshot(
            point(1, 0x01),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            dreps,
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            governance));
    return ledger;
  }

  public static WitnessSet.PlutusScript plutusScript(
      WitnessSet.PlutusScript.Language lang, int fill) {
    return new WitnessSet.PlutusScript(lang, bytes(20, fill));
  }

  /** A validity-tagged block transaction with the given witness set + optional aux data. */
  public static BlockTransaction btx(Transaction tx, WitnessSet wits, byte[] aux, boolean valid) {
    return new BlockTransaction(tx, tx.txId(), wits, new byte[0], aux, valid);
  }

  /** A valid block transaction with an empty witness set and no metadata. */
  public static BlockTransaction btx(Transaction tx) {
    return btx(tx, emptyWits(), null, true);
  }

  /**
   * A validity-tagged block transaction whose exact body bytes carry {@code tx}'s certificate-state
   * fields while preserving the supplied decoded transaction, witnesses, auxiliary data, and
   * validity.
   *
   * <p>This is deliberately separate from {@link #btx}: consumers of exact body bytes must opt in,
   * while tests of the trusted decoded-transaction seam retain their existing fixture.
   */
  public static BlockTransaction btxStateEvents(
      Transaction tx, WitnessSet wits, byte[] aux, boolean valid) {
    byte[] body = stateEventBody(tx.certificates().certs(), tx.governance());
    return new BlockTransaction(tx, body, wits, new byte[0], aux, valid);
  }

  /** A valid state-event transaction with an empty witness set and no auxiliary data. */
  public static BlockTransaction btxStateEvents(Transaction tx) {
    return btxStateEvents(tx, emptyWits(), null, true);
  }

  /** A validity-tagged block transaction whose exact body bytes carry the given certificates. */
  public static BlockTransaction btxCerts(boolean valid, Cert... certs) {
    byte[] body = stateEventBody(List.of(certs));
    return new BlockTransaction(
        ConwayTx.decodeBody(body), body, emptyWits(), new byte[0], null, valid);
  }

  private static byte[] stateEventBody(List<Cert> certificates) {
    return stateEventBody(certificates, Governance.TxGovernance.EMPTY);
  }

  /** Exact transaction-body CBOR carrying the supplied certificate and governance fields. */
  private static byte[] stateEventBody(
      List<Cert> certificates, Governance.TxGovernance governance) {
    int fields =
        (certificates.isEmpty() ? 0 : 1)
            + (governance.votes().isEmpty() ? 0 : 1)
            + (governance.proposals().isEmpty() ? 0 : 1);
    CborWriter writer = new CborWriter().writeMapHeader(fields);
    if (!certificates.isEmpty()) {
      writer.writeUInt(4).writeArrayHeader(certificates.size());
      certificates.forEach(cert -> writeCert(writer, cert));
    }
    if (!governance.votes().isEmpty()) {
      writer.writeUInt(19);
      writeGovernanceVotes(writer, governance);
    }
    if (!governance.proposals().isEmpty()) {
      writer.writeUInt(20).writeArrayHeader(governance.proposals().size());
      governance.proposals().forEach(proposal -> writeProposal(writer, proposal));
    }
    return writer.toByteArray();
  }

  private static void writeGovernanceVotes(CborWriter writer, Governance.TxGovernance governance) {
    writer.writeMapHeader(governance.votes().size());
    governance
        .votes()
        .forEach(
            (voter, votes) -> {
              writer.writeArrayHeader(2).writeUInt(voter.role().ordinal()).writeBytes(voter.hash());
              writer.writeMapHeader(votes.size());
              votes.forEach(
                  (actionId, vote) -> {
                    writeActionId(writer, actionId);
                    writer.writeArrayHeader(2).writeUInt(vote.ordinal());
                    Cert.Anchor anchor =
                        governance.voteAnchors().getOrDefault(voter, Map.of()).get(actionId);
                    if (anchor == null) {
                      writer.writeNull();
                    } else {
                      writeAnchor(writer, anchor);
                    }
                  });
            });
  }

  private static void writeProposal(CborWriter writer, Governance.ProposalProcedure proposal) {
    writer.writeArrayHeader(4).writeUInt(proposal.deposit()).writeBytes(proposal.rewardAccount());
    writeGovernanceAction(writer, proposal.action());
    proposal.anchor().ifPresentOrElse(anchor -> writeAnchor(writer, anchor), writer::writeNull);
  }

  private static void writeGovernanceAction(CborWriter writer, Governance.GovAction action) {
    switch (action) {
      case Governance.GovAction.ParameterChange parameter -> {
        writer.writeArrayHeader(4).writeUInt(0);
        writeOptionalActionId(writer, parameter.prevActionId());
        writer.writeEncoded(parameter.protocolParamUpdate());
        writeOptionalBytes(writer, parameter.guardrailScriptHash());
      }
      case Governance.GovAction.HardForkInitiation hardFork -> {
        writer.writeArrayHeader(3).writeUInt(1);
        writeOptionalActionId(writer, hardFork.prevActionId());
        writer
            .writeArrayHeader(2)
            .writeUInt(hardFork.protocolVersion().major())
            .writeUInt(hardFork.protocolVersion().minor());
      }
      case Governance.GovAction.TreasuryWithdrawals treasury -> {
        writer.writeArrayHeader(3).writeUInt(2);
        writer.writeMapHeader(treasury.rewardAccounts().size());
        for (int index = 0; index < treasury.rewardAccounts().size(); index++) {
          writer.writeBytes(treasury.rewardAccounts().get(index));
          long coin =
              index < treasury.coins().size()
                  ? treasury.coins().get(index)
                  : treasury.totalWithdrawal();
          writer.writeUInt(coin);
        }
        writeOptionalBytes(writer, treasury.guardrailScriptHash());
      }
      case Governance.GovAction.NoConfidence noConfidence -> {
        writer.writeArrayHeader(2).writeUInt(3);
        writeOptionalActionId(writer, noConfidence.prevActionId());
      }
      case Governance.GovAction.UpdateCommittee committee -> {
        writer.writeArrayHeader(5).writeUInt(4);
        writeOptionalActionId(writer, committee.prevActionId());
        writer.writeTag(258).writeArrayHeader(committee.removed().size());
        committee.removed().forEach(credential -> writeCredential(writer, credential));
        writer.writeMapHeader(committee.added().size());
        committee
            .added()
            .forEach(
                member -> {
                  writeCredential(writer, member.coldCredential());
                  writer.writeUInt(member.epoch());
                });
        writeUnitInterval(writer, committee.quorum());
      }
      case Governance.GovAction.NewConstitution constitution -> {
        writer.writeArrayHeader(3).writeUInt(5);
        writeOptionalActionId(writer, constitution.prevActionId());
        writer.writeArrayHeader(2);
        constitution
            .anchor()
            .ifPresentOrElse(anchor -> writeAnchor(writer, anchor), writer::writeNull);
        writeOptionalBytes(writer, constitution.scriptHash());
      }
      case Governance.GovAction.InfoAction ignored -> writer.writeArrayHeader(1).writeUInt(6);
    }
  }

  private static void writeActionId(CborWriter writer, Governance.GovActionId actionId) {
    writer.writeArrayHeader(2).writeBytes(actionId.txId()).writeUInt(actionId.index());
  }

  private static void writeOptionalActionId(
      CborWriter writer, java.util.Optional<Governance.GovActionId> actionId) {
    actionId.ifPresentOrElse(id -> writeActionId(writer, id), writer::writeNull);
  }

  private static void writeOptionalBytes(CborWriter writer, java.util.Optional<byte[]> bytes) {
    bytes.ifPresentOrElse(writer::writeBytes, writer::writeNull);
  }

  private static void writeUnitInterval(CborWriter writer, Governance.UnitInterval interval) {
    writer
        .writeTag(30)
        .writeArrayHeader(2)
        .writeInteger(interval.numerator())
        .writeInteger(interval.denominator());
  }

  private static void writeCert(CborWriter writer, Cert cert) {
    switch (cert) {
      case Cert.RegStaking registration -> {
        writer.writeArrayHeader(registration.deposit().isPresent() ? 3 : 2);
        writer.writeUInt(registration.deposit().isPresent() ? 7 : 0);
        writeCredential(writer, registration.stake());
        registration.deposit().ifPresent(writer::writeUInt);
      }
      case Cert.UnRegStaking deregistration -> {
        writer.writeArrayHeader(deregistration.refund().isPresent() ? 3 : 2);
        writer.writeUInt(deregistration.refund().isPresent() ? 8 : 1);
        writeCredential(writer, deregistration.stake());
        deregistration.refund().ifPresent(writer::writeUInt);
      }
      case Cert.DelegStaking delegation -> {
        switch (delegation.delegatee()) {
          case Cert.Delegatee.Stake stake -> {
            writer.writeArrayHeader(3).writeUInt(2);
            writeCredential(writer, delegation.stake());
            writer.writeBytes(stake.poolId());
          }
          case Cert.Delegatee.Vote vote -> {
            writer.writeArrayHeader(3).writeUInt(9);
            writeCredential(writer, delegation.stake());
            writeDRep(writer, vote.drep());
          }
          case Cert.Delegatee.StakeVote stakeAndVote -> {
            writer.writeArrayHeader(4).writeUInt(10);
            writeCredential(writer, delegation.stake());
            writer.writeBytes(stakeAndVote.poolId());
            writeDRep(writer, stakeAndVote.drep());
          }
        }
      }
      case Cert.RegDeleg registrationAndDelegation -> {
        switch (registrationAndDelegation.delegatee()) {
          case Cert.Delegatee.Stake stake -> {
            writer.writeArrayHeader(4).writeUInt(11);
            writeCredential(writer, registrationAndDelegation.stake());
            writer.writeBytes(stake.poolId()).writeUInt(registrationAndDelegation.deposit());
          }
          case Cert.Delegatee.Vote vote -> {
            writer.writeArrayHeader(4).writeUInt(12);
            writeCredential(writer, registrationAndDelegation.stake());
            writeDRep(writer, vote.drep());
            writer.writeUInt(registrationAndDelegation.deposit());
          }
          case Cert.Delegatee.StakeVote stakeAndVote -> {
            writer.writeArrayHeader(5).writeUInt(13);
            writeCredential(writer, registrationAndDelegation.stake());
            writer.writeBytes(stakeAndVote.poolId());
            writeDRep(writer, stakeAndVote.drep());
            writer.writeUInt(registrationAndDelegation.deposit());
          }
        }
      }
      case Cert.AuthHotCommittee authorization -> {
        writer.writeArrayHeader(3).writeUInt(14);
        writeCredential(writer, authorization.cold());
        writeCredential(writer, authorization.hot());
      }
      case Cert.ResignColdCommittee resignation -> {
        writer.writeArrayHeader(3).writeUInt(15);
        writeCredential(writer, resignation.cold());
        writer.writeNull();
      }
      case Cert.PoolRegister registration -> {
        writer
            .writeArrayHeader(10)
            .writeUInt(3)
            .writeBytes(registration.poolId())
            .writeBytes(registration.vrfKeyHash())
            .writeUInt(registration.pledge())
            .writeUInt(registration.cost());
        writeUnitInterval(writer, registration.margin());
        writer.writeBytes(registration.rewardAccount());
        writer.writeArrayHeader(registration.owners().size());
        registration.owners().forEach(writer::writeBytes);
        writer.writeArrayHeader(registration.relays().size());
        registration.relays().forEach(relay -> writeRelay(writer, relay));
        writePoolMetadata(writer, registration.metadata());
      }
      case Cert.PoolRetire retirement ->
          writer
              .writeArrayHeader(3)
              .writeUInt(4)
              .writeBytes(retirement.poolId())
              .writeUInt(retirement.epoch());
      case Cert.RegDRep registration -> {
        writer.writeArrayHeader(4).writeUInt(16);
        writeCredential(writer, registration.drep());
        writer.writeUInt(registration.deposit());
        registration
            .anchor()
            .ifPresentOrElse(anchor -> writeAnchor(writer, anchor), writer::writeNull);
      }
      case Cert.UnRegDRep unregistration -> {
        writer.writeArrayHeader(3).writeUInt(17);
        writeCredential(writer, unregistration.drep());
        writer.writeUInt(unregistration.refund());
      }
      default ->
          throw new IllegalArgumentException(
              "unsupported certificate fixture: " + cert.getClass().getName());
    }
  }

  private static void writeCredential(CborWriter writer, Credential credential) {
    writer
        .writeArrayHeader(2)
        .writeUInt(credential.isScript() ? 1 : 0)
        .writeBytes(credential.hash());
  }

  private static void writeDRep(CborWriter writer, Cert.DRep drep) {
    switch (drep) {
      case Cert.DRep.Cred credentialed -> {
        writer.writeArrayHeader(2);
        writeCredentialTypeAndHash(writer, credentialed.credential());
      }
      case Cert.DRep.AlwaysAbstain ignored -> writer.writeArrayHeader(1).writeUInt(2);
      case Cert.DRep.AlwaysNoConfidence ignored -> writer.writeArrayHeader(1).writeUInt(3);
    }
  }

  private static void writeCredentialTypeAndHash(CborWriter writer, Credential credential) {
    writer.writeUInt(credential.isScript() ? 1 : 0).writeBytes(credential.hash());
  }

  private static void writeUnitInterval(CborWriter writer, double value) {
    BigDecimal decimal = BigDecimal.valueOf(value).stripTrailingZeros();
    BigInteger numerator = decimal.unscaledValue();
    int scale = decimal.scale();
    BigInteger denominator = BigInteger.ONE;
    if (scale > 0) {
      denominator = BigInteger.TEN.pow(scale);
    } else if (scale < 0) {
      numerator = numerator.multiply(BigInteger.TEN.pow(-scale));
    }
    writer.writeTag(30).writeArrayHeader(2).writeInteger(numerator).writeInteger(denominator);
  }

  private static void writePoolMetadata(CborWriter writer, Cert.PoolRegister.MetadataRef metadata) {
    if (metadata == null) {
      writer.writeNull();
      return;
    }
    writer.writeArrayHeader(2).writeText(metadata.url()).writeBytes(metadata.hash());
  }

  private static void writeAnchor(CborWriter writer, Cert.Anchor anchor) {
    writer.writeArrayHeader(2).writeText(anchor.url()).writeBytes(anchor.hash());
  }

  private static void writeRelay(CborWriter writer, String relay) {
    int colon = relay.lastIndexOf(':');
    if (colon > 0 && colon < relay.length() - 1 && isDecimal(relay.substring(colon + 1))) {
      String host = relay.substring(0, colon);
      long port = Long.parseLong(relay.substring(colon + 1));
      byte[] ipv4 = ipv4(host);
      if (ipv4 != null) {
        writer.writeArrayHeader(4).writeUInt(0).writeUInt(port).writeBytes(ipv4).writeNull();
      } else {
        writer.writeArrayHeader(3).writeUInt(1).writeUInt(port).writeText(host);
      }
      return;
    }
    writer.writeArrayHeader(2).writeUInt(2).writeText(relay);
  }

  private static boolean isDecimal(String value) {
    return !value.isEmpty() && value.chars().allMatch(Character::isDigit);
  }

  private static byte[] ipv4(String host) {
    String[] parts = host.split("\\.", -1);
    if (parts.length != 4) {
      return null;
    }
    byte[] address = new byte[4];
    for (int i = 0; i < parts.length; i++) {
      if (!isDecimal(parts[i])) {
        return null;
      }
      int octet = Integer.parseInt(parts[i]);
      if (octet > 255) {
        return null;
      }
      address[i] = (byte) octet;
    }
    return address;
  }

  // ---- CIP-25 (label 721) auxiliary-data builders ----------------------------------------------

  /**
   * Alonzo+ (#6.259) auxiliary data carrying a CIP-25 v2 (byte-string keys) label-721 map for
   * {@code id -> {name, image}} — the minimal fixture the AssetMetadataProjection tests use.
   */
  public static byte[] aux721(AssetId id, String name, String image) {
    Map<String, Object> props = new LinkedHashMap<>();
    props.put("name", name);
    props.put("image", image);
    return aux721(id, props, false);
  }

  /**
   * Alonzo+ (#6.259) auxiliary data carrying a CIP-25 label-721 map for one asset with the given
   * properties. Values may be {@link String} (text), {@link List} (a chunked / array metadatum),
   * {@link BigInteger} (e.g. {@code decimals}) or nested {@link Map} (e.g. a {@code files} entry).
   * {@code hexKeys=true} writes v1 (hex-text) policy/asset keys; {@code false} writes v2
   * (byte-string) keys.
   */
  public static byte[] aux721(AssetId id, Map<String, Object> props, boolean hexKeys) {
    CborWriter w =
        new CborWriter()
            .writeTag(259)
            .writeMapHeader(1)
            .writeUInt(0) // key 0 => transaction metadata
            .writeMapHeader(1)
            .writeUInt(721) // CIP-25 label
            .writeMapHeader(1);
    writeKey(w, id.policyId(), hexKeys);
    w.writeMapHeader(1);
    writeKey(w, id.assetName(), hexKeys);
    w.writeMapHeader(props.size());
    for (Map.Entry<String, Object> e : props.entrySet()) {
      w.writeText(e.getKey());
      writeMetadatum(w, e.getValue());
    }
    return w.toByteArray();
  }

  private static void writeKey(CborWriter w, byte[] raw, boolean hexKeys) {
    if (hexKeys) {
      w.writeText(java.util.HexFormat.of().formatHex(raw)); // v1: hex-text, Cip25.toBytes decodes
    } else {
      w.writeBytes(raw); // v2: raw byte string
    }
  }

  private static void writeMetadatum(CborWriter w, Object v) {
    switch (v) {
      case String s -> w.writeText(s);
      case BigInteger b -> w.writeInteger(b);
      case List<?> list -> {
        w.writeArrayHeader(list.size());
        for (Object o : list) {
          writeMetadatum(w, o);
        }
      }
      case Map<?, ?> m -> {
        w.writeMapHeader(m.size());
        for (Map.Entry<?, ?> en : m.entrySet()) {
          writeMetadatum(w, en.getKey());
          writeMetadatum(w, en.getValue());
        }
      }
      default -> throw new IllegalArgumentException("unsupported metadatum: " + v);
    }
  }

  // ---- Dijkstra (Leios) ranking-block builders -------------------------------------------------
  //
  // A Dijkstra arm-8 ranking block is [8, [praos_header, tx_bodies, tx_witness_sets,
  // auxiliary_data_set, invalid_transactions, leios_seg0, leios_seg1]] — the four Conway segwit
  // body segments plus two trailing Leios StrictMaybe segments. The body hash the header commits
  // to is Blake2b256(‖ Blake2b256(segᵢ)) over ALL SIX segments. These builders synthesize a
  // BlockView directly (via the public constructor) so the ingest decode can be exercised without
  // a live relay — Conway txs in segments 0–3, neutral Leios segments in 4–5.

  /** CBOR {@code null} (0xf6) — the absent value of a Leios StrictMaybe body segment. */
  public static final byte[] CBOR_NULL = {(byte) 0xf6};

  /**
   * Build the four Conway segwit body segments for a single ada-only output transaction, returning
   * real, decodable CBOR. {@code feeFill} seeds the input tx-id so distinct calls produce distinct
   * txs. The address is the 57-byte base address used elsewhere in these fixtures so the output is
   * indexed by address/credential exactly as a Conway block's would be.
   */
  public static List<byte[]> conwaySegmentsOneOutput(int inputTxidFill, byte[] address, long coin) {
    // tx_body = { 0: set<input>, 1: [output], 2: fee } — the minimal Conway body shape.
    byte[] body =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0) // 0 inputs
            .writeTag(258) // set tag
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(txId(inputTxidFill))
            .writeUInt(0)
            .writeUInt(1) // 1 outputs
            .writeArrayHeader(1)
            .writeArrayHeader(2) // [address, coin]
            .writeBytes(address)
            .writeUInt(coin)
            .writeUInt(2) // 2 fee
            .writeUInt(170_000)
            .toByteArray();
    byte[] wits = new CborWriter().writeMapHeader(0).toByteArray(); // empty witness set
    return List.of(
        new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray(), // tx_bodies
        new CborWriter().writeArrayHeader(1).writeEncoded(wits).toByteArray(), // tx_witness_sets
        new CborWriter().writeMapHeader(0).toByteArray(), // auxiliary_data_set
        new CborWriter().writeArrayHeader(0).toByteArray()); // invalid_transactions
  }

  /** The four empty Conway segwit segments (a block carrying no transactions). */
  public static List<byte[]> emptyConwaySegments() {
    return List.of(
        new CborWriter().writeArrayHeader(0).toByteArray(), // tx_bodies
        new CborWriter().writeArrayHeader(0).toByteArray(), // tx_witness_sets
        new CborWriter().writeMapHeader(0).toByteArray(), // auxiliary_data_set
        new CborWriter().writeArrayHeader(0).toByteArray()); // invalid_transactions
  }

  /** Blake2b256(‖ Blake2b256(segᵢ)) — the {@code block_body_hash} a header commits to. */
  public static byte[] bodyHashOf(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    int off = 0;
    for (byte[] seg : segments) {
      System.arraycopy(Blake2b.hash256(seg), 0, concat, off, 32);
      off += 32;
    }
    return Blake2b.hash256(concat);
  }

  /**
   * A synthetic Dijkstra arm-8 {@link BlockView} with the given Conway body segments (0–3) and the
   * two Leios segments (4–5), and a header whose {@code block_body_hash} matches the segments — so
   * the ingest body-hash guard passes. The header is a positionally-valid Praos header carrying
   * {@code blockNo}/{@code slot} and the computed body hash; the other fields are filler (the index
   * reads only the body and the point).
   */
  public static BlockView dijkstraView(
      long slot,
      long blockNo,
      int hashFill,
      List<byte[]> conwaySegs,
      byte[] leios0,
      byte[] leios1) {
    List<byte[]> segments = new ArrayList<>(conwaySegs);
    segments.add(leios0);
    segments.add(leios1);
    return dijkstraViewWithBodyHash(slot, blockNo, hashFill, segments, bodyHashOf(segments));
  }

  /**
   * As {@link #dijkstraView} but with an explicit {@code bodyHash} — pass a hash that does NOT
   * match the segments to exercise the body-hash-mismatch guard (the block must be skipped, not
   * indexed). {@code segments} is the full six-segment list (four Conway + two Leios).
   */
  public static BlockView dijkstraViewWithBodyHash(
      long slot, long blockNo, int hashFill, List<byte[]> segments, byte[] bodyHash) {
    BlockHeader header =
        new BlockHeader(
            Era.DIJKSTRA.telescopeIndex(),
            blockNo,
            slot,
            hash32(0x00), // prev_hash (filler)
            hash28(0x00), // issuer vkey hash (filler)
            hash32(0x00), // vrf output (filler)
            0L, // body size (filler)
            bodyHash,
            0L, // opcert counter
            12L, // protocol major (Dijkstra)
            0L, // protocol minor
            new byte[] {(byte) 0xf6}); // rawHeader (filler — the index does not hash it)
    return new BlockView(
        Era.DIJKSTRA.blockArm(), header, header.rawHeader(), segments, new byte[] {(byte) 0xf6});
  }
}
