package dev.orderhub.domain;

/**
 * Bereinigt den Notiztext eines Spielers. Erlaubt sind Buchstaben, Ziffern und die gaengigen
 * Satzzeichen. Alles andere, vor allem spitze Klammern, wird entfernt, damit nie MiniMessage oder
 * Steuerzeichen in eine Anzeige gelangen.
 *
 * @since 2.0.0
 */
public final class NoteText {

  /** Hoechstlaenge nach der Bereinigung. */
  public static final int MAX_LENGTH = 60;

  private NoteText() {}

  /**
   * @return der bereinigte Text oder {@code null}, wenn nichts uebrig bleibt
   */
  public static String clean(String raw) {
    if (raw == null) {
      return null;
    }
    StringBuilder out = new StringBuilder();
    boolean lastSpace = true;
    for (int i = 0; i < raw.length() && out.length() < MAX_LENGTH; i++) {
      char c = raw.charAt(i);
      if (Character.isLetterOrDigit(c) || ".,!?-_:()/+'%&".indexOf(c) >= 0) {
        out.append(c);
        lastSpace = false;
      } else if (Character.isWhitespace(c) && !lastSpace) {
        out.append(' ');
        lastSpace = true;
      }
    }
    String text = out.toString().trim();
    return text.isEmpty() ? null : text;
  }
}
