package dev.orderhub.tx;

import dev.orderhub.config.Rates;
import dev.orderhub.domain.ItemSnapshot;
import dev.orderhub.domain.SellOffer;
import dev.orderhub.economy.EconomyBridge;
import dev.orderhub.economy.EconomyResult;
import dev.orderhub.money.Money;
import dev.orderhub.storage.AuditRepository;
import dev.orderhub.storage.HoldRepository;
import dev.orderhub.storage.LedgerRepository;
import dev.orderhub.storage.PayoutRepository;
import dev.orderhub.storage.Storage;
import dev.orderhub.storage.UnitOfWork;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.function.LongConsumer;
import java.util.function.Supplier;

/**
 * Verkaufsangebote. Drei Wege, jeder mit den Garantien der Lieferung beziehungsweise der Erstellung
 * eines Auftrags:
 *
 * <ul>
 *   <li>Einstellen ({@code OFFER_CREATE}): wie die Lieferung. prepare legt Journal und
 *       Rueckgabe-Reservierung an, confirm meldet "Items entnommen", commit legt das Angebot an.
 *       Bei einem Absturz gibt die Recovery die Items ueber die Reservierung zurueck.
 *   <li>Kaufen ({@code OFFER_BUY}): wie die Erstellung eines Auftrags. Phase 1 (Journal PREPARED),
 *       Abbuchung beim Kaeufer, Phase 3 (Angebot, Itempaket fuer den Kaeufer, Auszahlung an den
 *       Verkaeufer in einer Transaktion). Ist das Angebot inzwischen weg, geht der Betrag ueber die
 *       Refund-Queue zurueck. Das Journal gehoert dem Verkaeufer (Empfaenger der Auszahlung), den
 *       Kaeufer nennt die Detailnotiz.
 *   <li>Stornieren und Ablaufen: eine Transaktion, der Rest geht als Rueckgabe an den Verkaeufer.
 * </ul>
 */
public final class OfferEngine {

  private final Storage storage;
  private final EconomyBridge economy;
  private final Supplier<Rates> rates;

  public OfferEngine(Storage storage, EconomyBridge economy, Supplier<Rates> rates) {
    this.storage = Objects.requireNonNull(storage, "storage");
    this.economy = Objects.requireNonNull(economy, "economy");
    this.rates = Objects.requireNonNull(rates, "rates");
  }

  // ------------------------------------------------------------------ Einstellen

  /** Eingabe fuer {@link #prepareCreate}. */
  public record CreateRequest(
      UUID seller,
      ItemSnapshot item,
      int quantity,
      long unitPrice,
      String nonce,
      int heldQuantity,
      String category) {}

  /** Ausgang von {@link #prepareCreate}. */
  public enum PrepareStatus {
    PREPARED,
    INVALID_PRICE,
    INVALID_QUANTITY,
    LIMIT_REACHED,
    DISABLED,
    ALREADY_PREPARED,
    KEY_ALREADY_FAILED
  }

  public record PrepareResult(PrepareStatus status, UUID journalId) {
    public boolean ok() {
      return status == PrepareStatus.PREPARED;
    }
  }

  public static String createKey(UUID seller, String nonce) {
    return "offer:" + seller + ":" + nonce;
  }

  public PrepareResult prepareCreate(CreateRequest r) {
    return TxRunner.run(storage, uow -> prepareTx(uow, r));
  }

