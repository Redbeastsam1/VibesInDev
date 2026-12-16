package dev.redbeastsam.vibesindev.cache;

import static org.junit.jupiter.api.Assertions.*;

import java.nio.file.Path;
import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

public class SqliteConnectionPoolTest {

  @Test
  void closedHandleCannotOperateOnReusedConnection(@TempDir Path tempDir) throws Exception {
    try (SqliteConnectionPool pool = new SqliteConnectionPool(sqliteUrl(tempDir, "handles.db"))) {
      Connection old = pool.getConnection();
      old.close();
      try (Connection current = pool.getConnection()) {
        assertThrows(SQLException.class, old::createStatement);
        assertFalse(current.isClosed());
      }
    }
  }

  @Test
  void uncheckedFailureRollsBackTransaction(@TempDir Path tempDir) throws Exception {
    try (SqliteConnectionPool pool = new SqliteConnectionPool(sqliteUrl(tempDir, "rollback.db"));
        Connection conn = pool.getConnection();
        Statement stmt = conn.createStatement()) {
      stmt.execute("CREATE TABLE items (id INTEGER)");
      assertThrows(IllegalStateException.class, () -> SqliteConnectionPool.inTransaction(conn, c -> {
        try (Statement insert = c.createStatement()) {
          insert.execute("INSERT INTO items VALUES (1)");
        }
        throw new IllegalStateException("failure");
      }));
      try (ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM items")) {
        assertTrue(rs.next());
        assertEquals(0, rs.getInt(1));
      }
    }
  }

  private static String sqliteUrl(Path tempDir, String fileName) {
    return "jdbc:sqlite:" + tempDir.resolve(fileName).toAbsolutePath();
  }

  @Test
  void reusesConnectionsUpToMaxPoolSize(@TempDir Path tempDir) throws Exception {
    Class.forName("org.sqlite.JDBC");
    try (SqliteConnectionPool pool = new SqliteConnectionPool(sqliteUrl(tempDir, "reuse.db"))) {
      assertEquals(0, pool.pooledCount());

      Connection raw1;
      try (Connection c1 = pool.getConnection()) {
        raw1 = c1.unwrap(Connection.class);
        try (Statement stmt = c1.createStatement()) {
          stmt.execute("CREATE TEMP TABLE reuse_probe (id INTEGER)");
        }
        assertFalse(c1.isClosed());
      }
      assertEquals(1, pool.pooledCount());
      assertFalse(raw1.isClosed());

      try (Connection c2 = pool.getConnection()) {
        assertEquals(0, pool.pooledCount());
        assertSame(raw1, c2.unwrap(Connection.class));
        try (Statement stmt = c2.createStatement();
            ResultSet rs =
                stmt.executeQuery(
                    "SELECT name FROM sqlite_temp_master WHERE type = 'table' AND name ="
                        + " 'reuse_probe'")) {
          assertTrue(rs.next(), "Reused physical connection should retain temp table");
        }
      }
      assertEquals(1, pool.pooledCount());

      int totalOpened = SqliteConnectionPool.MAX_POOL_SIZE + 1;
      List<Connection> openProxies = new ArrayList<>(totalOpened);
      List<Connection> physicals = new ArrayList<>(totalOpened);
      for (int i = 0; i < totalOpened; i++) {
        Connection conn = pool.getConnection();
        openProxies.add(conn);
        physicals.add(conn.unwrap(Connection.class));
      }
      assertEquals(0, pool.pooledCount());

      for (Connection conn : openProxies) {
        conn.close();
        assertTrue(conn.isClosed());
      }

      assertEquals(SqliteConnectionPool.MAX_POOL_SIZE, pool.pooledCount());

      long openPhysicalCount = 0;
      long closedPhysicalCount = 0;
      for (Connection phys : physicals) {
        if (phys.isClosed()) {
          closedPhysicalCount++;
        } else {
          openPhysicalCount++;
        }
      }
      assertEquals(SqliteConnectionPool.MAX_POOL_SIZE, openPhysicalCount);
      assertEquals(1, closedPhysicalCount);
    }
  }

