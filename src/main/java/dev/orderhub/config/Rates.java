package dev.orderhub.config;

import dev.orderhub.bootstrap.Settings;
import java.time.Duration;
import java.util.List;

/**
 * Unveraenderlicher Schnappschuss aller Werte, die Geld und Limits bestimmen. Bei {@code reload}
 * wird der ganze Schnappschuss atomar ausgetauscht. Jede Operation liest ihn genau einmal, so dass
 * angezeigte und abgerechnete Werte aus demselben Stand stammen.
 */
public record Rates(Limits limits, Fees fees, Expiry expiry, Charges charges, Offers offers) {

  /**
   * Zusaetzliche Geldregeln: Konto, auf das die Verkaufssteuer gezahlt wird (null = die Steuer wird
   * nicht ausgezahlt), und die Gebuehr in Basispunkten des Restescrows fuer eine automatische
   * Verlaengerung.
   */
  public record Charges(java.util.UUID taxAccount, int renewalFeeBp) {
    public static final Charges NONE = new Charges(null, 0);

    public Charges {
      if (renewalFeeBp < 0 || renewalFeeBp > 10_000) {
        throw new IllegalArgumentException("renewalFeeBp");
      }
    }
  }

  /** Regeln fuer Verkaufsangebote: wie viele offen sein duerfen und wie lange sie laufen. */
  public record Offers(int maxOpen, int expiryHours) {
    public static final Offers DEFAULTS = new Offers(5, 168);

    public Offers {
      if (maxOpen < 0 || expiryHours < 1) {
        throw new IllegalArgumentException("offers");
      }
    }
  }

  public Rates(Limits limits, Fees fees, Expiry expiry) {
    this(limits, fees, expiry, Charges.NONE, Offers.DEFAULTS);
  }

  public Rates(Limits limits, Fees fees, Expiry expiry, Charges charges) {
    this(limits, fees, expiry, charges, Offers.DEFAULTS);
  }

  /** Staffeln der Auftragslimits ({@code orderhub.limit.*}). */
  private static final List<Limits.Tier> TIERS =
      List.of(
          new Limits.Tier("orderhub.limit.5", 5),
          new Limits.Tier("orderhub.limit.10", 10),
          new Limits.Tier("orderhub.limit.25", 25),
          new Limits.Tier("orderhub.limit.50", 50));

  public static Rates from(Settings st) {
    return new Rates(
        new Limits(
            st.minUnitPrice(),
            st.maxUnitPrice(),
            st.maxQuantity(),
            st.defaultMaxOpenOrders(),
            TIERS,
            st.rules().priceBands(),
            new Limits.Daily(st.dailyOrderLimit(), st.dailyDeliveryItems())),
        new Fees(
            st.createFeeBp(),
            st.salesTaxBp(),
            true,
            st.rules().feeTiers(),
            st.rules().feeWindows(),
            st.rules().zone()),
        new Expiry(Duration.ofHours(st.expiryHours()), true),
        new Charges(
            st.taxAccount().isEmpty() ? null : java.util.UUID.fromString(st.taxAccount()),
            st.renewalFeeBp()),
        new Offers(st.offersMaxOpen(), st.offersExpiryHours()));
  }
}
