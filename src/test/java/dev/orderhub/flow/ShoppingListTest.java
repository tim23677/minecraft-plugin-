package dev.orderhub.flow;

import static org.assertj.core.api.Assertions.assertThat;

import dev.orderhub.gui.ConfirmMenu;
import java.util.UUID;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Einkaufsliste: sammeln, anzeigen, eine Bestaetigung, Auftraege einzeln angelegt. */
class ShoppingListTest extends FlowTestBase {

  private UUID player;
  private ShoppingList list;

  @BeforeEach
  void setUp() {
    player = supplier.getUniqueId();
    h.economy.setBalance(player, 1_000_000);
    supplier.getInventory().setItemInMainHand(new ItemStack(Material.DIAMOND, 1));
    ChatInput chat = new ChatInput(scheduler, () -> "cancel", nanos::incrementAndGet);
    list = new ShoppingList(services, new CreateFlow(services, chat));
  }

  private String messages() {
    StringBuilder out = new StringBuilder();
    net.kyori.adventure.text.Component c;
    while ((c = supplier.nextComponentMessage()) != null) {
      out.append(PlainTextComponentSerializer.plainText().serialize(c)).append('\n');
    }
    return out.toString();
  }

  private void add(String qty, String price, String... options) {
    String[] args = new String[4 + options.length];
    args[0] = "list";
    args[1] = "add";
    args[2] = qty;
    args[3] = price;
    System.arraycopy(options, 0, args, 4, options.length);
    list.handle(supplier, args);
  }

  private void holding(Material material) {
    supplier.getInventory().setItemInMainHand(new ItemStack(material, 1));
  }

  @Test
  void anEmptyListSaysSoAndSubmitDoesNothing() {
    list.handle(supplier, new String[] {"list"});
    assertThat(messages()).contains("empty");
    list.handle(supplier, new String[] {"list", "submit"});
    assertThat(messages()).contains("empty");
    assertThat(h.storage.snapshot().orders()).isEmpty();
  }

  @Test
  void entriesAreCollectedAndShownWithTheTotal() {
    add("5", "10");
    holding(Material.IRON_INGOT);
    add("3", "2");
    messages();

    list.handle(supplier, new String[] {"list", "show"});

    String text = messages();
    assertThat(text).contains("2 entries").contains("1) 5x").contains("2) 3x");
    assertThat(text).contains("All together 56.00");
  }

  @Test
  void invalidInputAddsNothing() {
    add("abc", "10");
    add("5", "abc");
    add("0", "10");
    add("5", "10", "foo");
    add("5", "10", "note=hi");
    messages();

    assertThat(list.size(player)).isZero();
  }

  @Test
  void anItemThatCannotBeOrderedIsNotAdded() {
    supplier.getInventory().setItemInMainHand(new ItemStack(Material.AIR));
    add("5", "10");
    assertThat(list.size(player)).isZero();
  }

  @Test
  void theListHoldsAtMostTenEntries() {
    for (int i = 0; i < ShoppingList.MAX_ENTRIES; i++) {
      add("1", "10");
    }
    messages();
    add("1", "10");
    assertThat(messages()).contains("full");
    assertThat(list.size(player)).isEqualTo(ShoppingList.MAX_ENTRIES);
  }

  @Test
  void removeAndClearChangeTheList() {
    add("1", "10");
    add("2", "10");
    messages();
    list.handle(supplier, new String[] {"list", "remove", "1"});
    assertThat(list.size(player)).isEqualTo(1);
    list.handle(supplier, new String[] {"list", "remove", "9"});
    assertThat(messages()).contains("is not an entry");
    list.handle(supplier, new String[] {"list", "clear"});
    assertThat(list.size(player)).isZero();
  }

  @Test
  void oneConfirmationCreatesAllOrdersAndClearsTheList() {
    add("5", "10");
    holding(Material.IRON_INGOT);
    add("3", "20");
    messages();

    list.handle(supplier, new String[] {"list", "submit"});
    click(ConfirmMenu.CONFIRM_SLOT);

    assertThat(h.storage.snapshot().orders()).hasSize(2);
    assertThat(list.size(player)).isZero();
    assertThat(messages()).contains("All 2 orders were created");
    assertThat(h.economy.balance(player)).isEqualTo(1_000_000 - 5_000 - 6_000 - fees());
  }

  private long fees() {
    return h.storage.snapshot().ledger().stream()
        .filter(e -> e.kind() == dev.orderhub.storage.LedgerRepository.Kind.CREATE_FEE)
        .mapToLong(e -> e.amount())
        .sum();
  }

  @Test
  void cancellingTheConfirmationChargesNothingAndKeepsTheList() {
    add("5", "10");
    messages();

    list.handle(supplier, new String[] {"list", "submit"});
    click(ConfirmMenu.CANCEL_SLOT);

    assertThat(h.storage.snapshot().orders()).isEmpty();
    assertThat(h.economy.mutationCount()).isZero();
    assertThat(list.size(player)).isEqualTo(1);
  }

  @Test
  void whenTheMoneyRunsOutTheRestIsNotChargedAndStaysOnTheList() {
    h.economy.setBalance(player, 6_000); // reicht fuer den ersten, nicht fuer den zweiten
    add("5", "10");
    holding(Material.IRON_INGOT);
    add("30", "10");
    messages();

    list.handle(supplier, new String[] {"list", "submit"});
    click(ConfirmMenu.CONFIRM_SLOT);

    assertThat(h.storage.snapshot().orders()).hasSize(1);
    assertThat(list.size(player)).isEqualTo(1);
    assertThat(messages()).contains("Created 1 of 2").contains("INSUFFICIENT_FUNDS");
    assertThat(h.economy.balance(player)).isGreaterThanOrEqualTo(0);
  }

  @Test
  void aFinishedListChargesNothingTwiceWhenSubmittedAgain() {
    add("5", "10");
    list.handle(supplier, new String[] {"list", "submit"});
    click(ConfirmMenu.CONFIRM_SLOT);
    long after = h.economy.balance(player);
    messages();

    list.handle(supplier, new String[] {"list", "submit"});

    assertThat(messages()).contains("empty");
    assertThat(h.economy.balance(player)).isEqualTo(after);
    assertThat(h.storage.snapshot().orders()).hasSize(1);
  }

  @Test
  void aSecondSubmitInsideTheCooldownCreatesNothing() {
    add("1", "10");
    list.handle(supplier, new String[] {"list", "submit"});
    click(ConfirmMenu.CONFIRM_SLOT);
    assertThat(h.storage.snapshot().orders()).hasSize(1);
    add("1", "10");
    messages();

    list.handle(supplier, new String[] {"list", "submit"});
    click(ConfirmMenu.CONFIRM_SLOT);

    assertThat(h.storage.snapshot().orders()).hasSize(1);
    assertThat(messages()).contains("Please wait");
    assertThat(list.size(player)).isEqualTo(1);
  }
}
