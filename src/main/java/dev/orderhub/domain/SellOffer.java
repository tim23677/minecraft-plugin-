package dev.orderhub.domain;

import java.util.Objects;
import java.util.UUID;

/**
 * Verkaufsangebot: ein Spieler bietet {@code quantityLeft} Items zu einem Stueckpreis an. Die Items
 * liegen bis zum Verkauf im Angebot. Aenderungen gehen nur ueber neue Instanzen mit erhoehter
 * {@code version}.
 *
 * @since 2.0.0
 */
public record SellOffer(
    long id,
    UUID seller,
    String serverId,
    ItemSnapshot item,
    long unitPrice,
    int quantityTotal,
    int quantityLeft,
    Status status,
    long createdAt,
    long expiresAt,
    long updatedAt,
    long version,
    String category) {

  /** Zustand eines Angebots. */
  public enum Status {
    ACTIVE,
    SOLD,
    CANCELLED,
    EXPIRED;

    public boolean isOpen() {
      return this == ACTIVE;
    }
  }

  public SellOffer {
    Objects.requireNonNull(seller, "seller");
    Objects.requireNonNull(item, "item");
    Objects.requireNonNull(status, "status");
    if (unitPrice <= 0 || quantityTotal <= 0 || quantityLeft < 0 || quantityLeft > quantityTotal) {
      throw new IllegalArgumentException("invalid offer values");
    }
  }

  /** Nach einem Verkauf von {@code quantity}: weniger Bestand, bei 0 verkauft. */
  public SellOffer afterSale(int quantity, long now) {
    if (quantity < 1 || quantity > quantityLeft) {
      throw new IllegalArgumentException("quantity");
    }
    int left = quantityLeft - quantity;
    return with(left, left == 0 ? Status.SOLD : status, now);
  }

  /** Beendet das Angebot (storniert oder abgelaufen), der Rest geht an den Verkaeufer zurueck. */
  public SellOffer closed(Status target, long now) {
    if (target == Status.ACTIVE) {
      throw new IllegalArgumentException("target");
    }
    return with(quantityLeft, target, now);
  }

  private SellOffer with(int left, Status next, long now) {
    return new SellOffer(
        id,
        seller,
        serverId,
        item,
        unitPrice,
        quantityTotal,
        left,
        next,
        createdAt,
        expiresAt,
        now,
        version + 1,
        category);
  }
}
