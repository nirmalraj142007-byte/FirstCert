package firstcert.ct;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

class TilePathTest {
  private static boolean mustExist(String path, long treeSize) {
    return TilePath.parse(path).orElseThrow().mustExist(treeSize);
  }

  @Test
  void readsWhatTheClientWrites() {
    for (int width : new int[] {1, 99, 256}) {
      for (long index : new long[] {0, 999, 1_000, 1_234_067}) {
        assertEquals(
            Optional.of(new TilePath(0, index, width)),
            TilePath.parse(TileClient.dataTilePath(index, width)));
        assertEquals(
            Optional.of(new TilePath(3, index, width)),
            TilePath.parse(TileClient.hashTilePath(3, index, width)));
      }
    }
    for (String other : List.of("checkpoint", "tile/data/1", "tile/data/", "tile/x/001")) {
      assertEquals(Optional.empty(), TilePath.parse(other), other);
    }
  }

  @Test
  void aFullTileMustExistOnceTheTreeReachesItsEnd() {
    String second = TileClient.dataTilePath(1, 256);
    assertFalse(mustExist(second, 511));
    assertTrue(mustExist(second, 512));
    // One hash of level 1 stands for 256 entries.
    assertFalse(mustExist(TileClient.hashTilePath(1, 0, 256), 65_535));
    assertTrue(mustExist(TileClient.hashTilePath(1, 0, 256), 65_536));
    assertFalse(mustExist(TileClient.hashTilePath(60, 5, 256), Long.MAX_VALUE - 1));
  }

  @Test
  void aPartialTileMustExistOnlyUntilTheFullOneDoes() {
    String partial = TileClient.dataTilePath(1, 10);
    assertFalse(mustExist(partial, 265));
    assertTrue(mustExist(partial, 266));
    assertTrue(mustExist(partial, 511));
    assertFalse(mustExist(partial, 512));
  }
}
