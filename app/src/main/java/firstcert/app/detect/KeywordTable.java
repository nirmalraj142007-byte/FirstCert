package firstcert.app.detect;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import firstcert.phishingcatcher.PhishingCatcherScorer;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.List;
import java.util.function.ToIntFunction;
import org.jspecify.annotations.Nullable;

/**
 * The frozen scorer of phishing_catcher with other points in its keyword table, as users of the
 * original change them in its configuration. The scorer's constructor only adds words it does not
 * know, so its unchanged class is loaded a second time and finds the edited table in place of its
 * own.
 */
final class KeywordTable extends URLClassLoader {
  private static final Class<?> FROZEN = PhishingCatcherScorer.class;
  private static final String TABLE = "rules.json";

  private final byte[] table;

  private KeywordTable(byte[] table) {
    super(
        new URL[] {FROZEN.getProtectionDomain().getCodeSource().getLocation()},
        FROZEN.getClassLoader());
    this.table = table;
  }

  /** The scorer where each of these words has at least so many points. */
  @SuppressWarnings("resource") // the class needs its loader as long as it is used
  static ToIntFunction<String> scorer(List<String> words, int points) {
    try {
      Class<?> copy = new KeywordTable(edited(words, points)).loadClass(FROZEN.getName());
      Object scorer = copy.getConstructor().newInstance();
      MethodHandle score =
          MethodHandles.publicLookup()
              .findVirtual(copy, "score", MethodType.methodType(int.class, String.class))
              .bindTo(scorer);
      return name -> {
        try {
          return (int) score.invokeExact(name);
        } catch (RuntimeException | Error e) {
          throw e;
        } catch (Throwable e) {
          throw new IllegalStateException("score throws no checked exception", e);
        }
      };
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("cannot load " + FROZEN, e);
    }
  }

  private static byte[] edited(List<String> words, int points) {
    ObjectMapper json = new ObjectMapper();
    try (InputStream in = FROZEN.getResourceAsStream(TABLE)) {
      ObjectNode rules = (ObjectNode) json.readTree(in);
      ObjectNode keywords = rules.withObjectProperty("keywords");
      for (String word : words) {
        keywords.put(word, Math.max(points, keywords.path(word).asInt(0)));
      }
      return json.writeValueAsBytes(rules);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read " + TABLE, e);
    }
  }

  /** The classes of the port from here, everything else, such as Jackson, from the parent. */
  @Override
  protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
    if (!name.startsWith(FROZEN.getPackageName() + ".")) {
      return super.loadClass(name, resolve);
    }
    synchronized (getClassLoadingLock(name)) {
      Class<?> known = findLoadedClass(name);
      return known == null ? findClass(name) : known;
    }
  }

  @Override
  public @Nullable InputStream getResourceAsStream(String name) {
    return name.endsWith("/" + TABLE)
        ? new ByteArrayInputStream(table)
        : super.getResourceAsStream(name);
  }
}