  @Test
  void enablesForeignKeysAndBusyTimeoutAndAutoRollbacksOnClose(@TempDir Path tempDir)
      throws Exception {
    Class.forName("org.sqlite.JDBC");
    try (SqliteConnectionPool pool = new SqliteConnectionPool(sqliteUrl(tempDir, "pragmas.db"))) {
      try (Connection conn = pool.getConnection();
          Statement stmt = conn.createStatement()) {
        try (ResultSet fkRs = stmt.executeQuery("PRAGMA foreign_keys;")) {
          assertTrue(fkRs.next());
          assertEquals(1, fkRs.getInt(1));
        }
        try (ResultSet busyRs = stmt.executeQuery("PRAGMA busy_timeout;")) {
          assertTrue(busyRs.next());
          assertEquals(5000, busyRs.getInt(1));
        }

        stmt.execute("CREATE TABLE parent (id INTEGER PRIMARY KEY)");
        stmt.execute(
            "CREATE TABLE child (id INTEGER PRIMARY KEY, pid INTEGER NOT NULL,"
                + " FOREIGN KEY (pid) REFERENCES parent(id))");
        assertThrows(
            SQLException.class,
            () -> stmt.execute("INSERT INTO child (id, pid) VALUES (1, 999)"));
      }

      // Verify uncommitted transaction rolls back and autoCommit resets when returned to pool
      try (Connection conn = pool.getConnection()) {
        conn.setAutoCommit(false);
        try (Statement stmt = conn.createStatement()) {
          stmt.execute("INSERT INTO parent (id) VALUES (42)");
        }
      }

      try (Connection conn = pool.getConnection();
          Statement stmt = conn.createStatement();
          ResultSet rs = stmt.executeQuery("SELECT COUNT(*) FROM parent")) {
        assertTrue(conn.getAutoCommit());
        assertTrue(rs.next());
        assertEquals(0, rs.getInt(1));
      }
    }
  }

  @Test
  void shutdownClosesAllPooledAndInFlightConnections(@TempDir Path tempDir) throws Exception {
    Class.forName("org.sqlite.JDBC");
    SqliteConnectionPool pool = new SqliteConnectionPool(sqliteUrl(tempDir, "shutdown.db"));

    List<Connection> openProxies = new ArrayList<>();
    List<Connection> pooledPhysicals = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      Connection conn = pool.getConnection();
      openProxies.add(conn);
      pooledPhysicals.add(conn.unwrap(Connection.class));
    }
    for (Connection conn : openProxies) {
      conn.close();
    }
    assertEquals(3, pool.pooledCount());
    for (Connection phys : pooledPhysicals) {
      assertFalse(phys.isClosed());
    }

    Connection inFlight = pool.getConnection();
    Connection inFlightPhysical = inFlight.unwrap(Connection.class);
    assertEquals(2, pool.pooledCount());

    pool.shutdown();
    assertTrue(pool.isClosed());
    assertEquals(0, pool.pooledCount());

    for (Connection phys : pooledPhysicals) {
      if (phys != inFlightPhysical) {
        assertTrue(phys.isClosed(), "Pooled physical connection should be closed on shutdown");
      }
    }

    // Closing an in-flight connection after shutdown should close it rather than re-pool it
    inFlight.close();
    assertTrue(inFlight.isClosed());
    assertTrue(inFlightPhysical.isClosed());
    assertEquals(0, pool.pooledCount());
  }

  @Test
  void getConnectionThrowsAfterShutdown(@TempDir Path tempDir) throws Exception {
    Class.forName("org.sqlite.JDBC");
    SqliteConnectionPool pool = new SqliteConnectionPool(sqliteUrl(tempDir, "closed.db"));
    try (Connection conn = pool.getConnection()) {
      assertFalse(conn.isClosed());
    }

    pool.shutdown();
    assertTrue(pool.isClosed());

    SQLException ex = assertThrows(SQLException.class, pool::getConnection);
    assertTrue(ex.getMessage().contains("closed"));
  }

  @Test
  void respectsMaxPoolSizeUnderConcurrency(@TempDir Path tempDir) throws Exception {
    Class.forName("org.sqlite.JDBC");
    try (SqliteConnectionPool pool = new SqliteConnectionPool(sqliteUrl(tempDir, "concurrent.db"));
        ExecutorService executor = Executors.newFixedThreadPool(12)) {
      int threadCount = 12;
      CountDownLatch startLatch = new CountDownLatch(1);
      List<CompletableFuture<Void>> futures = new ArrayList<>(threadCount);
      for (int i = 0; i < threadCount; i++) {
        futures.add(
            CompletableFuture.runAsync(
                () -> {
                  try {
                    startLatch.await();
                    for (int iter = 0; iter < 10; iter++) {
                      try (Connection conn = pool.getConnection();
                          Statement stmt = conn.createStatement()) {
                        stmt.execute("SELECT 1");
                      }
                    }
                  } catch (Exception e) {
                    throw new RuntimeException(e);
                  }
                },
                executor));
      }

      startLatch.countDown();
      CompletableFuture.allOf(futures.toArray(new CompletableFuture<?>[0])).get(10, TimeUnit.SECONDS);
      assertTrue(
          pool.pooledCount() <= SqliteConnectionPool.MAX_POOL_SIZE,
          "Pooled count exceeded MAX_POOL_SIZE: " + pool.pooledCount());
    }
  }
}