  private PrepareResult prepareTx(UnitOfWork uow, CreateRequest r) {
    String key = createKey(r.seller(), r.nonce());
    Optional<JournalEntry> existing = uow.journal().findByKey(key);
    if (existing.isPresent()) {
      return replay(existing.get());
    }
    Rates current = rates.get();
    if (current.offers().maxOpen() <= 0) {
      return new PrepareResult(PrepareStatus.DISABLED, null);
    }
    var limits = current.limits();
    if (r.unitPrice() < limits.minPrice() || r.unitPrice() > limits.maxPrice()) {
      return new PrepareResult(PrepareStatus.INVALID_PRICE, null);
    }
    var band = limits.priceBand(r.item().itemKey());
    if (band != null && !band.contains(r.unitPrice())) {
      return new PrepareResult(PrepareStatus.INVALID_PRICE, null);
    }
    if (r.quantity() < 1
        || r.quantity() > limits.maxQuantity()
        || r.heldQuantity() < r.quantity()) {
      return new PrepareResult(PrepareStatus.INVALID_QUANTITY, null);
    }
    uow.orders().lockOwner(r.seller());
    if (uow.offers().countOpenBySeller(r.seller()) >= current.offers().maxOpen()) {
      return new PrepareResult(PrepareStatus.LIMIT_REACHED, null);
    }
    long value;
    try {
      value = Money.multiply(r.unitPrice(), r.quantity());
    } catch (ArithmeticException e) {
      return new PrepareResult(PrepareStatus.INVALID_PRICE, null);
    }
    JournalEntry created =
        JournalEntry.created(
            key,
            null,
            r.seller(),
            storage.serverId(),
            TxType.OFFER_CREATE,
            r.item(),
            r.quantity(),
            value,
            uow.now());
    var inserted = uow.journal().insertIfAbsent(created);
    if (!inserted.created()) {
      return replay(inserted.entry());
    }
    uow.holds().add(inserted.entry().id(), r.seller(), null, r.item(), r.heldQuantity(), uow.now());
    JournalEntry prepared =
        JournalSteps.to(
            uow,
            inserted.entry(),
            TxState.PREPARED,
            "price=" + r.unitPrice() + ";category=" + r.category());
    return new PrepareResult(PrepareStatus.PREPARED, prepared.id());
  }

  private static PrepareResult replay(JournalEntry e) {
    return new PrepareResult(
        e.state() == TxState.FAILED
            ? PrepareStatus.KEY_ALREADY_FAILED
            : PrepareStatus.ALREADY_PREPARED,
        e.id());
  }

  /** Ausgang von {@link #confirmItemsRemoved}. */
  public enum ConfirmResult {
    CONFIRMED,
    ALREADY_CONFIRMED,
    REJECTED,
    NOT_FOUND
  }

  /** PREPARED nach ITEMS_REMOVED, nachdem der Aufrufer die Items aus dem Menue nahm. */
  public ConfirmResult confirmItemsRemoved(UUID journalId) {
    return TxRunner.run(
        storage,
        uow -> {
          Optional<JournalEntry> found = uow.journal().find(journalId);
          if (found.isEmpty() || found.get().type() != TxType.OFFER_CREATE) {
            return ConfirmResult.NOT_FOUND;
          }
          JournalEntry e = found.get();
          return switch (e.state()) {
            case PREPARED -> {
              // Preis und Kategorie bleiben in der Notiz, bis das Angebot angelegt wird.
              JournalSteps.to(uow, e, TxState.ITEMS_REMOVED, "items removed;" + e.detail());
              yield ConfirmResult.CONFIRMED;
            }
            case CREATED, FAILED, MANUAL_REVIEW -> ConfirmResult.REJECTED;
            default -> ConfirmResult.ALREADY_CONFIRMED;
          };
        });
  }

  /** Ausgang von {@link #commitCreate}. */
  public enum CommitStatus {
    COMMITTED,
    ALREADY_COMMITTED,
    ALREADY_FAILED,
    INVALID_STATE,
    NOT_FOUND
  }

  public record CommitResult(CommitStatus status, SellOffer offer) {}

  /** Legt das Angebot an und verbraucht die Reservierung, alles in einer Transaktion. */
  public CommitResult commitCreate(UUID journalId) {
    return TxRunner.run(storage, uow -> commitTx(uow, journalId));
  }

