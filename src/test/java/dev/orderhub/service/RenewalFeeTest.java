package dev.orderhub.service;

import static org.assertj.core.api.Assertions.assertThat;

import dev.orderhub.config.Fees;
import dev.orderhub.config.Limits;
import dev.orderhub.config.Rates;
import dev.orderhub.domain.Order;
import dev.orderhub.domain.OrderStatus;
import dev.orderhub.service.OrderService.CreateOrderRequest;
import dev.orderhub.storage.LedgerRepository;
import dev.orderhub.testsupport.Harness;
import dev.orderhub.testsupport.InMemoryEconomy;
import dev.orderhub.testsupport.Invariants;
import dev.orderhub.tx.JournalEntry;
import dev.orderhub.tx.TxState;
import dev.orderhub.tx.TxType;
import java.time.Duration;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Gebuehr fuer die automatische Verlaengerung: abbuchen, verlaengern, bei Fehlern sicher enden. */
class RenewalFeeTest {

  private static final UUID OWNER = Harness.player(1);
  private static final long MONEY = 1_000_000;

  private static Harness harness(int renewalFeeBp) {
    Harness h = new Harness(Fees.none(), Limits.defaults(), new Rates.Charges(null, renewalFeeBp));
    h.economy.setBalance(OWNER, MONEY);
    return h;
  }

  /** 10 Stueck zu 1000, Escrow 10000, Laufzeit eine Stunde, Auto-Verlaengerung an. */
  private static long renewing(Harness h) {
    var result =
        h.orders.createOrder(
            new CreateOrderRequest(
                UUID.randomUUID(),
                OWNER,
                Harness.item("minecraft:gold_ingot"),
                1_000,
                10,
                1,
                Duration.ofHours(1),
                true,
                "x",
                100,
                false));
    assertThat(result.success()).isTrue();
    return result.orderId();
  }

  private static Order order(Harness h, long id) {
    return h.storage.read(uow -> uow.orders().find(id).orElseThrow());
  }

  private static void expire(Harness h) {
    h.clock.advance(Duration.ofHours(2).toMillis());
  }

  private static java.util.List<JournalEntry> feeJournals(Harness h) {
    return h.storage.snapshot().journal().stream()
        .filter(j -> j.type() == TxType.RENEW_FEE)
        .toList();
  }

  @Test
  void theFeeIsChargedAndTheOrderIsRenewed() {
    Harness h = harness(100); // 1 % von 10000 = 100
    long id = renewing(h);
    long before = h.economy.balance(OWNER);
    expire(h);

    var report = h.orders.expireDue(10);

    assertThat(report.renewed()).isEqualTo(1);
    assertThat(order(h, id).status()).isEqualTo(OrderStatus.ACTIVE);
    assertThat(order(h, id).expiresAt()).isGreaterThan(h.clock.millis());
    assertThat(order(h, id).escrowRemaining()).isEqualTo(10_000);
    assertThat(h.economy.balance(OWNER)).isEqualTo(before - 100);
    assertThat(feeJournals(h))
        .singleElement()
        .satisfies(j -> {
          assertThat(j.state()).isEqualTo(TxState.COMMITTED);
          assertThat(j.amount()).isEqualTo(100);
        });
    assertThat(h.storage.snapshot().ledger())
        .anyMatch(e ->
            e.kind() == LedgerRepository.Kind.CREATE_FEE
                && e.amount() == 100
                && e.note().startsWith("renewal"));
    assertThat(Invariants.check(h, MONEY)).isEmpty();
  }

  @Test
  void aSecondRunInTheSamePeriodChargesNothingMore() {
    Harness h = harness(100);
    renewing(h);
    expire(h);
    h.orders.expireDue(10);
    long after = h.economy.balance(OWNER);

    h.orders.expireDue(10);

    assertThat(h.economy.balance(OWNER)).isEqualTo(after);
    assertThat(feeJournals(h)).hasSize(1);
  }

  @Test
  void withoutAFeeTheOrderIsRenewedAsBefore() {
    Harness h = harness(0);
    long id = renewing(h);
    long before = h.economy.balance(OWNER);
    expire(h);

    assertThat(h.orders.expireDue(10).renewed()).isEqualTo(1);

    assertThat(h.economy.balance(OWNER)).isEqualTo(before);
    assertThat(feeJournals(h)).isEmpty();
    assertThat(order(h, id).status()).isEqualTo(OrderStatus.ACTIVE);
  }

  @Test
  void anOwnerWhoCannotPayLetsTheOrderExpireWithARefund() {
    Harness h = harness(100);
    long id = renewing(h);
    h.economy.setBalance(OWNER, 50); // weniger als die Gebuehr
    expire(h);

    var report = h.orders.expireDue(10);

    assertThat(report.expired()).isEqualTo(1);
    assertThat(order(h, id).status()).isEqualTo(OrderStatus.EXPIRED);
    h.drainPayouts();
    assertThat(h.economy.balance(OWNER)).isEqualTo(50 + 10_000);
    assertThat(feeJournals(h))
        .singleElement()
        .extracting(JournalEntry::state)
        .isEqualTo(TxState.FAILED);
  }

  @Test
  void anUnavailableEconomyKeepsTheOrderAndTriesAgainLater() {
    Harness h = harness(100);
    long id = renewing(h);
    expire(h);
    h.economy.setUnavailable(true);

    var first = h.orders.expireDue(10);

    assertThat(first.renewed()).isZero();
    assertThat(first.expired()).isZero();
    assertThat(order(h, id).status()).isEqualTo(OrderStatus.ACTIVE);
    assertThat(order(h, id).escrowRemaining()).isEqualTo(10_000);

    h.economy.setUnavailable(false);
    h.clock.advance(Duration.ofMinutes(2).toMillis());
    assertThat(h.orders.expireDue(10).renewed()).isEqualTo(1);
    assertThat(Invariants.check(h, MONEY)).isEmpty();
  }

  @Test
  void anUnknownWithdrawOutcomeGoesToManualReviewAndDoesNotRenew() {
    Harness h = harness(100);
    long id = renewing(h);
    expire(h);
    long oldExpiry = order(h, id).expiresAt();
    h.economy.failNext(InMemoryEconomy.Op.WITHDRAW, InMemoryEconomy.Mode.THROW_AFTER);

    var report = h.orders.expireDue(10);

    assertThat(report.renewed()).isZero();
    assertThat(order(h, id).expiresAt()).isEqualTo(oldExpiry);
    assertThat(feeJournals(h))
        .singleElement()
        .extracting(JournalEntry::state)
        .isEqualTo(TxState.MANUAL_REVIEW);
  }

  @Test
  void aCrashAfterTheWithdrawLeavesAnEntryForTheRecovery() {
    Harness h = harness(100);
    renewing(h);
    expire(h);
    h.economy.crashAfterMutation(1);

    try {
      h.orders.expireDue(10);
    } catch (RuntimeException | Error expected) {
      // simulierter Prozessabbruch
    }
    h.restart();
    var report = h.recovery.runAtStartup();

    assertThat(report.escalations()).anyMatch(e -> e.type() == TxType.RENEW_FEE);
    assertThat(feeJournals(h))
        .singleElement()
        .extracting(JournalEntry::state)
        .isEqualTo(TxState.MANUAL_REVIEW);
  }
}
