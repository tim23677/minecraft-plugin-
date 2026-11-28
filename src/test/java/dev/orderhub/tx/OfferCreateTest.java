package dev.orderhub.tx;

import static org.assertj.core.api.Assertions.assertThat;

import dev.orderhub.config.Fees;
import dev.orderhub.config.Limits;
import dev.orderhub.config.Rates;
import dev.orderhub.domain.SellOffer;
import dev.orderhub.storage.HoldRepository;
import dev.orderhub.testsupport.Harness;
import dev.orderhub.tx.OfferEngine.CommitStatus;
import dev.orderhub.tx.OfferEngine.PrepareStatus;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Einstellen eines Verkaufsangebots: gleiche Absturzsicherung wie die Lieferung. */
class OfferCreateTest {

  private static final UUID SELLER = Harness.player(1);

  private static Harness harness() {
    return new Harness();
  }

  private static OfferEngine.CreateRequest request(String nonce, int qty, int held, long price) {
    return new OfferEngine.CreateRequest(
        SELLER, Harness.item("minecraft:diamond"), qty, price, nonce, held, "ores");
  }

  private static List<SellOffer> offers(Harness h) {
    return h.storage.read(uow -> uow.offers().search(null, 0, 100));
  }

  private static JournalEntry journal(Harness h, UUID id) {
    return h.storage.read(uow -> uow.journal().find(id).orElseThrow());
  }

  private static int returned(Harness h) {
    return h.storage.snapshot().returns().stream().mapToInt(p -> p.quantity()).sum();
  }

  @Test
  void prepareConfirmCommitCreatesTheOfferAndConsumesTheHold() {
    Harness h = harness();
    var p = h.offers.prepareCreate(request("n1", 5, 5, 1_000));
    assertThat(p.status()).isEqualTo(PrepareStatus.PREPARED);
    assertThat(offers(h)).isEmpty(); // prepare legt noch nichts an

    assertThat(h.offers.confirmItemsRemoved(p.journalId()))
        .isEqualTo(OfferEngine.ConfirmResult.CONFIRMED);
    var c = h.offers.commitCreate(p.journalId());

    assertThat(c.status()).isEqualTo(CommitStatus.COMMITTED);
    assertThat(offers(h))
        .singleElement()
        .satisfies(o -> {
          assertThat(o.seller()).isEqualTo(SELLER);
          assertThat(o.unitPrice()).isEqualTo(1_000);
          assertThat(o.quantityLeft()).isEqualTo(5);
          assertThat(o.status()).isEqualTo(SellOffer.Status.ACTIVE);
          assertThat(o.category()).isEqualTo("ores");
          assertThat(o.expiresAt()).isGreaterThan(o.createdAt());
        });
    assertThat(journal(h, p.journalId()).state()).isEqualTo(TxState.COMMITTED);
    assertThat(h.storage.holds().get(0).state()).isEqualTo(HoldRepository.State.CONSUMED);
    assertThat(returned(h)).isZero();
  }

  @Test
  void aSurplusInTheMenuGoesBackToTheSeller() {
    Harness h = harness();
    var p = h.offers.prepareCreate(request("n1", 5, 8, 1_000));
    h.offers.confirmItemsRemoved(p.journalId());
    h.offers.commitCreate(p.journalId());

    assertThat(offers(h)).singleElement().extracting(SellOffer::quantityLeft).isEqualTo(5);
    assertThat(returned(h)).isEqualTo(3);
  }

  @Test
  void invalidInputCreatesNeitherJournalNorHold() {
    Harness h = harness();
    assertThat(h.offers.prepareCreate(request("a", 5, 5, 0)).status())
        .isEqualTo(PrepareStatus.INVALID_PRICE);
    assertThat(h.offers.prepareCreate(request("b", 0, 5, 100)).status())
        .isEqualTo(PrepareStatus.INVALID_QUANTITY);
    assertThat(h.offers.prepareCreate(request("c", 5, 3, 100)).status())
        .isEqualTo(PrepareStatus.INVALID_QUANTITY); // weniger im Menue als angeboten
    assertThat(h.offers.prepareCreate(request("d", 99_999_999, 99_999_999, 100)).status())
        .isEqualTo(PrepareStatus.INVALID_QUANTITY);

    assertThat(h.storage.snapshot().journal()).isEmpty();
    assertThat(h.storage.holds()).isEmpty();
  }

  @Test
  void theLimitOfOpenOffersIsEnforced() {
    Harness h = harness();
    for (int i = 0; i < 5; i++) {
      var p = h.offers.prepareCreate(request("n" + i, 1, 1, 100));
      assertThat(p.status()).isEqualTo(PrepareStatus.PREPARED);
      h.offers.confirmItemsRemoved(p.journalId());
      h.offers.commitCreate(p.journalId());
    }

    assertThat(h.offers.prepareCreate(request("extra", 1, 1, 100)).status())
        .isEqualTo(PrepareStatus.LIMIT_REACHED);
    assertThat(offers(h)).hasSize(5);
  }