  private CommitResult commitTx(UnitOfWork uow, UUID journalId) {
    Optional<JournalEntry> found = uow.journal().find(journalId);
    if (found.isEmpty() || found.get().type() != TxType.OFFER_CREATE) {
      return new CommitResult(CommitStatus.NOT_FOUND, null);
    }
    JournalEntry e = found.get();
    switch (e.state()) {
      case ITEMS_REMOVED -> {}
      case FAILED -> {
        return new CommitResult(CommitStatus.ALREADY_FAILED, null);
      }
      case COMMITTED -> {
        return new CommitResult(CommitStatus.ALREADY_COMMITTED, null);
      }
      default -> {
        return new CommitResult(CommitStatus.INVALID_STATE, null);
      }
    }
    long now = uow.now();
    long price = Objects.requireNonNull(JournalSteps.numberFromDetail(e.detail(), "price"));
    Rates current = rates.get();
    SellOffer offer =
        uow.offers()
            .insert(
                new SellOffer(
                    0,
                    e.playerId(),
                    e.serverId(),
                    e.item(),
                    price,
                    e.quantity(),
                    e.quantity(),
                    SellOffer.Status.ACTIVE,
                    now,
                    now + current.offers().expiryHours() * 3_600_000L,
                    now,
                    0,
                    categoryOf(e.detail())));
    Optional<HoldRepository.Hold> hold = uow.holds().find(e.id());
    if (hold.isPresent() && hold.get().state() == HoldRepository.State.HELD) {
      int surplus = hold.get().quantity() - e.quantity();
      if (surplus > 0) {
        uow.returns().add(e.playerId(), null, e.item(), surplus, e.id(), now);
      }
      uow.holds().finish(e.id(), HoldRepository.State.CONSUMED, now);
    }
    JournalSteps.to(uow, e, TxState.COMMITTED, "offer=" + offer.id());
    return new CommitResult(CommitStatus.COMMITTED, offer);
  }

  private static String categoryOf(String detail) {
    if (detail == null) {
      return "other";
    }
    for (String part : detail.split(";")) {
      if (part.startsWith("category=")) {
        return part.substring("category=".length());
      }
    }
    return "other";
  }

  /** Ausgang von {@link #abortCreate}. */
  public enum AbortResult {
    ABORTED,
    ABORTED_ITEMS_RETURNED,
    ALREADY_FAILED,
    NOT_ABORTABLE,
    NOT_FOUND
  }

  /** Bricht ein noch nicht festgeschriebenes Einstellen ab. */
  public AbortResult abortCreate(UUID journalId) {
    return TxRunner.run(
        storage,
        uow -> {
          Optional<JournalEntry> found = uow.journal().find(journalId);
          if (found.isEmpty() || found.get().type() != TxType.OFFER_CREATE) {
            return AbortResult.NOT_FOUND;
          }
          JournalEntry e = found.get();
          return switch (e.state()) {
            case CREATED, PREPARED -> {
              uow.holds().finish(e.id(), HoldRepository.State.CONSUMED, uow.now());
              JournalSteps.to(uow, e, TxState.FAILED, "aborted before items removed");
              yield AbortResult.ABORTED;
            }
            case ITEMS_REMOVED -> {
              DeliveryEngine.failWithReturn(uow, e, "aborted");
              yield AbortResult.ABORTED_ITEMS_RETURNED;
            }
            case FAILED -> AbortResult.ALREADY_FAILED;
            default -> AbortResult.NOT_ABORTABLE;
          };
        });
  }

  /** Ausgang von {@link #closeAttempt}. */
  public enum AttemptStatus {
    NEVER_PREPARED,
    EXISTS
  }

  /**
   * Schliesst einen Versuch mit unklarem Ausgang von prepare atomar ab (siehe {@code
   * DeliveryEngine#closeAttempt}).
   */
  public AttemptStatus closeAttempt(UUID seller, String nonce) {
    String key = createKey(seller, nonce);
    return TxRunner.run(
        storage,
        uow -> {
          if (uow.journal().findByKey(key).isPresent()) {
            return AttemptStatus.EXISTS;
          }
          JournalEntry tombstone =
              JournalEntry.created(
                  key,
                  null,
                  seller,
                  storage.serverId(),
                  TxType.OFFER_CREATE,
                  null,
                  0,
                  0,
                  uow.now());
          var inserted = uow.journal().insertIfAbsent(tombstone);
          if (!inserted.created()) {
            return AttemptStatus.EXISTS;
          }
          JournalSteps.to(uow, inserted.entry(), TxState.FAILED, "prepare outcome unknown: closed");
          return AttemptStatus.NEVER_PREPARED;
        });
  }

  // ------------------------------------------------------------------ Kaufen

  /** Eingabe fuer {@link #buy}. */
  public record BuyRequest(
      long offerId,
      UUID buyer,
      int quantity,
      String nonce,
      long expectedUnitPrice,
      boolean taxExempt) {
    /** Kein erwarteter Stueckpreis: nicht gegen eine Anzeige geprueft. */
    public static final long PRICE_UNCHECKED = -1;
  }

