package dev.orderhub.tx;

/** Art der wirtschaftlichen Operation, die ein Journal-Eintrag beschreibt. */
public enum TxType {
  ESCROW_CREATE,
  DELIVERY,
  CANCEL_REFUND,
  EXPIRE_REFUND,
  CLAIM,
  ITEM_RETURN,
  ADMIN_ADJUST,
  /** Gebuehr fuer eine automatische Verlaengerung, abgebucht vom Besitzer. */
  RENEW_FEE,
  /** Verkaufssteuer, die auf das Steuerkonto gezahlt wird. */
  TAX_PAYOUT,
  /** Items werden als Verkaufsangebot eingestellt. */
  OFFER_CREATE,
  /** Kauf aus einem Verkaufsangebot: Abbuchung beim Kaeufer, Auszahlung an den Verkaeufer. */
  OFFER_BUY
}
