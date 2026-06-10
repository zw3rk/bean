package com.zw3rk.bean.storage;

import static org.junit.jupiter.api.Assertions.*;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class MmappedUtxoTest {

  @Test void putGetCompact(@TempDir Path tmpDir) throws Exception {
    var file = tmpDir.resolve("utxo.dat");
    var utxo = new MmappedUtxo(file, 1000);

    var a = input(0x0A);
    var b = input(0x0B);
    var c = input(0x0C);

    utxo.put(a, entry(100));
    utxo.put(b, entry(200));
    utxo.put(c, entry(300));
    utxo.compact();

    assertEquals(3, utxo.size());
    assertEquals(100, utxo.get(a).coin());
    assertEquals(200, utxo.get(b).coin());
    assertEquals(300, utxo.get(c).coin());
    assertNull(utxo.get(input(0xFF)));
  }

  @Test void removeAndCompact(@TempDir Path tmpDir) throws Exception {
    var file = tmpDir.resolve("utxo.dat");
    var utxo = new MmappedUtxo(file, 1000);

    var a = input(0x01);
    var b = input(0x02);
    utxo.put(a, entry(10));
    utxo.put(b, entry(20));
    utxo.compact();
    assertEquals(2, utxo.size());

    utxo.remove(a);
    utxo.compact();
    assertEquals(1, utxo.size());
    assertNull(utxo.get(a));
    assertEquals(20, utxo.get(b).coin());
  }

  @Test void createLedgerDb(@TempDir Path tmpDir) throws Exception {
    var file = tmpDir.resolve("utxo.dat");
    var start = new LedgerPoint(0, new byte[32]);
    var db = MmappedUtxo.createLedgerDb(file, 1000, start, 10);
    assertEquals(0, db.utxoSize());
    assertEquals(start, db.tip());
  }

  private static Transaction.Input input(int n) {
    byte[] txId = new byte[32];
    txId[31] = (byte) n;
    return new Transaction.Input(txId, 0);
  }

  private static UtxoEntry entry(long coin) {
    return new UtxoEntry(coin, Credential.keyHash(new byte[28]), MultiAsset.EMPTY);
  }
}