  /** Ausgang von {@link #buy}. */
  public enum BuyStatus {
    BOUGHT,
    ALREADY_BOUGHT,
    NOT_FOUND,
    NOT_ACTIVE,
    OWN_OFFER,
    NOT_ENOUGH_LEFT,
    PRICE_CHANGED,
    INVALID_QUANTITY,
    INSUFFICIENT_FUNDS,
    ECONOMY_UNAVAILABLE,
    ECONOMY_FAILED,
    ECONOMY_UNCERTAIN,
    GONE_REFUND_QUEUED,
    IN_PROGRESS,
    FAILED_NEEDS_REVIEW,
    DB_UNAVAILABLE
  }

  /**
   * @param gross was der Kaeufer zahlt
   * @param net was der Verkaeufer nach Steuer bekommt
   */
  public record BuyResult(
      BuyStatus status,
      UUID journalId,
      long offerId,
      int quantity,
      long gross,
      long net,
      SellOffer offer) {}

  private record BuyPhase1(BuyResult early, JournalEntry entry, long gross, long net, long tax) {}

  public static String buyKey(UUID buyer, String nonce) {
    return "offerbuy:" + buyer + ":" + nonce;
  }

  public BuyResult buy(BuyRequest r) {
    Rates current = rates.get();
    BuyPhase1 p1;
    try {
      p1 = TxRunner.run(storage, uow -> buyPhase1(uow, r, current));
    } catch (RuntimeException e) {
      return new BuyResult(BuyStatus.DB_UNAVAILABLE, null, r.offerId(), r.quantity(), 0, 0, null);
    }
    if (p1.early() != null) {
      return p1.early();
    }
    JournalEntry entry = p1.entry();
    EconomyResult withdrawn;
    try {
      withdrawn = economy.withdraw(r.buyer(), p1.gross(), "offerbuy:" + entry.id());
    } catch (RuntimeException e) {
      TransactionLog.money("OFFER_WITHDRAW", entry.id(), r.buyer(), p1.gross(), "UNKNOWN");
      markReview(entry, "withdraw outcome unknown");
      return result(BuyStatus.ECONOMY_UNCERTAIN, entry, r, p1, null);
    }
    TransactionLog.money(
        "OFFER_WITHDRAW",
        entry.id(),
        r.buyer(),
        p1.gross(),
        withdrawn == EconomyResult.OK ? "OK" : "FAILED_" + withdrawn);
    if (withdrawn != EconomyResult.OK) {
      failJournal(entry, "withdraw " + withdrawn);
      BuyStatus status =
          switch (withdrawn) {
            case INSUFFICIENT -> BuyStatus.INSUFFICIENT_FUNDS;
            case UNAVAILABLE -> BuyStatus.ECONOMY_UNAVAILABLE;
            default -> BuyStatus.ECONOMY_FAILED;
          };
      return result(status, entry, r, p1, null);
    }
    // Das Geld ist abgebucht: ab hier darf nichts mehr verloren gehen.
    try {
      return TxRunner.run(storage, uow -> buyPhase3(uow, r, entry, p1));
    } catch (RuntimeException e) {
      return resolveAfterFailure(r, entry, p1);
    }
  }

  private static BuyResult result(
      BuyStatus status, JournalEntry entry, BuyRequest r, BuyPhase1 p1, SellOffer offer) {
    return new BuyResult(
        status,
        entry == null ? null : entry.id(),
        r.offerId(),
        r.quantity(),
        p1 == null ? 0 : p1.gross(),
        p1 == null ? 0 : p1.net(),
        offer);
  }

  private static BuyResult early(BuyStatus status, BuyRequest r, SellOffer offer) {
    return new BuyResult(status, null, r.offerId(), r.quantity(), 0, 0, offer);
  }

