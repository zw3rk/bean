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

import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * The {@code AsItem} value of a {@code PlutusPurpose} for a {@code MissingRedeemers} failure
 * (CN89/CN103): the item the redeemer's pointer names, as the reference's {@code EncCBOR} writes
 * it ({@code Conway/Scripts.hs}, {@code Conway/Rules/Utxow.hs:89,:248}).
 *
 * <ul>
 *   <li>1 {@code Minting}: the policy id, a byte string;
 *   <li>2 {@code Certifying}: the {@code TxCert}, re-encoded from the parsed certificate;
 *   <li>3 {@code Rewarding}: the 29-byte reward account, a byte string;
 *   <li>4 {@code Voting}: the {@code Voter}, {@code [tag, hash]};
 *   <li>5 {@code Proposing}: the {@code ProposalProcedure}, re-encoded from the parsed proposal;
 *   <li>6 {@code Guarding} (Dijkstra): the guard {@code Credential}, {@code [kind, hash]}.
 * </ul>
 *
 * A spending item is the {@code TxIn}, kept as a typed input by the failure record, so it has no
 * entry here.
 */
final class PlutusPurposeItems {

  private PlutusPurposeItems() {}

  /**
   * The failure entry for the missing redeemer of {@code (tag, index)}, whose script is {@code
   * scriptHash} and whose spent input (spending only) is {@code input}.
   */
  static ConwayApplyTxErr.SpendRedeemer missing(
      Transaction tx,
      WitnessSet.Redeemer.Tag tag,
      int index,
      byte[] scriptHash,
      Transaction.Input input) {
    if (tag == WitnessSet.Redeemer.Tag.SPEND) {
      return new ConwayApplyTxErr.SpendRedeemer(input, scriptHash);
    }
    byte[] item = item(tx, tag, index, scriptHash);
    return ConwayApplyTxErr.SpendRedeemer.ofItem(tag.ordinal(), item, scriptHash);
  }

  private static byte[] item(Transaction tx, WitnessSet.Redeemer.Tag tag, int index, byte[] hash) {
    CborWriter w = new CborWriter();
    switch (tag) {
      case MINT -> w.writeBytes(hash);
      case REWARD -> w.writeBytes(rewardAccount(tx, hash));
      case VOTE -> {
        Governance.Voter voter = ScriptContextBuilder.sortedVoters(tx).get(index);
        w.writeArrayHeader(2).writeUInt(voter.role().ordinal()).writeBytes(voter.hash());
      }
      case CERT -> writeCert(w, tx.certificates().certs().get(index));
      case PROPOSE -> writeProposal(w, tx.governanceProposals().get(index));
      default -> w.writeArrayHeader(2).writeUInt(1).writeBytes(hash); // GUARD: script credential
    }
    return w.toByteArray();
  }

  /** The withdrawal's 29-byte account whose credential is the script {@code hash}. */
  private static byte[] rewardAccount(Transaction tx, byte[] hash) {
    for (Transaction.Withdrawal w : tx.withdrawalEntries()) {
      byte[] account = w.rewardAccount();
      if (account.length == 29
          && (account[0] & 0x10) != 0
          && Arrays.equals(account, 1, 29, hash, 0, hash.length)) {
        return account;
      }
    }
    byte[] synthetic = new byte[29];
    synthetic[0] = (byte) (0xF0 | (tx.networkId() & 0x0F));
    System.arraycopy(hash, 0, synthetic, 1, Math.min(28, hash.length));
    return synthetic;
  }

  private static void writeCredential(CborWriter w, Credential c) {
    w.writeArrayHeader(2).writeUInt(c.isScript() ? 1 : 0).writeBytes(c.hash());
  }

  private static void writeDRep(CborWriter w, Cert.DRep drep) {
    switch (drep) {
      case Cert.DRep.Cred c -> {
        w.writeArrayHeader(2).writeUInt(0);
        writeCredential(w, c.credential());
      }
      case Cert.DRep.AlwaysAbstain ignored -> w.writeArrayHeader(1).writeUInt(1);
      case Cert.DRep.AlwaysNoConfidence ignored -> w.writeArrayHeader(1).writeUInt(2);
    }
  }

  private static void writeAnchor(CborWriter w, Optional<Cert.Anchor> anchor) {
    if (anchor.isPresent()) {
      w.writeEncoded(anchor.get().toCbor());
    } else {
      w.writeNull();
    }
  }

