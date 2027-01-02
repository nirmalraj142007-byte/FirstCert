package firstcert.app.pipeline;

import com.google.errorprone.annotations.concurrent.GuardedBy;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * A cable to the real PostgreSQL that can be cut, or go silent, at chosen moments around a COMMIT.
 * It only passes bytes on; the driver must send every COMMIT as text ({@code prepareThreshold=0}).
 */
public final class DbProxy implements AutoCloseable {
  /** What happens to a COMMIT. */
  public enum Cut {
    NONE,
    /** The server never sees it and rolls back. */
    BEFORE,
    /** The server has stored everything, but its answer never arrives. */
    AFTER,
    /**
     * Like {@link #BEFORE}, but nobody is told: the connection stays open and says nothing more.
     */
    SILENT_BEFORE,
    /** Like {@link #AFTER}, but the connection stays open and says nothing more. */
    SILENT_AFTER
  }

  private static final byte[] COMMIT = "COMMIT\0".getBytes(StandardCharsets.US_ASCII);

  private final ServerSocket listener;
  private final String host;
  private final int port;
  private final AtomicInteger cuts = new AtomicInteger();
  private volatile Supplier<Cut> plan = () -> Cut.NONE;
  private volatile Runnable afterStored = () -> {};
  private final Set<Connection> open = ConcurrentHashMap.newKeySet();

  @GuardedBy("this")
  private boolean down;

  public DbProxy(String host, int port) throws IOException {
    this.host = host;
    this.port = port;
    this.listener = new ServerSocket(0, 50, InetAddress.getLoopbackAddress());
    Thread.ofVirtual().start(this::accept);
  }

  public int port() {
    return listener.getLocalPort();
  }

  /** Asked at every COMMIT of any connection, by several threads. */
  public void plan(Supplier<Cut> next) {
    plan = next;
  }

  /** Runs when a COMMIT is stored and before the connection is cut. */
  public void afterStored(Runnable r) {
    afterStored = r;
  }

  /**
   * Cuts all connections and refuses new ones, or ends that. When it returns, nothing passes any
   * more on a connection from before.
   */
  public synchronized void down(boolean isDown) {
    down = isDown;
    open.forEach(Connection::close);
  }

  public int cuts() {
    return cuts.get();
  }

  private void accept() {
    while (!listener.isClosed()) {
      try {
        connect(listener.accept());
      } catch (IOException e) {
        // Closed, or a client that is gone already.
      }
    }
  }

  /** Not at the same time as {@link #down}, which would miss this connection. */
  private synchronized void connect(Socket client) throws IOException {
    if (down) {
      client.close();
      return;
    }
    Connection c = new Connection(client, new Socket(host, port));
    open.add(c);
    Thread.ofVirtual().start(c::fromClient);
    Thread.ofVirtual().start(c::fromServer);
  }

  private static boolean hasCommit(byte[] bytes, int length) {
    for (int i = 0; i + COMMIT.length <= length; i++) {
      int same = 0;
      while (same < COMMIT.length && bytes[i + same] == COMMIT[same]) {
        same++;
      }
      if (same == COMMIT.length) {
        return true;
      }
    }
    return false;
  }

  private final class Connection {
    private final Socket client;
    private final Socket server;
    private volatile Cut cut = Cut.NONE;
    private volatile boolean silent;

    Connection(Socket client, Socket server) {
      this.client = client;
      this.server = server;
    }

    void fromClient() {
      pass(
          client,
          server,
          () -> {
            cut = plan.get();
            return cut == Cut.BEFORE || cut == Cut.SILENT_BEFORE;
          });
    }

    void fromServer() {
      pass(
          server,
          client,
          () -> {
            boolean lost = cut == Cut.AFTER || cut == Cut.SILENT_AFTER;
            if (lost) {
              afterStored.run();
            }
            return lost;
          });
    }

    /**
     * Passes bytes on until the end or until a COMMIT, or the answer to one, is not to pass. A
     * silent connection still takes bytes until the client closes it; then the server's side goes
     * too, as the server's keepalive would do it.
     */
    private void pass(Socket from, Socket to, Supplier<Boolean> cutAtCommit) {
      byte[] buffer = new byte[1 << 16];
      try {
        InputStream in = from.getInputStream();
        OutputStream out = to.getOutputStream();
        for (int n = in.read(buffer); n >= 0; n = in.read(buffer)) {
          if (!silent && hasCommit(buffer, n) && cutAtCommit.get()) {
            cuts.incrementAndGet();
            if (cut == Cut.BEFORE || cut == Cut.AFTER) {
              break;
            }
            silent = true;
          }
          if (!silent) {
            out.write(buffer, 0, n);
          }
        }
      } catch (IOException e) {
        // The other end is gone, so this one goes too.
      } finally {
        close();
      }
    }

    private void close() {
      open.remove(this);
      try (client;
          server) {
        // Both are closed here.
      } catch (IOException e) {
        // They are of no use anyway.
      }
    }
  }

  @Override
  public void close() throws IOException {
    down(true);
    listener.close();
  }
}