  private BuyPhase1 buyPhase1(UnitOfWork uow, BuyRequest r, Rates current) {
    String key = buyKey(r.buyer(), r.nonce());
    Optional<JournalEntry> existing = uow.journal().findByKey(key);
    if (existing.isPresent()) {
      return new BuyPhase1(replayBuy(existing.get(), r), null, 0, 0, 0);
    }
    if (r.quantity() < 1) {
      return new BuyPhase1(early(BuyStatus.INVALID_QUANTITY, r, null), null, 0, 0, 0);
    }
    Optional<SellOffer> found = uow.offers().findForUpdate(r.offerId());
    if (found.isEmpty()) {
      return new BuyPhase1(early(BuyStatus.NOT_FOUND, r, null), null, 0, 0, 0);
    }
    SellOffer offer = found.get();
    if (!offer.status().isOpen() || offer.quantityLeft() <= 0) {
      return new BuyPhase1(early(BuyStatus.NOT_ACTIVE, r, offer), null, 0, 0, 0);
    }
    if (offer.seller().equals(r.buyer())) {
      return new BuyPhase1(early(BuyStatus.OWN_OFFER, r, offer), null, 0, 0, 0);
    }
    if (r.quantity() > offer.quantityLeft()) {
      return new BuyPhase1(early(BuyStatus.NOT_ENOUGH_LEFT, r, offer), null, 0, 0, 0);
    }
    if (r.expectedUnitPrice() != BuyRequest.PRICE_UNCHECKED
        && r.expectedUnitPrice() != offer.unitPrice()) {
      return new BuyPhase1(early(BuyStatus.PRICE_CHANGED, r, offer), null, 0, 0, 0);
    }
    long gross;
    try {
      gross = Money.multiply(offer.unitPrice(), r.quantity());
    } catch (ArithmeticException e) {
      return new BuyPhase1(early(BuyStatus.INVALID_QUANTITY, r, offer), null, 0, 0, 0);
    }
    long tax = current.fees().salesTax(gross, r.taxExempt());
    long net = gross - tax;
    JournalEntry created =
        JournalEntry.created(
            key,
            null,
            offer.seller(),
            storage.serverId(),
            TxType.OFFER_BUY,
            offer.item(),
            r.quantity(),
            net,
            uow.now());
    var inserted = uow.journal().insertIfAbsent(created);
    if (!inserted.created()) {
      return new BuyPhase1(replayBuy(inserted.entry(), r), null, 0, 0, 0);
    }
    JournalEntry prepared =
        JournalSteps.to(
            uow,
            inserted.entry(),
            TxState.PREPARED,
            "buyer=" + r.buyer() + ";offer=" + offer.id() + ";gross=" + gross + ";tax=" + tax);
    return new BuyPhase1(null, prepared, gross, net, tax);
  }

  private static BuyResult replayBuy(JournalEntry e, BuyRequest r) {
    BuyStatus status =
        switch (e.state()) {
          case COMMITTED, PAYOUT_PENDING, PAYOUT_IN_PROGRESS, PAYOUT_COMPLETED ->
              BuyStatus.ALREADY_BOUGHT;
          case REFUND_PENDING, REFUND_COMPLETED -> BuyStatus.GONE_REFUND_QUEUED;
          case FAILED -> BuyStatus.ECONOMY_FAILED;
          case MANUAL_REVIEW -> BuyStatus.FAILED_NEEDS_REVIEW;
          default -> BuyStatus.IN_PROGRESS;
        };
    return new BuyResult(status, e.id(), r.offerId(), r.quantity(), 0, e.amount(), null);
  }

