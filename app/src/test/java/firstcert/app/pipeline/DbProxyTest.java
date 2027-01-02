package firstcert.app.pipeline;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;

/** An outage made by {@link DbProxy} has to be one, or the tests that use it prove nothing. */
class DbProxyTest {
  /** Also connections that are being opened when the outage begins; that was wrong once. */
  @Test
  void nothingPassesOnceTheOutageHasBegun() throws Exception {
    int alive = 0;
    int opened = 0;
    try (ServerSocket echo = new ServerSocket(0, 200, InetAddress.getLoopbackAddress())) {
      Thread.ofVirtual().start(() -> acceptAndEcho(echo));
      for (int round = 0; round < 100; round++) {
        try (DbProxy proxy = new DbProxy("localhost", echo.getLocalPort())) {
          Queue<Socket> clients = new ConcurrentLinkedQueue<>();
          AtomicBoolean opening = new AtomicBoolean(true);
          List<Thread> openers = new ArrayList<>();
          for (int i = 0; i < 4; i++) {
            openers.add(
                Thread.ofVirtual()
                    .start(() -> {
                      while (opening.get()) {
                        Socket s = connect(proxy.port());
                        clients.add(s);
                        passes(s); // waits until the proxy has taken it
                      }
                    }));
          }
          Thread.sleep(5);
          opening.set(false);
          proxy.down(true);
          for (Thread t : openers) {
            t.join();
          }
          opened += clients.size();
          for (Socket s : clients) {
            alive += passes(s) ? 1 : 0;
            s.close();
          }
        }
      }
    }
    assertTrue(opened > 500, "only " + opened + " connections");
    assertEquals(0, alive, "connections that outlived the start of an outage, of " + opened);
  }

  private static Socket connect(int port) {
    try {
      return new Socket(InetAddress.getLoopbackAddress(), port);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private static boolean passes(Socket s) {
    try {
      s.setSoTimeout(1_000);
      s.getOutputStream().write(1);
      return s.getInputStream().read() == 1;
    } catch (IOException e) {
      return false;
    }
  }

  private static void acceptAndEcho(ServerSocket listener) {
    while (!listener.isClosed()) {
      try {
        Socket s = listener.accept();
        Thread.ofVirtual().start(() -> echo(s));
      } catch (IOException e) {
        // Closed: the test is over.
      }
    }
  }

  private static void echo(Socket s) {
    try (s) {
      s.getInputStream().transferTo(s.getOutputStream());
    } catch (IOException e) {
      // Cut, as the test wants it.
    }
  }
}
