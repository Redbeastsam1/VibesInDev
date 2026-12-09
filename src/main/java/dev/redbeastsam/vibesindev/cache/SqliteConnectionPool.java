package dev.redbeastsam.vibesindev.cache;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;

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
      if (physical != null) {
        try {
          physical.close();
        } catch (SQLException ignored) {
        }
      }
      throw new SQLException("SQLite connection pool is closed");
    }

    if (physical == null) {
      physical = DriverManager.getConnection(dbUrl);
      if (poolClosed) {
        try {
          physical.close();
        } catch (SQLException ignored) {
        }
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
      try {
        if (!conn.isClosed()) {
          conn.close();
        }
      } catch (SQLException ignored) {
      }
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
}