  private BuyResult buyPhase3(UnitOfWork uow, BuyRequest r, JournalEntry entry, BuyPhase1 p1) {
    JournalEntry current = uow.journal().find(entry.id()).orElseThrow();
    if (current.state() != TxState.PREPARED) {
      return replayBuy(current, r);
    }
    Optional<SellOffer> found = uow.offers().findForUpdate(r.offerId());
    boolean available =
        found.isPresent()
            && found.get().status().isOpen()
            && found.get().quantityLeft() >= r.quantity()
            && found.get().unitPrice() * r.quantity() == p1.gross();
    if (!available) {
      refundBuyer(uow, current, r.buyer(), p1.gross(), "offer gone before payment");
      return result(BuyStatus.GONE_REFUND_QUEUED, entry, r, p1, found.orElse(null));
    }
    long now = uow.now();
    SellOffer offer = found.get();
    SellOffer next = offer.afterSale(r.quantity(), now);
    if (!uow.offers().update(next)) {
      throw new JournalSteps.StaleJournalException(current, TxState.COMMITTED);
    }
    uow.ledger()
        .append(
            new LedgerRepository.Entry(
                UUID.randomUUID(),
                current.id(),
                r.buyer(),
                LedgerRepository.Kind.ESCROW_RESERVE,
                p1.gross(),
                now,
                "offer=" + offer.id()));
    if (p1.net() > 0) {
      uow.ledger()
          .append(
              new LedgerRepository.Entry(
                  UUID.randomUUID(),
                  current.id(),
                  offer.seller(),
                  LedgerRepository.Kind.PAYOUT,
                  p1.net(),
                  now,
                  "offer=" + offer.id()));
    }
    if (p1.tax() > 0) {
      uow.ledger()
          .append(
              new LedgerRepository.Entry(
                  UUID.randomUUID(),
                  current.id(),
                  offer.seller(),
                  LedgerRepository.Kind.SALES_TAX,
                  p1.tax(),
                  now,
                  "offer=" + offer.id()));
    }
    uow.claims().add(r.buyer(), null, offer.item(), r.quantity(), current.id(), now);
    JournalEntry committed =
        JournalSteps.to(
            uow, current, TxState.COMMITTED, "offer=" + offer.id() + ";buyer=" + r.buyer());
    if (p1.net() > 0) {
      uow.payouts()
          .enqueue(committed.id(), offer.seller(), PayoutRepository.Kind.PAYOUT, p1.net(), now);
      JournalSteps.to(uow, committed, TxState.PAYOUT_PENDING, "queued");
    } else {
      JournalSteps.chain(
          uow,
          committed,
          "nothing to pay",
          TxState.PAYOUT_PENDING,
          TxState.PAYOUT_IN_PROGRESS,
          TxState.PAYOUT_COMPLETED);
    }
    UUID taxTarget = rates.get().charges().taxAccount();
    if (p1.tax() > 0 && taxTarget != null) {
      DeliveryEngine.queueTax(uow, committed, offer.item(), null, p1.tax(), taxTarget, now);
    }
    return result(BuyStatus.BOUGHT, entry, r, p1, next);
  }

  /** Der Betrag geht ueber die Refund-Queue an den Kaeufer zurueck. */
  private static void refundBuyer(
      UnitOfWork uow, JournalEntry current, UUID buyer, long gross, String reason) {
    long now = uow.now();
    uow.ledger()
        .append(
            new LedgerRepository.Entry(
                UUID.randomUUID(),
                current.id(),
                buyer,
                LedgerRepository.Kind.FAILED,
                gross,
                now,
                reason));
    uow.ledger()
        .append(
            new LedgerRepository.Entry(
                UUID.randomUUID(),
                current.id(),
                buyer,
                LedgerRepository.Kind.REVERSAL,
                gross,
                now,
                reason));
    uow.payouts().enqueue(current.id(), buyer, PayoutRepository.Kind.REFUND, gross, now);
    JournalSteps.chain(uow, current, reason, TxState.COMMITTED, TxState.REFUND_PENDING);
  }

  private BuyResult resolveAfterFailure(BuyRequest r, JournalEntry entry, BuyPhase1 p1) {
    for (int attempt = 1; attempt <= 4; attempt++) {
      try {
        return TxRunner.run(
            storage,
            uow -> {
              JournalEntry current = uow.journal().find(entry.id()).orElseThrow();
              if (current.state() == TxState.PREPARED) {
                refundBuyer(uow, current, r.buyer(), p1.gross(), "purchase failed");
                return result(BuyStatus.GONE_REFUND_QUEUED, entry, r, p1, null);
              }
              return replayBuy(current, r);
            });
      } catch (RuntimeException e) {
        try {
          Thread.sleep(25L * attempt);
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          break;
        }
      }
    }
    return result(BuyStatus.FAILED_NEEDS_REVIEW, entry, r, p1, null);
  }

