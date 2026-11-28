package dev.orderhub.flow;

import static org.assertj.core.api.Assertions.assertThat;

import dev.orderhub.gui.ConfirmMenu;
import java.util.UUID;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Vorlagen: speichern, auflisten, benutzen (mit Bestaetigung), loeschen, Limit und Eingaben. */
class TemplateFlowTest extends FlowTestBase {

  private static final long START = 1_000_000;

  private UUID player;
  private TemplateFlow templates;
  private CreateFlow create;

  @BeforeEach
  void setUp() {
    player = supplier.getUniqueId();
    h.economy.setBalance(player, START);
    supplier.getInventory().setItemInMainHand(new ItemStack(Material.DIAMOND, 1));
    ChatInput chat = new ChatInput(scheduler, () -> "cancel", nanos::incrementAndGet);
    create = new CreateFlow(services, chat);
    templates = new TemplateFlow(services, create);
  }

  private String messages() {
    StringBuilder out = new StringBuilder();
    net.kyori.adventure.text.Component c;
    while ((c = supplier.nextComponentMessage()) != null) {
      out.append(PlainTextComponentSerializer.plainText().serialize(c)).append('\n');
    }
    return out.toString();
  }

  private long orders() {
    return h.storage.snapshot().orders().size();
  }

  @Test
  void savedTemplateIsListedAndUsedLikeCreate() {
    templates.handle(supplier, new String[] {"save", "ores", "5", "100"});
    assertThat(messages()).contains("ores");
    templates.handle(supplier, new String[] {"list"});
    assertThat(messages()).contains("ores").contains("5x");

    // The item in hand does not matter when a template is used.
    supplier.getInventory().setItemInMainHand(new ItemStack(Material.DIRT, 1));
    templates.handle(supplier, new String[] {"use", "ores"});
    click(ConfirmMenu.CONFIRM_SLOT);

    assertThat(orders()).isEqualTo(1);
    assertThat(h.economy.balance(player)).isEqualTo(START - 50_000);
  }

  @Test
  void usingWithoutConfirmingChargesNothing() {
    templates.handle(supplier, new String[] {"save", "ores", "5", "100"});
    templates.handle(supplier, new String[] {"use", "ores"});
    click(ConfirmMenu.CANCEL_SLOT);
    assertThat(orders()).isZero();
    assertThat(h.economy.mutationCount()).isZero();
  }

  @Test
  void unknownTemplateAndDeleteReportNotFound() {
    templates.handle(supplier, new String[] {"use", "nothing"});
    assertThat(messages()).contains("nothing");
    assertThat(orders()).isZero();

    templates.handle(supplier, new String[] {"save", "ores", "5", "100"});
    messages();
    templates.handle(supplier, new String[] {"delete", "ores"});
    assertThat(messages()).contains("Deleted");
    templates.handle(supplier, new String[] {"delete", "ores"});
    assertThat(messages()).contains("No template");
  }

  @Test
  void limitStopsTheEleventhButAllowsReplacingByName() {
    for (int i = 0; i < TemplateFlow.MAX_PER_PLAYER; i++) {
      templates.handle(supplier, new String[] {"save", "t" + i, "5", "100"});
    }
    messages();
    templates.handle(supplier, new String[] {"save", "extra", "5", "100"});
    assertThat(messages()).contains("limit");
    templates.handle(supplier, new String[] {"save", "t0", "7", "100"});
    assertThat(messages()).contains("Saved");
  }

  @Test
  void invalidInputSavesNothing() {
    templates.handle(supplier, new String[] {"save", "bad name!", "5", "100"});
    templates.handle(supplier, new String[] {"save", "x", "0", "100"});
    templates.handle(supplier, new String[] {"save", "x", "5", "abc"});
    templates.handle(supplier, new String[] {"save", "x", "5"});
    templates.handle(supplier, new String[] {});
    messages();
    templates.handle(supplier, new String[] {"list"});
    assertThat(messages()).contains("no templates");
  }

  @Test
  void templatesAreNotSharedBetweenPlayers() {
    templates.handle(supplier, new String[] {"save", "mine", "5", "100"});
    messages();
    var other = server.addPlayer();
    templates.handle(other, new String[] {"use", "mine"});
    assertThat(other.nextComponentMessage()).isNotNull();
    assertThat(orders()).isZero();
  }

  @Test
  void aTemplateKeepsItsOptionsAndAppliesThemWhenUsed() {
    templates.handle(
        supplier, new String[] {"save", "tools", "2", "50", "durability=40", "autoclaim"});
    assertThat(messages()).contains("tools");

    templates.handle(supplier, new String[] {"use", "tools"});
    click(ConfirmMenu.CONFIRM_SLOT);

    long id = h.storage.snapshot().orders().get(0).id();
    assertThat(optionsOf(id)).isEqualTo(new dev.orderhub.domain.OrderOptions(40, false, true));
  }

  @Test
  void anUnknownOptionRejectsTheSaveAndStoresNothing() {
    templates.handle(supplier, new String[] {"save", "tools", "2", "50", "fast"});

    assertThat(messages()).contains("fast");
    templates.handle(supplier, new String[] {"list"});
    assertThat(messages()).doesNotContain("tools");
  }

  private String shareCode() {
    java.util.regex.Matcher m =
        java.util.regex.Pattern.compile("Code ([A-Z2-9]{8})").matcher(messages());
    assertThat(m.find()).isTrue();
    return m.group(1);
  }

