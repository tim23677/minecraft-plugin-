package dev.orderhub.flow;

import dev.orderhub.bootstrap.Messages;
import dev.orderhub.domain.NoteText;
import dev.orderhub.domain.OrderExtras;
import dev.orderhub.domain.OrderOptions;
import dev.orderhub.gui.Button;
import dev.orderhub.gui.ControlledMenu;
import java.util.List;
import java.util.Set;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/**
 * Menue zum Anlegen eines Auftrags mit allen Angaben: Menge, Preis, Toleranz, Optionen und Notiz.
 * Der Knopf "Erstellen" fuehrt in dieselbe Bestaetigung wie {@code /order create}, es gibt also nur
 * einen Weg zum Geld. Eingaben von Menge, Preis und Notiz laufen ueber den Chat.
 */
public final class CreateMenu {

  static final int ITEM = 4;
  static final int QUANTITY = 10;
  static final int PRICE = 12;
  static final int DURABILITY = 14;
  static final int ENCHANTS = 16;
  static final int AUTOCLAIM = 20;
  static final int NOTE = 22;
  static final int CREATE = 31;
  static final int CLOSE = 27;

  private static final int[] DURABILITY_STEPS = {100, 75, 50, 25, 0};

  /** Eingaben, die zwischen dem Schliessen fuer eine Chateingabe und dem Wiederoeffnen bleiben. */
  private static final class Draft {
    String quantity;
    String price;
    int durability = 100;
    boolean enchants;
    boolean autoClaim;
    String note;
  }

  private final Services s;
  private final ChatInput chat;
  private final CreateFlow create;

  public CreateMenu(Services services, ChatInput chat, CreateFlow create) {
    this.s = services;
    this.chat = chat;
    this.create = create;
  }

  /** Oeffnet das Menue fuer das Item in der Hand. */
  public void open(Player player) {
    if (player.getInventory().getItemInMainHand().isEmpty()) {
      player.sendMessage(s.messages(player).prefixed("create-menu.no-item"));
      return;
    }
    show(player, new Draft());
  }

  private ItemStack icon(Material material, Component name, List<Component> lore) {
    ItemStack stack = new ItemStack(material);
    stack.editMeta(meta -> {
      meta.displayName(name);
      meta.lore(lore);
    });
    return stack;
  }

  private Component value(String text) {
    return s.messages().get("create-menu.value", Messages.text("value", text));
  }

  private String shown(String text) {
    return text == null ? s.messages().raw("create-menu.unset") : text;
  }

  private String onOff(boolean on) {
    return s.messages().raw(on ? "create-menu.state-on" : "create-menu.state-off");
  }

  private void show(Player player, Draft d) {
    ControlledMenu menu = new ControlledMenu(s.messages(player).get("create-menu.title"), 4);
    ItemStack hand = player.getInventory().getItemInMainHand().clone();
    hand.setAmount(1);
    menu.put(ITEM, Button.decoration(hand));
    menu.put(
        QUANTITY,
        Button.of(
            () ->
                icon(
                    Material.CHEST,
                    s.messages(player).get("create-menu.quantity"),
                    List.of(
                        value(shown(d.quantity)),
                        s.messages(player).get("create-menu.click-edit"))),
            ctx -> ask(ctx.player(), d, "create-menu.prompt-quantity", text -> d.quantity = text)));
    menu.put(
        PRICE,
        Button.of(
            () ->
                icon(
                    Material.GOLD_INGOT,
                    s.messages(player).get("create-menu.price"),
                    List.of(
                        value(shown(d.price)), s.messages(player).get("create-menu.click-edit"))),
            ctx -> ask(ctx.player(), d, "create-menu.prompt-price", text -> d.price = text)));
    menu.put(
        DURABILITY,
        Button.of(
            () ->
                icon(
                    Material.ANVIL,
                    s.messages(player).get("create-menu.durability"),
                    List.of(
                        value(d.durability + " %"),
                        s.messages(player).get("create-menu.click-cycle"))),
            ctx -> {
              d.durability = nextDurability(d.durability);
              menu.refresh();
            }));
    menu.put(
        ENCHANTS,
        Button.of(
            () ->
                icon(
                    Material.ENCHANTED_BOOK,
                    s.messages(player).get("create-menu.enchants"),
                    List.of(
                        value(onOff(d.enchants)),
                        s.messages(player).get("create-menu.click-toggle"))),
            ctx -> {
              d.enchants = !d.enchants;
              menu.refresh();
            }));
    menu.put(
        AUTOCLAIM,
        Button.of(
            () ->
                icon(
                    Material.HOPPER,
                    s.messages(player).get("create-menu.autoclaim"),
                    List.of(
                        value(onOff(d.autoClaim)),
                        s.messages(player).get("create-menu.click-toggle"))),
            ctx -> {
              d.autoClaim = !d.autoClaim;
              menu.refresh();
            }));
    menu.put(
        NOTE,
        Button.of(
            () ->
                icon(
                    Material.OAK_SIGN,
                    s.messages(player).get("create-menu.note"),
                    List.of(
                        value(shown(d.note)), s.messages(player).get("create-menu.click-edit"))),
            ctx -> ask(ctx.player(), d, "create-menu.prompt-note", text -> d.note = text)));
    menu.put(
        CREATE,
        Button.of(
            icon(
                Material.EMERALD,
                s.messages(player).get("create-menu.create"),
                List.of(s.messages(player).get("create-menu.create-hint"))),
            ctx -> submit(ctx.player(), d)));
    menu.put(
        CLOSE,
        Button.of(
            icon(Material.BARRIER, s.messages(player).get("create-menu.close"), List.of()),
            ctx -> ctx.player().closeInventory()));
    s.menus().open(player, menu);
  }

  static int nextDurability(int current) {
    for (int i = 0; i < DURABILITY_STEPS.length; i++) {
      if (DURABILITY_STEPS[i] == current) {
        return DURABILITY_STEPS[(i + 1) % DURABILITY_STEPS.length];
      }
    }
    return 100;
  }

  private void ask(
      Player player, Draft d, String promptKey, java.util.function.Consumer<String> store) {
    player.closeInventory();
    int timeout = s.settings().get().inputTimeoutSeconds();
    player.sendMessage(
        s.messages(player)
            .prefixed(promptKey, Messages.text("cancel", s.settings().get().cancelWord())));
    chat.await(
        player,
        timeout,
        text -> {
          store.accept(text);
          show(player, d);
        },
        () -> show(player, d));
  }

  private void submit(Player player, Draft d) {
    if (d.quantity == null || d.price == null) {
      player.sendMessage(s.messages(player).prefixed("create-menu.incomplete"));
      return;
    }
    OrderOptions options;
    try {
      options = new OrderOptions(d.durability, d.enchants, d.autoClaim);
    } catch (IllegalArgumentException e) {
      player.sendMessage(s.messages(player).prefixed("create-menu.incomplete"));
      return;
    }
    String note = d.note == null ? null : NoteText.clean(d.note);
    OrderExtras extras = note == null ? OrderExtras.EMPTY : new OrderExtras(note, Set.of());
    player.closeInventory();
    create.start(player, d.quantity, d.price, options, extras);
  }
}
