package firstcert.app.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.time.Instant;
import java.time.LocalDate;
import org.junit.jupiter.api.Test;

class NullCountsCommandTest {
  private static final LocalDate FIRST = LocalDate.of(2027, 1, 1);

  @Test
  void countsOnlyDaysThatAreOver() {
    LocalDate last = LocalDate.of(2027, 1, 15);
    Instant thirdAtNoon = Instant.parse("2027-01-03T12:00:00Z");
    assertEquals(
        FIRST.datesUntil(FIRST.plusDays(2)).toList(),
        NullCountsCommand.days(FIRST, last, thirdAtNoon));
    Instant muchLater = Instant.parse("2027-02-01T00:00:00Z");
    assertEquals(15, NullCountsCommand.days(FIRST, last, muchLater).size());
    assertThrows(
        Args.UsageException.class,
        () -> NullCountsCommand.days(FIRST, last, Instant.parse("2027-01-02T00:00:01Z")));
  }
}
