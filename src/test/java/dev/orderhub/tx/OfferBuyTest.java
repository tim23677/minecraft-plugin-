package dev.orderhub.tx;

import static org.assertj.core.api.Assertions.assertThat;

import dev.orderhub.config.Fees;
import dev.orderhub.config.Limits;
import dev.orderhub.config.Rates;
import dev.orderhub.domain.SellOffer;
import dev.orderhub.testsupport.Harness;
import dev.orderhub.testsupport.InMemoryEconomy;
import dev.orderhub.testsupport.InterceptingStorage;
import dev.orderhub.testsupport.Invariants;
import dev.orderhub.tx.OfferEngine.BuyRequest;
import dev.orderhub.tx.OfferEngine.BuyStatus;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Kauf aus einem Verkaufsangebot: Geld, Items und Journal bleiben in jedem Fall stimmig. */
class OfferBuyTest {

  private static final UUID SELLER = Harness.player(1);
  private static final UUID BUYER = Harness.player(2);
  private static final UUID OTHER = Harness.player(3);
  private static final UUID TAX = Harness.player(99);
  private static final long MONEY = 1_000_000;

  private static Harness harness(int taxBp, UUID taxAccount) {
    Harness h =
        new Harness(new Fees(0, taxBp, true), Limits.defaults(), new Rates.Charges(taxAccount, 0));
    h.economy.setBalance(BUYER, MONEY);
    h.economy.setBalance(OTHER, MONEY);
    return h;
  }

  private static long offer(Harness h, int qty, long price) {
    var p =
        h.offers.prepareCreate(
            new OfferEngine.CreateRequest(
                SELLER,
                Harness.item("minecraft:diamond"),
                qty,
                price,
                UUID.randomUUID().toString(),
                qty,
                "ores"));
    h.offers.confirmItemsRemoved(p.journalId());
    return h.offers.commitCreate(p.journalId()).offer().id();
  }

  private static SellOffer find(Harness h, long id) {
    return h.storage.read(uow -> uow.offers().find(id).orElseThrow());
  }

  private static BuyRequest request(long id, UUID buyer, int qty) {
    return new BuyRequest(
        id, buyer, qty, UUID.randomUUID().toString(), BuyRequest.PRICE_UNCHECKED, false);
  }

  private static int claimed(Harness h, UUID owner) {
    return h.storage.snapshot().claims().stream()
        .filter(c -> c.owner().equals(owner))
        .mapToInt(c -> c.quantity())
        .sum();
  }

  private static void conserved(Harness h) {
    long total = MONEY * 2;
    assertThat(Invariants.check(h, total)).isEmpty();
  }

  @Test
  void buyingEverythingMovesMoneyItemsAndClosesTheOffer() {
    Harness h = harness(1_000, null); // 10 % Steuer
    long id = offer(h, 5, 200);

    var r = h.offers.buy(request(id, BUYER, 5));

    assertThat(r.status()).isEqualTo(BuyStatus.BOUGHT);
    assertThat(r.gross()).isEqualTo(1_000);
    assertThat(r.net()).isEqualTo(900);
    assertThat(h.economy.balance(BUYER)).isEqualTo(MONEY - 1_000);
    assertThat(find(h, id).status()).isEqualTo(SellOffer.Status.SOLD);
    assertThat(find(h, id).quantityLeft()).isZero();
    assertThat(claimed(h, BUYER)).isEqualTo(5);

    h.drainPayouts();
    assertThat(h.economy.balance(SELLER)).isEqualTo(900);
    conserved(h);
  }

  @Test
  void aPartialPurchaseLeavesTheRestOnOffer() {
    Harness h = harness(0, null);
    long id = offer(h, 10, 100);

    var r = h.offers.buy(request(id, BUYER, 4));

    assertThat(r.status()).isEqualTo(BuyStatus.BOUGHT);
    assertThat(find(h, id).quantityLeft()).isEqualTo(6);
    assertThat(find(h, id).status()).isEqualTo(SellOffer.Status.ACTIVE);
    h.drainPayouts();
    assertThat(h.economy.balance(SELLER)).isEqualTo(400);
    conserved(h);
  }

