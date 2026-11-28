package dev.orderhub.domain;

import java.util.Set;
import java.util.UUID;

/**
 * Zusaetze zu einem Auftrag: eine kurze Notiz fuer Lieferanten und optional die Spieler, die
 * liefern duerfen. Ohne Lieferanten darf jeder liefern.
 *
 * @param note bereinigter Text oder {@code null}
 * @param suppliers erlaubte Lieferanten, leer = jeder
 * @since 2.0.0
 */
public record OrderExtras(String note, Set<UUID> suppliers) {

  public static final OrderExtras EMPTY = new OrderExtras(null, Set.of());

  /** Hoechstzahl bevorzugter Lieferanten je Auftrag. */
  public static final int MAX_SUPPLIERS = 10;

  public OrderExtras {
    suppliers = Set.copyOf(suppliers);
    if (suppliers.size() > MAX_SUPPLIERS) {
      throw new IllegalArgumentException("at most " + MAX_SUPPLIERS + " suppliers");
    }
    if (note != null && (note.isBlank() || note.length() > NoteText.MAX_LENGTH)) {
      throw new IllegalArgumentException("note must be 1.." + NoteText.MAX_LENGTH + " characters");
    }
  }

  public boolean isEmpty() {
    return note == null && suppliers.isEmpty();
  }
}
