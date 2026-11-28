package dev.orderhub.flow;

import static org.assertj.core.api.Assertions.assertThat;

import dev.orderhub.gui.ConfirmMenu;
import java.util.UUID;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Erstellmenue: Eingaben im Chat, Umschalter, Erstellen fuehrt in die uebliche Bestaetigung. */
class CreateMenuTest extends FlowTestBase {

  private MarshallingScheduler marshalling;

  private UUID player;
  private CreateMenu menu;

  @BeforeEach
  void setUp() {
    player = supplier.getUniqueId();
    h.economy.setBalance(player, 1_000_000);
    supplier.getInventory().setItemInMainHand(new ItemStack(Material.DIAMOND, 1));
    marshalling = new MarshallingScheduler(scheduler);
    ChatInput chat = new ChatInput(marshalling, () -> "cancel", nanos::incrementAndGet);
    server.getPluginManager().registerEvents(chat, plugin);
    menu = new CreateMenu(services, chat, new CreateFlow(services, chat));
  }

  private String messages() {
    StringBuilder out = new StringBuilder();
    net.kyori.adventure.text.Component c;
    while ((c = supplier.nextComponentMessage()) != null) {
      out.append(PlainTextComponentSerializer.plainText().serialize(c)).append('\n');
    }
    return out.toString();
  }

  /** Chat laeuft ueber den Async-Thread, die Antwort wird im "Tick" des Tests ausgefuehrt. */
  private void type(String text) {
    supplier.chat(text);
    marshalling.runNext();
  }

  private boolean menuOpen() {
    var inv = supplier.getOpenInventory().getTopInventory();
    return inv != null && inv.getSize() == 36;
  }

  private String lore(int slot) {
    ItemStack item = top().getItem(slot);
    StringBuilder out = new StringBuilder();
    java.util.List<net.kyori.adventure.text.Component> lines = item == null ? null : item.lore();
    if (lines != null) {
      for (var line : lines) {
        out.append(PlainTextComponentSerializer.plainText().serialize(line));
      }
    }
    return out.toString();
  }

  @Test
  void withoutAnItemInHandNothingOpens() {
    supplier.getInventory().setItemInMainHand(new ItemStack(Material.AIR));

    menu.open(supplier);

    assertThat(messages()).contains("Hold the item");
    assertThat(menuOpen()).isFalse();
  }

  @Test
  void theMenuShowsTheItemAndUnsetValues() {
    menu.open(supplier);

    assertThat(top().getSize()).isEqualTo(36);
    assertThat(top().getItem(CreateMenu.ITEM).getType()).isEqualTo(Material.DIAMOND);
    assertThat(lore(CreateMenu.QUANTITY)).contains("not set");
    assertThat(lore(CreateMenu.PRICE)).contains("not set");
    assertThat(lore(CreateMenu.DURABILITY)).contains("100 %");
  }

  @Test
  void createWithoutQuantityAndPriceOnlyReportsWhatIsMissing() {
    menu.open(supplier);

    click(CreateMenu.CREATE);

    assertThat(messages()).contains("Set quantity and price");
    assertThat(h.storage.snapshot().orders()).isEmpty();
    assertThat(h.economy.mutationCount()).isZero();
  }

  @Test
  void theTogglesChangeTheirDisplayAndTheDurabilityCyclesThroughTheSteps() {
    menu.open(supplier);

    click(CreateMenu.DURABILITY);
    assertThat(lore(CreateMenu.DURABILITY)).contains("75 %");
    click(CreateMenu.ENCHANTS);
    assertThat(lore(CreateMenu.ENCHANTS)).contains("on");
    click(CreateMenu.AUTOCLAIM);
    assertThat(lore(CreateMenu.AUTOCLAIM)).contains("on");
    click(CreateMenu.AUTOCLAIM);
    assertThat(lore(CreateMenu.AUTOCLAIM)).contains("off");
  }

  @Test
  void durabilityCyclesBackToTheStart() {
    int v = 100;
    for (int i = 0; i < 5; i++) {
      v = CreateMenu.nextDurability(v);
    }
    assertThat(v).isEqualTo(100);
    assertThat(CreateMenu.nextDurability(42)).isEqualTo(100);
  }

  @Test
  void quantityAndPriceTypedInChatAreKeptAndCreateLeadsToTheConfirmation() {
    menu.open(supplier);
    click(CreateMenu.QUANTITY);
    type("5");
    assertThat(lore(CreateMenu.QUANTITY)).contains("5");
    click(CreateMenu.PRICE);
    type("100");
    assertThat(lore(CreateMenu.PRICE)).contains("100");

    click(CreateMenu.DURABILITY);
    click(CreateMenu.AUTOCLAIM);
    click(CreateMenu.CREATE);
    click(ConfirmMenu.CONFIRM_SLOT);

    assertThat(h.storage.snapshot().orders()).hasSize(1);
    long id = h.storage.snapshot().orders().get(0).id();
    dev.orderhub.domain.OrderOptions stored = h.storage.read(uow -> uow.orders().options(id));
    assertThat(stored).isEqualTo(new dev.orderhub.domain.OrderOptions(75, false, true));
  }

  @Test
  void aNoteFromTheMenuIsStoredWithTheOrder() {
    menu.open(supplier);
    click(CreateMenu.QUANTITY);
    type("2");
    click(CreateMenu.PRICE);
    type("50");
    click(CreateMenu.NOTE);
    type("for the farm");
    click(CreateMenu.CREATE);
    click(ConfirmMenu.CONFIRM_SLOT);

    long id = h.storage.snapshot().orders().get(0).id();
    java.util.Optional<String> note = h.storage.read(uow -> uow.orders().note(id));
    assertThat(note).contains("for the farm");
  }

  @Test
  void cancellingTheConfirmationChargesNothing() {
    menu.open(supplier);
    click(CreateMenu.QUANTITY);
    type("5");
    click(CreateMenu.PRICE);
    type("100");
    click(CreateMenu.CREATE);
    click(ConfirmMenu.CANCEL_SLOT);

    assertThat(h.storage.snapshot().orders()).isEmpty();
    assertThat(h.economy.mutationCount()).isZero();
  }

  @Test
  void anInvalidQuantityIsReportedByTheCommonFlowAndNothingIsCharged() {
    menu.open(supplier);
    click(CreateMenu.QUANTITY);
    type("abc");
    click(CreateMenu.PRICE);
    type("100");
    click(CreateMenu.CREATE);

    assertThat(messages()).contains("not a valid number");
    assertThat(h.storage.snapshot().orders()).isEmpty();
  }
}
