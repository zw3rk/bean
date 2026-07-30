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
package com.zw3rk.bean.index.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.index.AccountingProviderTestFixture;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody.BlockTransaction;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Regression for task #24: the public provider preserves the vote half of a combined {@code
 * stake_vote_reg_deleg} certificate and attributes the frozen stake to its DRep.
 */
final class Regression_24_DrepVotingPower {

  private static final long EPOCH_SLOTS = 86_400L;

  private static LedgerAccountingProjection conwayAccounting() {
    LedgerAccountingProjection accounting = AccountingProviderTestFixture.accounting();
    int[] majors = {2, 3, 4, 5, 7, 9};
    for (int index = 0; index < majors.length; index++) {
      accounting.apply(
          new IngestBlock(
              Fixtures.point((index + 1L) * EPOCH_SLOTS, 0x40 + index),
              index,
              List.of(),
              majors[index],
              0));
    }
    return accounting;
  }

  private static IngestBlock emptyBlock(long slot, int hash, long blockNo) {
    return new IngestBlock(Fixtures.point(slot, hash), blockNo, List.of(), 9, 0);
  }

  private static BlockTransaction stakeVoteRegistration(
      byte[] staker, byte[] drep, byte[] pool, long coin) {
    byte[] address = Fixtures.baseAddress(0x11, 0x01);
    System.arraycopy(staker, 0, address, 29, staker.length);
    CborWriter body =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(address)
            .writeUInt(1)
            .writeUInt(coin)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(4)
            .writeArrayHeader(2);
    body.writeArrayHeader(4).writeUInt(16).writeArrayHeader(2).writeUInt(0).writeBytes(drep);
    body.writeUInt(0).writeNull();
    body.writeArrayHeader(5).writeUInt(13).writeArrayHeader(2).writeUInt(0).writeBytes(staker);
    body.writeBytes(pool).writeArrayHeader(2).writeUInt(0).writeBytes(drep).writeUInt(0);
    byte[] cbor = body.toByteArray();
    return new BlockTransaction(
        ConwayTx.decodeBody(cbor), cbor, Fixtures.emptyWits(), new byte[0], null, true);
  }

  @Test
  void stakeVoteDelegationAttributesFrozenStakeThroughTheProviderFacade() {
    byte[] drep = Fixtures.hash28(0xA0);
    byte[] staker = Fixtures.hash28(0x01);
    byte[] pool = Fixtures.hash28(0x0B);
    LedgerAccountingProjection accounting = conwayAccounting();
    accounting.apply(
        new IngestBlock(
            Fixtures.point(6L * EPOCH_SLOTS + 1L, 0x51),
            6,
            List.of(stakeVoteRegistration(staker, drep, pool, 42_000_000L)),
            9,
            0));
    accounting.apply(emptyBlock(7L * EPOCH_SLOTS, 0x52, 7));
    accounting.apply(emptyBlock(8L * EPOCH_SLOTS, 0x53, 8));

    assertEquals(
        OptionalLong.of(42_000_000L), accounting.drepVotingPower(new Credential(false, drep)));
  }
}
