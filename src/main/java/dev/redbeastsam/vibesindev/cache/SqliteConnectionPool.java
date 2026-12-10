package dev.redbeastsam.vibesindev.cache;

import dev.redbeastsam.vibesindev.model.Track;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

/**
 * Lightweight thread-safe SQLite connection pool that returns {@link Connection} proxies which
 * configure SQLite pragmas on creation and auto-rollback/return to the pool on {@code close()}.
 */
public final class SqliteConnectionPool implements AutoCloseable {
  public static final int MAX_POOL_SIZE = 4;

  private final String dbUrl;
  private final Object poolLock = new Object();
  private final Deque<Connection> connectionPool = new ArrayDeque<>();
  private volatile boolean poolClosed = false;

  public SqliteConnectionPool(String dbUrl) {
    this.dbUrl = Objects.requireNonNull(dbUrl, "dbUrl");
    if (dbUrl.isBlank()) {
      throw new IllegalArgumentException("dbUrl cannot be blank");
    }
  }

  public Connection getConnection() throws SQLException {
    if (poolClosed) {
      throw new SQLException("SQLite connection pool is closed");
    }

    Connection physical = null;
    while (!poolClosed) {
      Connection candidate;
      synchronized (poolLock) {
        if (poolClosed) {
          break;
        }
        candidate = connectionPool.pollFirst();
      }
      if (candidate == null) {
        break;
      }
      try {
        if (!candidate.isClosed()) {
          physical = candidate;
          break;
        }
      } catch (SQLException ignored) {
        // Discard broken connection
      }
    }

    if (poolClosed) {
      closeQuietly(physical);
      throw new SQLException("SQLite connection pool is closed");
    }

    if (physical == null) {
      physical = DriverManager.getConnection(dbUrl);
      if (poolClosed) {
        closeQuietly(physical);
        throw new SQLException("SQLite connection pool is closed");
      }
      try (Statement pragmaStmt = physical.createStatement()) {
        pragmaStmt.execute("PRAGMA busy_timeout = 5000;");
        pragmaStmt.execute("PRAGMA foreign_keys = ON;");
      } catch (SQLException ignored) {
      }
    }

    final Connection rawConn = physical;
    final AtomicBoolean returned = new AtomicBoolean(false);

    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
              String name = method.getName();
              if ("close".equals(name) && (args == null || args.length == 0)) {
                if (returned.compareAndSet(false, true)) {
                  if (!poolClosed) {
                    try {
                      if (!rawConn.isClosed()) {
                        if (!rawConn.getAutoCommit()) {
                          rawConn.rollback();
                          rawConn.setAutoCommit(true);
                        }
                        boolean pooled = false;
                        synchronized (poolLock) {
                          if (!poolClosed && connectionPool.size() < MAX_POOL_SIZE) {
                            connectionPool.offerFirst(rawConn);
                            pooled = true;
                          }
                        }
                        if (pooled) {
                          return null;
                        }
                      }
                    } catch (SQLException ignored) {
                    }
                  }
                  rawConn.close();
                }
                return null;
              }
              if ("isClosed".equals(name) && (args == null || args.length == 0)) {
                return returned.get() || rawConn.isClosed();
              }
              try {
                return method.invoke(rawConn, args);
              } catch (InvocationTargetException ite) {
                throw ite.getCause();
              }
            });
  }

  @Override
  public void close() {
    shutdown();
  }

  public void shutdown() {
    List<Connection> toClose;
    synchronized (poolLock) {
      poolClosed = true;
      toClose = new ArrayList<>(connectionPool);
      connectionPool.clear();
    }
    for (Connection conn : toClose) {
      closeQuietly(conn);
    }
  }

  int pooledCount() {
    synchronized (poolLock) {
      return connectionPool.size();
    }
  }

  boolean isClosed() {
    return poolClosed;
  }

  @FunctionalInterface
  interface SqlConsumer<T> {
    void accept(T value) throws SQLException;
  }

  @FunctionalInterface
  interface SqlFunction<T, R> {
    R apply(T value) throws SQLException;
  }

  static void closeQuietly(Connection conn) {
    if (conn != null) {
      try {
        if (!conn.isClosed()) {
          conn.close();
        }
      } catch (SQLException ignored) {
      }
    }
  }

  static void logWarning(Logger logger, String message) {
    if (logger != null) {
      logger.warning(message);
    }
  }

  static Track readTrack(ResultSet rs) throws SQLException {
    return new Track(
        rs.getString("id"),
        rs.getString("title"),
        rs.getString("artist"),
        rs.getLong("duration"),
        rs.getString("source"));
  }

  static void inTransaction(Connection conn, SqlConsumer<Connection> work) throws SQLException {
    boolean oldAutoCommit = conn.getAutoCommit();
    conn.setAutoCommit(false);
    try {
      work.accept(conn);
      conn.commit();
    } catch (SQLException e) {
      try {
        conn.rollback();
      } catch (SQLException rollbackEx) {
        e.addSuppressed(rollbackEx);
      }
      throw e;
    } finally {
      try {
        conn.setAutoCommit(oldAutoCommit);
      } catch (SQLException ignored) {
      }
    }
  }

  void inTransaction(SqlConsumer<Connection> work) throws SQLException {
    try (Connection conn = getConnection()) {
      inTransaction(conn, work);
    }
  }

  int update(String sql, SqlConsumer<PreparedStatement> binder, Logger logger, String errorPrefix) {
    try (Connection conn = getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      if (binder != null) {
        binder.accept(ps);
      }
      return ps.executeUpdate();
    } catch (SQLException e) {
      if (!poolClosed && errorPrefix != null) {
        logWarning(logger, errorPrefix + ": " + e.getMessage());
      }
      return 0;
    }
  }

  <T> T query(
      String sql,
      SqlConsumer<PreparedStatement> binder,
      SqlFunction<ResultSet, T> reader,
      T fallback,
      Logger logger,
      String errorPrefix) {
    try (Connection conn = getConnection();
        PreparedStatement ps = conn.prepareStatement(sql)) {
      if (binder != null) {
        binder.accept(ps);
      }
      try (ResultSet rs = ps.executeQuery()) {
        return reader.apply(rs);
      }
    } catch (Exception e) {
      if (!poolClosed && errorPrefix != null) {
        logWarning(logger, errorPrefix + ": " + e.getMessage());
      }
      return fallback;
    }
  }

  <T> List<T> queryList(
      String sql,
      SqlConsumer<PreparedStatement> binder,
      SqlFunction<ResultSet, T> rowMapper,
      Logger logger,
      String errorPrefix) {
    return query(
        sql,
        binder,
        rs -> {
          List<T> list = new ArrayList<>();
          while (rs.next()) {
            T item = rowMapper.apply(rs);
            if (item != null) {
              list.add(item);
            }
          }
          return list;
        },
        new ArrayList<>(),
        logger,
        errorPrefix);
  }
}