  @Test
  void offersCanBeSwitchedOff() {
    Harness h = new Harness(Fees.none(), Limits.defaults(), Rates.Charges.NONE);
    var off =
        new dev.orderhub.tx.OfferEngine(
            h.storage,
            h.economy,
            () ->
                new Rates(
                    Limits.defaults(),
                    Fees.none(),
                    h.expiry,
                    Rates.Charges.NONE,
                    new Rates.Offers(0, 168)));
    assertThat(off.prepareCreate(request("n", 1, 1, 100)).status())
        .isEqualTo(PrepareStatus.DISABLED);
  }

  @Test
  void theSameAttemptTwiceCreatesOneOffer() {
    Harness h = harness();
    var p = h.offers.prepareCreate(request("same", 2, 2, 100));
    assertThat(h.offers.prepareCreate(request("same", 2, 2, 100)).status())
        .isEqualTo(PrepareStatus.ALREADY_PREPARED);
    h.offers.confirmItemsRemoved(p.journalId());
    h.offers.commitCreate(p.journalId());

    assertThat(h.offers.commitCreate(p.journalId()).status())
        .isEqualTo(CommitStatus.ALREADY_COMMITTED);
    assertThat(offers(h)).hasSize(1);
  }

  @Test
  void abortingBeforeTheItemsLeftTheMenuConsumesTheHoldAndStoresNoReturn() {
    Harness h = harness();
    var p = h.offers.prepareCreate(request("n", 2, 2, 100));

    assertThat(h.offers.abortCreate(p.journalId())).isEqualTo(OfferEngine.AbortResult.ABORTED);

    assertThat(journal(h, p.journalId()).state()).isEqualTo(TxState.FAILED);
    assertThat(h.storage.holds().get(0).state()).isEqualTo(HoldRepository.State.CONSUMED);
    assertThat(returned(h)).isZero(); // der Aufrufer gibt selbst zurueck
    assertThat(offers(h)).isEmpty();
  }

  @Test
  void abortingAfterTheItemsLeftTheMenuStoresTheWholeHoldAsReturn() {
    Harness h = harness();
    var p = h.offers.prepareCreate(request("n", 2, 6, 100));
    h.offers.confirmItemsRemoved(p.journalId());

    assertThat(h.offers.abortCreate(p.journalId()))
        .isEqualTo(OfferEngine.AbortResult.ABORTED_ITEMS_RETURNED);

    assertThat(returned(h)).isEqualTo(6);
    assertThat(offers(h)).isEmpty();
  }

  @Test
  void aCrashAfterPrepareReturnsTheItemsAndCreatesNoOffer() {
    Harness h = harness();
    var p = h.offers.prepareCreate(request("n", 3, 3, 100));
    h.restart();

    h.recovery.runAtStartup();

    assertThat(journal(h, p.journalId()).state()).isEqualTo(TxState.FAILED);
    assertThat(returned(h)).isEqualTo(3);
    assertThat(offers(h)).isEmpty();
    assertThat(h.storage.holds().get(0).state()).isEqualTo(HoldRepository.State.RELEASED);
  }

  @Test
  void aCrashAfterTheItemsLeftTheMenuReturnsThemToo() {
    Harness h = harness();
    var p = h.offers.prepareCreate(request("n", 3, 4, 100));
    h.offers.confirmItemsRemoved(p.journalId());
    h.restart();

    h.recovery.runAtStartup();

    assertThat(journal(h, p.journalId()).state()).isEqualTo(TxState.FAILED);
    assertThat(returned(h)).isEqualTo(4);
    assertThat(offers(h)).isEmpty();
  }

  @Test
  void recoveryNeverReturnsItemsOfAnOfferThatWasCreated() {
    Harness h = harness();
    var p = h.offers.prepareCreate(request("n", 3, 3, 100));
    h.offers.confirmItemsRemoved(p.journalId());
    h.offers.commitCreate(p.journalId());
    h.restart();

    h.recovery.runAtStartup();

    assertThat(returned(h)).isZero();
    assertThat(offers(h)).hasSize(1);
  }

  @Test
  void aClosedAttemptCanNeverBePreparedLater() {
    Harness h = harness();

    assertThat(h.offers.closeAttempt(SELLER, "late"))
        .isEqualTo(OfferEngine.AttemptStatus.NEVER_PREPARED);

    assertThat(h.offers.prepareCreate(request("late", 1, 1, 100)).status())
        .isEqualTo(PrepareStatus.KEY_ALREADY_FAILED);
    assertThat(h.storage.holds()).isEmpty();
  }

  @Test
  void closingAnAttemptThatExistsLeavesTheItemsToTheHold() {
    Harness h = harness();
    h.offers.prepareCreate(request("n", 1, 1, 100));

    assertThat(h.offers.closeAttempt(SELLER, "n")).isEqualTo(OfferEngine.AttemptStatus.EXISTS);
  }
}
