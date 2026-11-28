package dev.orderhub.flow;

import static org.assertj.core.api.Assertions.assertThat;

import dev.orderhub.domain.SellOffer;
import dev.orderhub.gui.ConfirmMenu;
import dev.orderhub.gui.DeliveryMenu;
import dev.orderhub.testsupport.Harness;
import dev.orderhub.tx.TxState;
import dev.orderhub.tx.TxType;
import java.util.List;
import java.util.UUID;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Verkaufsangebote aus Sicht der Spieler: einstellen, Markt, kaufen, stornieren. */
class OfferFlowTest extends FlowTestBase {

  private static final List<Integer> SLOTS = List.of(10, 11, 12, 13);

  private OfferFlow flow;
  private UUID seller;

  @BeforeEach
  void setUp() {
    seller = supplier.getUniqueId();
    flow = new OfferFlow(services, h.offers, new DeliveryFlow(services, SLOTS), SLOTS);
    supplier.getInventory().setItemInMainHand(new ItemStack(Material.DIAMOND, 10));
  }

  private String messages(org.mockbukkit.mockbukkit.entity.PlayerMock p) {
    StringBuilder out = new StringBuilder();
    net.kyori.adventure.text.Component c;
    while ((c = p.nextComponentMessage()) != null) {
      out.append(PlainTextComponentSerializer.plainText().serialize(c)).append('\n');
    }
    return out.toString();
  }

  private String messages() {
    return messages(supplier);
  }

  private List<SellOffer> offers() {
    return h.storage.read(uow -> uow.offers().search(null, 0, 100));
  }

  private int diamondsInInventory() {
    int sum = 0;
    for (ItemStack i : java.util.Objects.requireNonNull(supplier.getInventory().getContents())) {
      if (i != null && i.getType() == Material.DIAMOND) {
        sum += i.getAmount();
      }
    }
    return sum;
  }

  private long createOffer(int qty, String price) {
    flow.create(supplier, String.valueOf(qty), price);
    click(DeliveryMenu.CONFIRM_SLOT);
    return offers().get(0).id();
  }

  @Test
  void theMenuTakesTheItemsAndConfirmingCreatesTheOffer() {
    flow.create(supplier, "6", "10");

    assertThat(top().getSize()).isEqualTo(54);
    assertThat(diamondsInInventory()).isEqualTo(4); // 6 liegen im Menue
    click(DeliveryMenu.CONFIRM_SLOT);

    assertThat(offers())
        .singleElement()
        .satisfies(o -> {
          assertThat(o.quantityLeft()).isEqualTo(6);
          assertThat(o.unitPrice()).isEqualTo(1_000);
          assertThat(o.seller()).isEqualTo(seller);
        });
    assertThat(messages()).contains("created");
    assertThat(diamondsInInventory()).isEqualTo(4);
  }

  @Test
  void closingTheMenuWithoutConfirmingReturnsEverything() {
    flow.create(supplier, "6", "10");

    supplier.closeInventory();

    assertThat(offers()).isEmpty();
    assertThat(diamondsInInventory()).isEqualTo(10);
    assertThat(h.storage.snapshot().journal()).isEmpty();
  }

  @Test
  void invalidInputOpensNothing() {
    flow.create(supplier, "abc", "10");
    flow.create(supplier, "5", "abc");
    flow.create(supplier, "0", "10");
    flow.create(supplier, "5", "0");
    supplier.getInventory().setItemInMainHand(new ItemStack(Material.AIR));
    flow.create(supplier, "5", "10");

    assertThat(offers()).isEmpty();
    assertThat(menus.openCount()).isZero();
  }

  @Test
  void theOfferLimitReturnsTheItemsInsteadOfLosingThem() {
    for (int i = 0; i < 5; i++) {
      flow.create(supplier, "1", "10");
      click(DeliveryMenu.CONFIRM_SLOT);
    }
    messages();
    flow.create(supplier, "1", "10");
    click(DeliveryMenu.CONFIRM_SLOT);

    assertThat(offers()).hasSize(5);
    assertThat(messages()).contains("maximum of 5");
    assertThat(diamondsInInventory()).isEqualTo(5); // 5 im Angebot, der sechste Versuch zurueck
  }