  @Test
  void aSharedTemplateCanBeImportedByAnotherPlayerWithItsCode() {
    templates.handle(supplier, new String[] {"save", "ores", "5", "100"});
    messages();
    templates.handle(supplier, new String[] {"share", "ores"});
    String code = shareCode();

    var other = server.addPlayer();
    templates.handle(other, new String[] {"import", code.toLowerCase()});
    templates.handle(other, new String[] {"list"});
    StringBuilder text = new StringBuilder();
    net.kyori.adventure.text.Component c;
    while ((c = other.nextComponentMessage()) != null) {
      text.append(PlainTextComponentSerializer.plainText().serialize(c)).append('\n');
    }
    assertThat(text.toString()).contains("Imported template ores").contains("5x");
  }

  @Test
  void anImportedNameThatIsTakenGetsASuffix() {
    templates.handle(supplier, new String[] {"save", "ores", "5", "100"});
    messages();
    templates.handle(supplier, new String[] {"share", "ores"});
    String code = shareCode();

    templates.handle(supplier, new String[] {"import", code});
    assertThat(messages()).contains("ores-2");
  }

  @Test
  void anUnknownOrMalformedCodeIsRejected() {
    templates.handle(supplier, new String[] {"import", "ABCDEFGH"});
    assertThat(messages()).contains("No shared template");
    templates.handle(supplier, new String[] {"import", "x"});
    assertThat(messages()).contains("8-character");
    templates.handle(supplier, new String[] {"import"});
    assertThat(messages()).contains("8-character");
  }

  @Test
  void aCodeExpiresAfterSevenDays() {
    templates.handle(supplier, new String[] {"save", "ores", "5", "100"});
    messages();
    templates.handle(supplier, new String[] {"share", "ores"});
    String code = shareCode();

    h.clock.advance(TemplateFlow.SHARE_VALID_MILLIS + 1);
    var other = server.addPlayer();
    templates.handle(other, new String[] {"import", code});
    net.kyori.adventure.text.Component c = other.nextComponentMessage();
    assertThat(PlainTextComponentSerializer.plainText().serialize(c)).contains("expired");
  }

  @Test
  void theEleventhActiveShareIsRefused() {
    templates.handle(supplier, new String[] {"save", "ores", "5", "100"});
    messages();
    for (int i = 0; i < TemplateFlow.MAX_SHARES_PER_PLAYER; i++) {
      templates.handle(supplier, new String[] {"share", "ores"});
    }
    messages();
    templates.handle(supplier, new String[] {"share", "ores"});
    assertThat(messages()).contains("already share");
  }

  @Test
  void sharingAnUnknownTemplateIsReported() {
    templates.handle(supplier, new String[] {"share", "nothing"});
    assertThat(messages()).contains("nothing");
  }

  @Test
  void importFailsWhenTheTemplateLimitIsReached() {
    templates.handle(supplier, new String[] {"save", "ores", "5", "100"});
    messages();
    templates.handle(supplier, new String[] {"share", "ores"});
    String code = shareCode();

    var other = server.addPlayer();
    other.getInventory().setItemInMainHand(new ItemStack(Material.DIAMOND, 1));
    for (int i = 0; i < TemplateFlow.MAX_PER_PLAYER; i++) {
      templates.handle(other, new String[] {"save", "t" + i, "5", "100"});
    }
    while (other.nextComponentMessage() != null) {
      // drain
    }
    templates.handle(other, new String[] {"import", code});
    net.kyori.adventure.text.Component reply = other.nextComponentMessage();
    assertThat(reply).isNotNull();
    assertThat(PlainTextComponentSerializer.plainText().serialize(reply))
        .containsIgnoringCase("limit");
  }

  @Test
  void notesAndSuppliersCannotBeSavedInATemplate() {
    templates.handle(supplier, new String[] {"save", "ores", "5", "100", "note=hello"});
    assertThat(messages()).contains("cannot be saved");
    templates.handle(supplier, new String[] {"list"});
    assertThat(messages()).contains("no templates");
  }

  private dev.orderhub.domain.OrderOptions optionsOf(long id) {
    dev.orderhub.domain.OrderOptions found = h.storage.read(uow -> uow.orders().options(id));
    return found;
  }

  private void rightClick(int slot) {
    server
        .getPluginManager()
        .callEvent(
            new org.bukkit.event.inventory.InventoryClickEvent(
                supplier.getOpenInventory(),
                org.bukkit.event.inventory.InventoryType.SlotType.CONTAINER,
                slot,
                org.bukkit.event.inventory.ClickType.RIGHT,
                org.bukkit.event.inventory.InventoryAction.PICKUP_HALF));
  }

  @Test
  void theMenuListsTemplatesAndALeftClickStartsTheOrderFlow() {
    templates.handle(supplier, new String[] {"save", "ores", "5", "100", "autoclaim"});
    messages();

    templates.handle(supplier, new String[] {});
    assertThat(top().getItem(0)).isNotNull();
    assertThat(top().getItem(0).getType()).isEqualTo(Material.DIAMOND);
    assertThat(top().getItem(1)).isNull();

    click(0);
    click(ConfirmMenu.CONFIRM_SLOT);

    assertThat(orders()).isEqualTo(1);
    assertThat(h.economy.balance(player)).isEqualTo(START - 50_000);
  }

  @Test
  void aRightClickInTheMenuDeletesTheTemplate() {
    templates.handle(supplier, new String[] {"save", "ores", "5", "100"});
    messages();
    templates.handle(supplier, new String[] {});

    rightClick(0);

    assertThat(messages()).contains("Deleted");
    assertThat(orders()).isZero();
    templates.handle(supplier, new String[] {"list"});
    assertThat(messages()).contains("no templates");
  }

  @Test
  void noTemplatesMeansAMessageAndNoMenu() {
    templates.handle(supplier, new String[] {});

    assertThat(messages()).contains("no templates");
    assertThat(menus.openCount()).isZero();
  }
}
