package firstcert.app.cli;

import firstcert.app.config.Config;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** Entry point of the firstcert command line. */
public final class Main {
  private static final Logger LOG = LoggerFactory.getLogger(Main.class);
  private static final AtomicBoolean SHUTDOWN_LOGGED = new AtomicBoolean();

  private Main() {}

  /** Runs the CLI; exits 2 on an unknown command. */
  public static void main(String[] args) {
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(() -> {
              if (SHUTDOWN_LOGGED.compareAndSet(false, true)) {
                LOG.info("shutdown");
              }
            }));
    String command = args.length == 0 ? "" : args[0];
    switch (command) {
      case "version" -> System.out.println(versionLine());
      case "selfcheck" -> {
        Config config = Config.fromEnv(System.getenv());
        System.out.println(selfcheckJson(config));
      }
      default -> {
        System.err.println("usage: firstcert <version|selfcheck>");
        System.exit(2);
      }
    }
  }

  static String versionLine() {
    String version = Main.class.getPackage().getImplementationVersion();
    return "firstcert " + (version == null ? "dev" : version) + " java " + Runtime.version();
  }

  static String selfcheckJson(Config config) {
    return "{\"status\":\"ok\",\"java\":\""
        + escape(Runtime.version().toString())
        + "\",\"env\":\""
        + escape(config.env())
        + "\"}";
  }

  private static String escape(String s) {
    return s.replace("\\", "\\\\").replace("\"", "\\\"");
  }
}
