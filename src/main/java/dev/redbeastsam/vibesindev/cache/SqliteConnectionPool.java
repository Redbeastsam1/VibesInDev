package dev.redbeastsam.vibesindev.cache;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Objects;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * Lightweight thread-safe SQLite connection pool that returns {@link Connection} proxies which
 * configure SQLite pragmas on creation and auto-rollback/return to the pool on {@code close()}.
 */
public final class SqliteConnectionPool implements AutoCloseable {
  public static final int MAX_POOL_SIZE = 4;

  private final String dbUrl;
  private final ConcurrentLinkedDeque<Connection> connectionPool = new ConcurrentLinkedDeque<>();
  private volatile boolean poolClosed = false;

  public SqliteConnectionPool(String dbUrl) {
    this.dbUrl = Objects.requireNonNull(dbUrl, "dbUrl");
    if (dbUrl.isBlank()) {
      throw new IllegalArgumentException("dbUrl cannot be blank");
    }
  }

  public Connection getConnection() throws SQLException {
    Connection physical = null;
    while (!poolClosed) {
      Connection candidate = connectionPool.pollFirst();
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

    if (physical == null) {
      physical = DriverManager.getConnection(dbUrl);
      try (Statement pragmaStmt = physical.createStatement()) {
        pragmaStmt.execute("PRAGMA busy_timeout = 5000;");
        pragmaStmt.execute("PRAGMA foreign_keys = ON;");
      } catch (SQLException ignored) {
      }
    }

    final Connection rawConn = physical;
    final boolean[] returned = {false};

    return (Connection)
        Proxy.newProxyInstance(
            Connection.class.getClassLoader(),
            new Class<?>[] {Connection.class},
            (proxy, method, args) -> {
              String name = method.getName();
              if ("close".equals(name) && (args == null || args.length == 0)) {
                if (!returned[0]) {
                  returned[0] = true;
                  if (!poolClosed && connectionPool.size() < MAX_POOL_SIZE) {
                    try {
                      if (!rawConn.isClosed()) {
                        if (!rawConn.getAutoCommit()) {
                          rawConn.rollback();
                          rawConn.setAutoCommit(true);
                        }
                        connectionPool.offerFirst(rawConn);
                        if (poolClosed) {
                          drainPool();
                        }
                        return null;
                      }
                    } catch (SQLException ignored) {
                    }
                  }
                  rawConn.close();
                }
                return null;
              }
              if ("isClosed".equals(name) && (args == null || args.length == 0)) {
                return returned[0] || rawConn.isClosed();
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
    poolClosed = true;
    drainPool();
  }

  int pooledCount() {
    return connectionPool.size();
  }

  boolean isClosed() {
    return poolClosed;
  }

  private void drainPool() {
    Connection conn;
    while ((conn = connectionPool.pollFirst()) != null) {
      try {
        if (!conn.isClosed()) {
          conn.close();
        }
      } catch (SQLException ignored) {
      }
    }
  }
}