  @Test
  void anotherPlayerBuysAfterOneConfirmation() {
    h.economy.setBalance(seller, 0);
    long id = createOffer(4, "10");
    var buyer = server.addPlayer();
    h.economy.setBalance(buyer.getUniqueId(), 1_000_000);

    flow.buy(buyer, id, 3);
    viewClick(buyer, ConfirmMenu.CONFIRM_SLOT);

    assertThat(h.economy.balance(buyer.getUniqueId())).isEqualTo(1_000_000 - 3_000);
    assertThat(offers()).singleElement().extracting(SellOffer::quantityLeft).isEqualTo(1);
    assertThat(messages(buyer)).contains("You bought 3x");
    h.drainPayouts();
    assertThat(h.economy.balance(seller)).isEqualTo(3_000);
    assertThat(
            h.storage.snapshot().claims().stream()
                .filter(c -> c.owner().equals(buyer.getUniqueId()))
                .mapToInt(c -> c.quantity())
                .sum())
        .isEqualTo(3);
  }

  private void viewClick(org.mockbukkit.mockbukkit.entity.PlayerMock p, int slot) {
    click(p.getOpenInventory(), slot);
  }

  @Test
  void cancellingTheConfirmationBuysNothing() {
    long id = createOffer(2, "10");
    var buyer = server.addPlayer();
    h.economy.setBalance(buyer.getUniqueId(), 1_000_000);

    flow.buy(buyer, id, 2);
    viewClick(buyer, ConfirmMenu.CANCEL_SLOT);

    assertThat(h.economy.mutationCount()).isZero();
    assertThat(offers()).singleElement().extracting(SellOffer::quantityLeft).isEqualTo(2);
  }

  @Test
  void buyingOwnOffersAndUnknownIdsIsRefused() {
    long id = createOffer(2, "10");
    messages();

    flow.buy(supplier, id, 1);
    assertThat(messages()).contains("cannot buy your own");
    flow.buy(supplier, 999, 1);
    assertThat(messages()).contains("no open offer #999");
  }

  @Test
  void aBuyerWithoutMoneyGetsAMessageAndNothingMoves() {
    long id = createOffer(2, "10");
    var buyer = server.addPlayer();
    h.economy.setBalance(buyer.getUniqueId(), 5);

    flow.buy(buyer, id, 2);
    viewClick(buyer, ConfirmMenu.CONFIRM_SLOT);

    assertThat(messages(buyer)).contains("not have enough money");
    assertThat(h.economy.balance(buyer.getUniqueId())).isEqualTo(5);
    assertThat(offers()).singleElement().extracting(SellOffer::quantityLeft).isEqualTo(2);
  }

  @Test
  void theMarketListsOffersAndAClickAsksBeforeBuying() {
    createOffer(2, "10");
    var buyer = server.addPlayer();
    h.economy.setBalance(buyer.getUniqueId(), 1_000_000);

    flow.market(buyer, null);
    viewClick(buyer, 0);

    assertThat(buyer.getOpenInventory().getTopInventory().getSize()).isEqualTo(27); // Bestaetigung
    assertThat(h.economy.mutationCount()).isZero();
  }

  @Test
  void anEmptyMarketSaysSo() {
    var buyer = server.addPlayer();

    flow.market(buyer, null);

    assertThat(messages(buyer)).contains("no sell offers");
  }

  @Test
  void theSellerCancelsAndGetsTheItemsBack() {
    long id = createOffer(5, "10");
    messages();

    flow.cancel(supplier, id);
    click(ConfirmMenu.CONFIRM_SLOT);

    assertThat(offers()).isEmpty();
    assertThat(messages()).contains("cancelled");
    assertThat(diamondsInInventory()).isEqualTo(10);
  }

  @Test
  void aStrangerCannotCancel() {
    long id = createOffer(5, "10");
    var other = server.addPlayer();

    flow.cancel(other, id);

    assertThat(messages(other)).contains("not your offer");
    assertThat(offers()).hasSize(1);
  }

  @Test
  void aCrashAfterThePrepareStepReturnsTheItems() {
    flow.create(supplier, "6", "10");
    // Die Items liegen im Menue, das Journal ist PREPARED: so sieht ein Abbruch kurz davor aus.
    var p =
        h.offers.prepareCreate(
            new dev.orderhub.tx.OfferEngine.CreateRequest(
                seller, Harness.item("minecraft:diamond"), 1, 100, "x", 1, "ores"));
    assertThat(p.ok()).isTrue();
    h.restart();

    h.recovery.runAtStartup();

    assertThat(
            h.storage.snapshot().journal().stream()
                .filter(j -> j.type() == TxType.OFFER_CREATE)
                .allMatch(j -> j.state() == TxState.FAILED))
        .isTrue();
  }
}
