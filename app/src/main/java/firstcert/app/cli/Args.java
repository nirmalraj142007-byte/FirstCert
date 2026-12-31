package firstcert.app.cli;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.jspecify.annotations.Nullable;

/** {@code --name value} options and {@code --flag} switches after a subcommand. */
final class Args {
  private final Map<String, String> values = new HashMap<>();
  private final Set<String> flags = new HashSet<>();

  private Args() {}

  /** Parses args; names in {@code switches} take no value. Unknown shapes are usage errors. */
  static Args parse(List<String> args, Set<String> switches) {
    Args a = new Args();
    for (int i = 0; i < args.size(); i++) {
      String arg = args.get(i);
      if (!arg.startsWith("--") || arg.length() == 2) {
        throw new UsageException("unexpected argument: " + arg);
      }
      String name = arg.substring(2);
      if (switches.contains(name)) {
        a.flags.add(name);
      } else if (i + 1 < args.size()) {
        a.values.put(name, args.get(++i));
      } else {
        throw new UsageException("missing value for " + arg);
      }
    }
    return a;
  }

  boolean flag(String name) {
    return flags.contains(name);
  }

  String get(String name, String fallback) {
    String v = values.get(name);
    return v == null ? fallback : v;
  }

  @Nullable String get(String name) {
    return values.get(name);
  }

  String required(String name) {
    String v = values.get(name);
    if (v == null) {
      throw new UsageException("missing --" + name);
    }
    return v;
  }

  int integer(String name, int fallback) {
    String v = values.get(name);
    if (v == null) {
      return fallback;
    }
    try {
      return Integer.parseInt(v);
    } catch (NumberFormatException e) {
      throw new UsageException("--" + name + " must be an integer, got " + v);
    }
  }

  /** A required non-negative number, such as an entry or tile index. */
  long index(String name) {
    return parseIndex(name, required(name));
  }

  private static long parseIndex(String name, String v) {
    try {
      long n = Long.parseLong(v);
      if (n >= 0) {
        return n;
      }
    } catch (NumberFormatException e) {
      // reported below
    }
    throw new UsageException("--" + name + " must be a non-negative integer, got " + v);
  }

  long index(String name, long fallback) {
    return values.containsKey(name) ? index(name) : fallback;
  }

  /** {@link #index(String)} for a list with commas of exactly {@code count} numbers. */
  List<Long> indexes(String name, int count) {
    List<Long> numbers = new ArrayList<>();
    for (String v : required(name).split(",", -1)) {
      numbers.add(parseIndex(name, v.trim()));
    }
    if (numbers.size() != count) {
      throw new UsageException("--" + name + " needs one number for each log, " + count);
    }
    return numbers;
  }

  /** A bad command line: printed with usage, exit code 2. */
  static final class UsageException extends RuntimeException {
    private static final long serialVersionUID = 1L;

    UsageException(String message) {
      super(message);
    }
  }
}