  @Test
  void theTaxCanGoToAnAccount() {
    Harness h = harness(1_000, TAX);
    long id = offer(h, 5, 200);

    h.offers.buy(request(id, BUYER, 5));
    h.drainPayouts();

    assertThat(h.economy.balance(SELLER)).isEqualTo(900);
    assertThat(h.economy.balance(TAX)).isEqualTo(100);
    assertThat(h.economy.duplicateReferences()).isEmpty();
  }

  @Test
  void refusedPurchasesMoveNothing() {
    Harness h = harness(0, null);
    long id = offer(h, 3, 100);
    long before = h.economy.mutationCount();

    assertThat(h.offers.buy(request(id, SELLER, 1)).status()).isEqualTo(BuyStatus.OWN_OFFER);
    assertThat(h.offers.buy(request(id, BUYER, 4)).status()).isEqualTo(BuyStatus.NOT_ENOUGH_LEFT);
    assertThat(h.offers.buy(request(id, BUYER, 0)).status()).isEqualTo(BuyStatus.INVALID_QUANTITY);
    assertThat(h.offers.buy(request(999, BUYER, 1)).status()).isEqualTo(BuyStatus.NOT_FOUND);
    assertThat(h.offers.buy(new BuyRequest(id, BUYER, 1, "p", 50, false)).status())
        .isEqualTo(BuyStatus.PRICE_CHANGED);

    assertThat(h.economy.mutationCount()).isEqualTo(before);
    assertThat(find(h, id).quantityLeft()).isEqualTo(3);
    assertThat(claimed(h, BUYER)).isZero();
  }

  @Test
  void aSoldOutOfferCannotBeBoughtAgain() {
    Harness h = harness(0, null);
    long id = offer(h, 1, 100);
    h.offers.buy(request(id, BUYER, 1));

    assertThat(h.offers.buy(request(id, OTHER, 1)).status()).isEqualTo(BuyStatus.NOT_ACTIVE);
    assertThat(h.economy.balance(OTHER)).isEqualTo(MONEY);
  }

  @Test
  void anEmptyWalletBuysNothing() {
    Harness h = harness(0, null);
    h.economy.setBalance(BUYER, 50);
    long id = offer(h, 1, 100);

    var r = h.offers.buy(request(id, BUYER, 1));

    assertThat(r.status()).isEqualTo(BuyStatus.INSUFFICIENT_FUNDS);
    assertThat(find(h, id).quantityLeft()).isEqualTo(1);
    assertThat(claimed(h, BUYER)).isZero();
    assertThat(h.economy.balance(BUYER)).isEqualTo(50);
    assertThat(h.storage.snapshot().journal())
        .filteredOn(j -> j.type() == TxType.OFFER_BUY)
        .singleElement()
        .extracting(JournalEntry::state)
        .isEqualTo(TxState.FAILED);
  }

  @Test
  void anUnavailableEconomyBuysNothing() {
    Harness h = harness(0, null);
    long id = offer(h, 1, 100);
    h.economy.setUnavailable(true);

    assertThat(h.offers.buy(request(id, BUYER, 1)).status())
        .isEqualTo(BuyStatus.ECONOMY_UNAVAILABLE);
    assertThat(find(h, id).quantityLeft()).isEqualTo(1);
  }

  @Test
  void anUnknownWithdrawOutcomeGoesToManualReviewAndSellsNothing() {
    Harness h = harness(0, null);
    long id = offer(h, 1, 100);
    h.economy.failNext(InMemoryEconomy.Op.WITHDRAW, InMemoryEconomy.Mode.THROW_AFTER);

    var r = h.offers.buy(request(id, BUYER, 1));

    assertThat(r.status()).isEqualTo(BuyStatus.ECONOMY_UNCERTAIN);
    assertThat(find(h, id).quantityLeft()).isEqualTo(1);
    assertThat(claimed(h, BUYER)).isZero();
    assertThat(h.storage.snapshot().journal())
        .filteredOn(j -> j.type() == TxType.OFFER_BUY)
        .singleElement()
        .extracting(JournalEntry::state)
        .isEqualTo(TxState.MANUAL_REVIEW);
  }

