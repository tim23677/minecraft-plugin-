package dev.orderhub.storage;

import dev.orderhub.domain.SellOffer;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

/** Verkaufsangebote ({@code sell_offers}). Nur innerhalb einer Transaktion benutzen. */
public interface SellOfferRepository {

  /** Legt ein ACTIVE-Angebot an und liefert es mit seiner Id. */
  SellOffer insert(SellOffer draft);

  Optional<SellOffer> find(long id);

  /** Wie {@link #find}, mit Zeilensperre bis zum Ende der Transaktion. */
  Optional<SellOffer> findForUpdate(long id);

  /** Schreibt {@code next} nur, wenn die gespeicherte Version {@code next.version() - 1} ist. */
  boolean update(SellOffer next);

  /**
   * Offene Angebote, guenstigste zuerst. {@code text} filtert nach dem Item-Schluessel (Teilstring,
   * Gross-/Kleinschreibung egal), {@code null} = alle.
   */
  List<SellOffer> search(String text, int offset, int limit);

  /** Offene Angebote eines Verkaeufers, neueste zuerst. */
  List<SellOffer> listBySeller(UUID seller, int limit);

  int countOpenBySeller(UUID seller);

  /** Offene Angebote, deren Laufzeit bis {@code now} abgelaufen ist. */
  List<SellOffer> findExpired(long now, int limit);
}