  private void failJournal(JournalEntry entry, String detail) {
    try {
      TxRunner.run(
          storage,
          uow -> {
            JournalEntry current = uow.journal().find(entry.id()).orElseThrow();
            if (current.state() == TxState.PREPARED) {
              JournalSteps.to(uow, current, TxState.FAILED, detail);
            }
            return null;
          });
    } catch (RuntimeException e) {
      // bleibt PREPARED, die Recovery eskaliert (Abbuchung kann nicht ausgeschlossen werden)
    }
  }

  private void markReview(JournalEntry entry, String detail) {
    try {
      TxRunner.run(
          storage,
          uow -> {
            JournalEntry current = uow.journal().find(entry.id()).orElseThrow();
            if (current.state().canTransitionTo(TxState.MANUAL_REVIEW)) {
              JournalSteps.to(uow, current, TxState.MANUAL_REVIEW, detail);
            }
            return null;
          });
    } catch (RuntimeException e) {
      // bleibt PREPARED, die Recovery eskaliert
    }
  }

  // ------------------------------------------------------------------ Stornieren und Ablaufen

  /** Ausgang von {@link #cancel}. */
  public enum CancelStatus {
    CANCELLED,
    NOT_FOUND,
    NOT_OWNER,
    NOT_ACTIVE
  }

  public record CancelResult(CancelStatus status, SellOffer offer, int returned) {}

  static UUID returnSource(long offerId) {
    return UUID.nameUUIDFromBytes(("offer-return:" + offerId).getBytes(StandardCharsets.UTF_8));
  }

  /** Beendet ein offenes Angebot. Der Rest geht als Rueckgabe an den Verkaeufer. */
  public CancelResult cancel(
      long offerId, String actor, UUID actorId, boolean admin, String reason) {
    return TxRunner.run(
        storage,
        uow -> {
          Optional<SellOffer> found = uow.offers().findForUpdate(offerId);
          if (found.isEmpty()) {
            return new CancelResult(CancelStatus.NOT_FOUND, null, 0);
          }
          SellOffer offer = found.get();
          if (!admin && !offer.seller().equals(actorId)) {
            return new CancelResult(CancelStatus.NOT_OWNER, offer, 0);
          }
          if (!offer.status().isOpen()) {
            return new CancelResult(CancelStatus.NOT_ACTIVE, offer, 0);
          }
          int returned = close(uow, offer, SellOffer.Status.CANCELLED);
          uow.audit()
              .append(
                  new AuditRepository.Entry(
                      actor,
                      "offer.cancel",
                      Long.toString(offerId),
                      reason == null ? "seller" : reason,
                      "returned=" + returned,
                      storage.serverId(),
                      uow.now()));
          return new CancelResult(CancelStatus.CANCELLED, offer, returned);
        });
  }

  private static int close(UnitOfWork uow, SellOffer offer, SellOffer.Status target) {
    long now = uow.now();
    SellOffer next = offer.closed(target, now);
    if (!uow.offers().update(next)) {
      throw new IllegalStateException("offer changed " + offer.id());
    }
    if (offer.quantityLeft() > 0) {
      uow.returns()
          .add(
              offer.seller(),
              null,
              offer.item(),
              offer.quantityLeft(),
              returnSource(offer.id()),
              now);
    }
    return offer.quantityLeft();
  }

  /** Laesst abgelaufene Angebote enden. Gibt die ids der beendeten Angebote zurueck. */
  public List<Long> expireDue(int batchSize, LongConsumer onExpired) {
    List<Long> done = new java.util.ArrayList<>();
    List<SellOffer> due =
        TxRunner.run(storage, uow -> uow.offers().findExpired(uow.now(), batchSize));
    for (SellOffer o : due) {
      try {
        boolean expired =
            TxRunner.run(
                storage,
                uow -> {
                  Optional<SellOffer> found = uow.offers().findForUpdate(o.id());
                  if (found.isEmpty()
                      || !found.get().status().isOpen()
                      || found.get().expiresAt() > uow.now()) {
                    return false;
                  }
                  close(uow, found.get(), SellOffer.Status.EXPIRED);
                  return true;
                });
        if (expired) {
          done.add(o.id());
          try {
            onExpired.accept(o.id());
          } catch (RuntimeException ignored) {
            // ein fehlerhafter Listener darf den Ablauf nicht stoppen
          }
        }
      } catch (RuntimeException e) {
        // naechster Lauf
      }
    }
    return done;
  }
}
