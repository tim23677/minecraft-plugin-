package dev.orderhub.tx;

import static org.assertj.core.api.Assertions.assertThat;

import dev.orderhub.config.Fees;
import dev.orderhub.config.Limits;
import dev.orderhub.config.Rates;
import dev.orderhub.storage.LedgerRepository;
import dev.orderhub.testsupport.Harness;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Die Verkaufssteuer geht auf ein Konto, mit denselben Garantien wie jede Auszahlung. */
class TaxAccountTest {

  private static final UUID OWNER = Harness.player(1);
  private static final UUID SUPPLIER = Harness.player(2);
  private static final UUID TAX = Harness.player(99);

  private static Harness harness(UUID taxAccount) {
    Harness h =
        new Harness(new Fees(0, 1_000, true), Limits.defaults(), new Rates.Charges(taxAccount, 0));
    h.economy.setBalance(OWNER, 1_000_000);
    return h;
  }

  private static java.util.List<JournalEntry> taxJournals(Harness h) {
    return h.storage.snapshot().journal().stream()
        .filter(j -> j.type() == TxType.TAX_PAYOUT)
        .toList();
  }

  @Test
  void theTaxIsPaidToTheAccountAndTheSupplierGetsTheNet() {
    Harness h = harness(TAX);
    long id = h.create(OWNER, 200, 5, 1).orderId();

    h.deliver(id, SUPPLIER, 5);
    h.drainPayouts();

    assertThat(h.economy.balance(SUPPLIER)).isEqualTo(900);
    assertThat(h.economy.balance(TAX)).isEqualTo(100);
    assertThat(taxJournals(h))
        .singleElement()
        .satisfies(j -> {
          assertThat(j.state()).isEqualTo(TxState.PAYOUT_COMPLETED);
          assertThat(j.playerId()).isEqualTo(TAX);
          assertThat(j.amount()).isEqualTo(100);
        });
    assertThat(h.economy.duplicateReferences()).isEmpty();
  }

  @Test
  void theSalesTaxStaysInTheLedgerEvenWhenItIsPaidOut() {
    Harness h = harness(TAX);
    long id = h.create(OWNER, 200, 5, 1).orderId();

    h.deliver(id, SUPPLIER, 5);

    assertThat(h.storage.snapshot().ledger())
        .anyMatch(e -> e.kind() == LedgerRepository.Kind.SALES_TAX && e.amount() == 100);
  }

  @Test
  void withoutAnAccountTheTaxIsNotPaidToAnyone() {
    Harness h = harness(null);
    long id = h.create(OWNER, 200, 5, 1).orderId();

    h.deliver(id, SUPPLIER, 5);
    h.drainPayouts();

    assertThat(taxJournals(h)).isEmpty();
    assertThat(h.economy.balance(TAX)).isZero();
  }

  @Test
  void noTaxMeansNoTaxEntry() {
    Harness h = new Harness(Fees.none(), Limits.defaults(), new Rates.Charges(TAX, 0));
    h.economy.setBalance(OWNER, 1_000_000);
    long id = h.create(OWNER, 200, 5, 1).orderId();

    h.deliver(id, SUPPLIER, 5);

    assertThat(taxJournals(h)).isEmpty();
  }

  @Test
  void aFailingDepositIsRetriedAndNeverPaidTwice() {
    Harness h = harness(TAX);
    long id = h.create(OWNER, 200, 5, 1).orderId();
    h.deliver(id, SUPPLIER, 5);
    h.economy.failNext(
        dev.orderhub.testsupport.InMemoryEconomy.Op.DEPOSIT,
        dev.orderhub.testsupport.InMemoryEconomy.Mode.RETURN_FAILED);

    h.drainPayouts();

    assertThat(h.economy.balance(TAX)).isEqualTo(100);
    assertThat(h.economy.balance(SUPPLIER)).isEqualTo(900);
    assertThat(h.economy.duplicateReferences()).isEmpty();
  }

  @Test
  void aTaxEntryWhoseQueueRowWasLostIsQueuedAgainByTheRecovery() {
    Harness h = harness(TAX);
    long id = h.create(OWNER, 200, 5, 1).orderId();
    h.deliver(id, SUPPLIER, 5);
    h.restart();

    h.recovery.runAtStartup();
    h.drainPayouts();

    assertThat(h.economy.balance(TAX)).isEqualTo(100);
    assertThat(h.economy.duplicateReferences()).isEmpty();
  }
}