  @Test
  void theSameAttemptTwiceChargesOnce() {
    Harness h = harness(0, null);
    long id = offer(h, 5, 100);
    var req = new BuyRequest(id, BUYER, 2, "same", BuyRequest.PRICE_UNCHECKED, false);

    assertThat(h.offers.buy(req).status()).isEqualTo(BuyStatus.BOUGHT);
    assertThat(h.offers.buy(req).status()).isEqualTo(BuyStatus.ALREADY_BOUGHT);

    assertThat(h.economy.balance(BUYER)).isEqualTo(MONEY - 200);
    assertThat(claimed(h, BUYER)).isEqualTo(2);
    assertThat(find(h, id).quantityLeft()).isEqualTo(3);
  }

  @Test
  void anOfferCancelledAfterThePaymentRefundsTheBuyer() {
    Harness h = harness(0, null);
    long id = offer(h, 2, 100);
    // Vor der zweiten Transaktion (Phase 3) storniert der Verkaeufer.
    var spy =
        new InterceptingStorage(
            h.storage, 2, () -> h.offers.cancel(id, "seller", SELLER, false, null));
    var engine =
        new OfferEngine(spy, h.economy, () -> new Rates(h.limits, h.fees, h.expiry, h.charges));

    var r = engine.buy(request(id, BUYER, 2));

    assertThat(spy.fired()).isTrue();
    assertThat(r.status()).isEqualTo(BuyStatus.GONE_REFUND_QUEUED);
    assertThat(claimed(h, BUYER)).isZero();
    h.drainPayouts();
    assertThat(h.economy.balance(BUYER)).isEqualTo(MONEY);
    assertThat(h.economy.duplicateReferences()).isEmpty();
    conserved(h);
  }

  @Test
  void aCrashAfterTheWithdrawEscalatesToManualReview() {
    Harness h = harness(0, null);
    long id = offer(h, 1, 100);
    h.economy.crashAfterMutation(1);

    try {
      h.offers.buy(request(id, BUYER, 1));
    } catch (RuntimeException | Error expected) {
      // simulierter Prozessabbruch
    }
    h.restart();
    var report = h.recovery.runAtStartup();

    assertThat(report.escalations()).anyMatch(e -> e.type() == TxType.OFFER_BUY);
    assertThat(find(h, id).quantityLeft()).isEqualTo(1);
    assertThat(claimed(h, BUYER)).isZero();
  }

  @Test
  void aCrashAfterThePurchaseStillPaysTheSellerExactlyOnce() {
    Harness h = harness(0, null);
    long id = offer(h, 2, 100);
    h.offers.buy(request(id, BUYER, 2));
    h.restart();

    h.recovery.runAtStartup();
    h.drainPayouts();

    assertThat(h.economy.balance(SELLER)).isEqualTo(200);
    assertThat(h.economy.duplicateReferences()).isEmpty();
    conserved(h);
  }

  @Test
  void twoBuyersForTheLastItemsEndWithExactlyOnePurchase() throws Exception {
    Harness h = harness(0, null);
    long id = offer(h, 3, 100);
    var pool = java.util.concurrent.Executors.newFixedThreadPool(2);
    try {
      var a = pool.submit(() -> h.offers.buy(request(id, BUYER, 3)));
      var b = pool.submit(() -> h.offers.buy(request(id, OTHER, 3)));
      var results = java.util.List.of(a.get().status(), b.get().status());

      assertThat(results).containsOnlyOnce(BuyStatus.BOUGHT);
      assertThat(find(h, id).quantityLeft()).isZero();
      assertThat(claimed(h, BUYER) + claimed(h, OTHER)).isEqualTo(3);
      h.drainPayouts();
      assertThat(h.economy.balance(SELLER)).isEqualTo(300);
      conserved(h);
    } finally {
      pool.shutdownNow();
    }
  }
}
