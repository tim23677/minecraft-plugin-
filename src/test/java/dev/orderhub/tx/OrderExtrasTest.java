package dev.orderhub.tx;

import static org.assertj.core.api.Assertions.assertThat;

import dev.orderhub.domain.OrderExtras;
import dev.orderhub.domain.OrderOptions;
import dev.orderhub.service.OrderService;
import dev.orderhub.testsupport.Harness;
import dev.orderhub.tx.DeliveryEngine.PrepareStatus;
import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

/** Notiz und bevorzugte Lieferanten: Speichern beim Anlegen und Pruefen bei der Lieferung. */
class OrderExtrasTest {

  private static final UUID OWNER = Harness.player(1);
  private static final UUID ALLOWED = Harness.player(2);
  private static final UUID OTHER = Harness.player(3);

  private static long create(Harness h, OrderExtras extras) {
    var request =
        new OrderService.CreateOrderRequest(
            UUID.randomUUID(),
            OWNER,
            Harness.item("minecraft:diamond"),
            100,
            5,
            1,
            null,
            false,
            "ores",
            100,
            false,
            OrderService.CreateOrderRequest.FEE_UNCHECKED,
            OrderOptions.EXACT,
            null,
            extras);
    var result = h.orders.createOrder(request);
    assertThat(result.success()).isTrue();
    return result.orderId();
  }

  private static Harness harness() {
    Harness h = new Harness();
    h.economy.setBalance(OWNER, 1_000_000);
    return h;
  }

  @Test
  void noteAndSuppliersArePersistedWithTheOrder() {
    Harness h = harness();
    long id = create(h, new OrderExtras("for the farm", Set.of(ALLOWED)));

    java.util.Optional<String> note = h.storage.read(uow -> uow.orders().note(id));
    assertThat(note).contains("for the farm");
    Set<UUID> allowed = h.storage.read(uow -> uow.orders().allowedSuppliers(id));
    assertThat(allowed).containsExactly(ALLOWED);
  }

  @Test
  void anOrderWithoutExtrasStoresNothingExtra() {
    Harness h = harness();
    long id = create(h, OrderExtras.EMPTY);

    java.util.Optional<String> note = h.storage.read(uow -> uow.orders().note(id));
    assertThat(note).isEmpty();
    Set<UUID> allowed = h.storage.read(uow -> uow.orders().allowedSuppliers(id));
    assertThat(allowed).isEmpty();
  }

  @Test
  void aSupplierWhoIsNotListedIsRejectedAndNothingIsReserved() {
    Harness h = harness();
    long id = create(h, new OrderExtras(null, Set.of(ALLOWED)));

    var result = h.delivery.prepare(id, OTHER, 1, "x");

    assertThat(result.status()).isEqualTo(PrepareStatus.NOT_ALLOWED);
    assertThat(h.storage.read(uow -> uow.orders().find(id).orElseThrow()).quantityFilled())
        .isZero();
    assertThat(h.storage.snapshot().journal()).noneMatch(e -> e.type() != TxType.ESCROW_CREATE);
  }

  @Test
  void aListedSupplierCanDeliver() {
    Harness h = harness();
    long id = create(h, new OrderExtras(null, Set.of(ALLOWED)));

    assertThat(h.delivery.prepare(id, ALLOWED, 1, "x").status()).isEqualTo(PrepareStatus.PREPARED);
  }

  @Test
  void withoutAListEveryoneMayDeliver() {
    Harness h = harness();
    long id = create(h, OrderExtras.EMPTY);

    assertThat(h.delivery.prepare(id, OTHER, 1, "x").status()).isEqualTo(PrepareStatus.PREPARED);
  }
}
