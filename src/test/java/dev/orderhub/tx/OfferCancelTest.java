package dev.orderhub.tx;

import static org.assertj.core.api.Assertions.assertThat;

import dev.orderhub.domain.SellOffer;
import dev.orderhub.testsupport.Harness;
import dev.orderhub.tx.OfferEngine.BuyRequest;
import dev.orderhub.tx.OfferEngine.CancelStatus;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Stornieren und Ablaufen: der Rest geht genau einmal an den Verkaeufer zurueck. */
class OfferCancelTest {

  private static final UUID SELLER = Harness.player(1);
  private static final UUID BUYER = Harness.player(2);

  private static Harness harness() {
    Harness h = new Harness();
    h.economy.setBalance(BUYER, 1_000_000);
    return h;
  }

  private static long offer(Harness h, int qty) {
    var p =
        h.offers.prepareCreate(
            new OfferEngine.CreateRequest(
                SELLER,
                Harness.item("minecraft:diamond"),
                qty,
                100,
                UUID.randomUUID().toString(),
                qty,
                "ores"));
    h.offers.confirmItemsRemoved(p.journalId());
    return h.offers.commitCreate(p.journalId()).offer().id();
  }

  private static SellOffer find(Harness h, long id) {
    return h.storage.read(uow -> uow.offers().find(id).orElseThrow());
  }

  private static int returned(Harness h, UUID owner) {
    return h.storage.snapshot().returns().stream()
        .filter(p -> p.owner().equals(owner))
        .mapToInt(p -> p.quantity())
        .sum();
  }

  @Test
  void theSellerCancelsAndGetsTheRestBack() {
    Harness h = harness();
    long id = offer(h, 10);
    h.offers.buy(new BuyRequest(id, BUYER, 4, "n", BuyRequest.PRICE_UNCHECKED, false));

    var r = h.offers.cancel(id, "seller", SELLER, false, null);

    assertThat(r.status()).isEqualTo(CancelStatus.CANCELLED);
    assertThat(r.returned()).isEqualTo(6);
    assertThat(find(h, id).status()).isEqualTo(SellOffer.Status.CANCELLED);
    assertThat(returned(h, SELLER)).isEqualTo(6);
  }

  @Test
  void anotherPlayerCannotCancelButAnAdminCan() {
    Harness h = harness();
    long id = offer(h, 3);

    assertThat(h.offers.cancel(id, "x", BUYER, false, null).status())
        .isEqualTo(CancelStatus.NOT_OWNER);
    assertThat(find(h, id).status()).isEqualTo(SellOffer.Status.ACTIVE);

    assertThat(h.offers.cancel(id, "admin", BUYER, true, "spam").status())
        .isEqualTo(CancelStatus.CANCELLED);
    assertThat(returned(h, SELLER)).isEqualTo(3);
    List<dev.orderhub.storage.AuditRepository.Entry> audit =
        h.storage.read(uow -> uow.audit().recent(10));
    assertThat(audit).anyMatch(a -> a.action().equals("offer.cancel") && a.reason().equals("spam"));
  }

  @Test
  void cancellingTwiceReturnsTheItemsOnlyOnce() {
    Harness h = harness();
    long id = offer(h, 3);

    h.offers.cancel(id, "s", SELLER, false, null);
    assertThat(h.offers.cancel(id, "s", SELLER, false, null).status())
        .isEqualTo(CancelStatus.NOT_ACTIVE);

    assertThat(returned(h, SELLER)).isEqualTo(3);
  }

  @Test
  void aSoldOutOrUnknownOfferCannotBeCancelled() {
    Harness h = harness();
    long id = offer(h, 1);
    h.offers.buy(new BuyRequest(id, BUYER, 1, "n", BuyRequest.PRICE_UNCHECKED, false));

    assertThat(h.offers.cancel(id, "s", SELLER, false, null).status())
        .isEqualTo(CancelStatus.NOT_ACTIVE);
    assertThat(h.offers.cancel(999, "s", SELLER, false, null).status())
        .isEqualTo(CancelStatus.NOT_FOUND);
    assertThat(returned(h, SELLER)).isZero();
  }

  @Test
  void expiredOffersEndAndReturnTheirRest() {
    Harness h = harness();
    long expiring = offer(h, 5);
    h.offers.buy(new BuyRequest(expiring, BUYER, 2, "n", BuyRequest.PRICE_UNCHECKED, false));
    h.clock.advance(Duration.ofHours(24 * 7 + 1).toMillis());
    long fresh = offer(h, 2);
    List<Long> notified = new ArrayList<>();

    var done = h.offers.expireDue(10, notified::add);

    assertThat(done).containsExactly(expiring);
    assertThat(notified).containsExactly(expiring);
    assertThat(find(h, expiring).status()).isEqualTo(SellOffer.Status.EXPIRED);
    assertThat(find(h, fresh).status()).isEqualTo(SellOffer.Status.ACTIVE);
    assertThat(returned(h, SELLER)).isEqualTo(3);
  }

  @Test
  void expiringAgainChangesNothing() {
    Harness h = harness();
    offer(h, 2);
    h.clock.advance(Duration.ofHours(24 * 7 + 1).toMillis());

    h.offers.expireDue(10, id -> {});
    assertThat(h.offers.expireDue(10, id -> {})).isEmpty();

    assertThat(returned(h, SELLER)).isEqualTo(2);
  }
}
