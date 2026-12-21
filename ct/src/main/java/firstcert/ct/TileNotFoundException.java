package firstcert.ct;

/** The log answered 404 for a tile or checkpoint. */
public final class TileNotFoundException extends CtFetchException {
  private static final long serialVersionUID = 1L;

  public TileNotFoundException(String url) {
    super(Reason.NOT_FOUND, url);
  }
}