  /**
   * A Conway {@code TxCert} (the certificate kinds that can need a script; the others never reach
   * a {@code Certifying} purpose).
   */
  private static void writeCert(CborWriter w, Cert cert) {
    switch (cert) {
      case Cert.RegStaking r -> {
        if (r.deposit().isPresent()) {
          w.writeArrayHeader(3).writeUInt(7);
          writeCredential(w, r.stake());
          w.writeUInt(r.deposit().getAsLong());
        } else {
          w.writeArrayHeader(2).writeUInt(0);
          writeCredential(w, r.stake());
        }
      }
      case Cert.UnRegStaking u -> {
        if (u.refund().isPresent()) {
          w.writeArrayHeader(3).writeUInt(8);
          writeCredential(w, u.stake());
          w.writeUInt(u.refund().getAsLong());
        } else {
          w.writeArrayHeader(2).writeUInt(1);
          writeCredential(w, u.stake());
        }
      }
      case Cert.DelegStaking d -> writeDelegation(w, d.stake(), d.delegatee(), 2, 9, 10, -1);
      case Cert.RegDeleg d ->
          writeDelegation(w, d.stake(), d.delegatee(), 11, 12, 13, d.deposit());
      case Cert.RegDRep r -> {
        w.writeArrayHeader(4).writeUInt(16);
        writeCredential(w, r.drep());
        w.writeUInt(r.deposit());
        writeAnchor(w, r.anchor());
      }
      case Cert.UpdateDRep u -> {
        w.writeArrayHeader(3).writeUInt(18);
        writeCredential(w, u.drep());
        writeAnchor(w, u.anchor());
      }
      case Cert.UnRegDRep u -> {
        w.writeArrayHeader(3).writeUInt(17);
        writeCredential(w, u.drep());
        w.writeUInt(u.refund());
      }
      case Cert.AuthHotCommittee a -> {
        w.writeArrayHeader(3).writeUInt(14);
        writeCredential(w, a.cold());
        writeCredential(w, a.hot());
      }
      case Cert.ResignColdCommittee r -> {
        w.writeArrayHeader(3).writeUInt(15);
        writeCredential(w, r.cold());
        writeAnchor(w, r.anchor());
      }
      default -> w.writeNull(); // never a Certifying script purpose
    }
  }

  /** A stake delegation, plain ({@code deposit < 0}) or registering ({@code deposit >= 0}). */
  private static void writeDelegation(
      CborWriter w,
      Credential stake,
      Cert.Delegatee delegatee,
      int stakeTag,
      int voteTag,
      int stakeVoteTag,
      long deposit) {
    boolean withDeposit = deposit >= 0;
    int extra = withDeposit ? 1 : 0;
    switch (delegatee) {
      case Cert.Delegatee.Stake s -> {
        w.writeArrayHeader(3 + extra).writeUInt(stakeTag);
        writeCredential(w, stake);
        w.writeBytes(s.poolId());
      }
      case Cert.Delegatee.Vote v -> {
        w.writeArrayHeader(3 + extra).writeUInt(voteTag);
        writeCredential(w, stake);
        writeDRep(w, v.drep());
      }
      case Cert.Delegatee.StakeVote sv -> {
        w.writeArrayHeader(4 + extra).writeUInt(stakeVoteTag);
        writeCredential(w, stake);
        w.writeBytes(sv.poolId());
        writeDRep(w, sv.drep());
      }
    }
    if (withDeposit) {
      w.writeUInt(deposit);
    }
  }

  /** A {@code ProposalProcedure} {@code [deposit, returnAccount, govAction, anchor]}. */
  private static void writeProposal(CborWriter w, Governance.ProposalProcedure p) {
    w.writeArrayHeader(4).writeUInt(p.deposit()).writeBytes(p.rewardAccount());
    switch (p.action()) {
      case Governance.GovAction.ParameterChange c -> {
        w.writeArrayHeader(4).writeUInt(0);
        writePrev(w, c.prevActionId());
        w.writeEncoded(c.protocolParamUpdate());
        writeGuardrail(w, c.guardrailScriptHash());
      }
      case Governance.GovAction.TreasuryWithdrawals t -> {
        w.writeArrayHeader(3).writeUInt(2);
        List<byte[]> accounts = t.rewardAccounts();
        w.writeMapHeader(accounts.size());
        for (int i = 0; i < accounts.size(); i++) {
          w.writeBytes(accounts.get(i));
          w.writeUInt(i < t.coins().size() ? t.coins().get(i) : 0);
        }
        writeGuardrail(w, t.guardrailScriptHash());
      }
      default -> w.writeNull(); // only these two actions carry a guardrails script
    }
    writeAnchor(w, p.anchor());
  }

  private static void writePrev(CborWriter w, Optional<Governance.GovActionId> prev) {
    if (prev.isPresent()) {
      w.writeArrayHeader(2).writeBytes(prev.get().txId()).writeUInt(prev.get().index());
    } else {
      w.writeNull();
    }
  }

  private static void writeGuardrail(CborWriter w, Optional<byte[]> hash) {
    if (hash.isPresent()) {
      w.writeBytes(hash.get());
    } else {
      w.writeNull();
    }
  }
}
