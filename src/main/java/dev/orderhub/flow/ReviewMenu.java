package dev.orderhub.flow;

import dev.orderhub.bootstrap.Messages;
import dev.orderhub.gui.Button;
import dev.orderhub.gui.ConfirmMenu;
import dev.orderhub.gui.ControlledMenu;
import dev.orderhub.gui.PagedMenu;
import dev.orderhub.money.Money;
import dev.orderhub.service.AdminService;
import dev.orderhub.tx.JournalEntry;
import java.util.ArrayList;
import java.util.List;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/**
 * Menue fuer Eintraege in der manuellen Pruefung. Ein Klick zeigt den Eintrag und die drei
 * Ausgaenge (gezahlt, erstatten, verwerfen). Jeder Ausgang braucht eine Begruendung aus dem Chat
 * und eine Bestaetigung, erst dann ruft das Menue denselben {@link AdminService#resolveReview} auf
 * wie der Befehl. Das Recht {@code orderhub.admin.recovery} wird bei jedem Schritt geprueft.
 */
public final class ReviewMenu {

  static final int PREVIOUS = 45;
  static final int NEXT = 53;
  static final int PAID = 11;
  static final int REFUND = 13;
  static final int DISCARD = 15;
  static final int BACK = 22;
  private static final int PAGE_SIZE = 45;
  private static final int LIST_LIMIT = 200;

  private final Services s;
  private final ChatInput chat;
  private final AdminService admin;

  public ReviewMenu(Services services, ChatInput chat, AdminService admin) {
    this.s = services;
    this.chat = chat;
    this.admin = admin;
  }

  private ItemStack named(Material material, Component name, List<Component> lore) {
    ItemStack stack = new ItemStack(material);
    stack.editMeta(meta -> {
      meta.displayName(name);
      meta.lore(lore);
    });
    return stack;
  }

  /** Oeffnet die Liste. */
  public void open(Player player) {
    if (!player.hasPermission("orderhub.admin.transactions")) {
      player.sendMessage(s.messages(player).prefixed("general.no-permission"));
      return;
    }
    Async.supply(
        s.scheduler(),
        s.logger(),
        player,
        () -> admin.manualReview(LIST_LIMIT),
        entries -> showList(player, entries),
        orphan -> {},
        () -> player.sendMessage(s.messages(player).prefixed("general.database-error")));
  }

  private static String shortId(JournalEntry e) {
    return e.id().toString().substring(0, 8);
  }

  private void showList(Player player, List<JournalEntry> entries) {
    if (entries.isEmpty()) {
      player.sendMessage(s.messages(player).prefixed("review-menu.empty"));
      return;
    }
    List<Integer> slots = new ArrayList<>();
    for (int i = 0; i < PAGE_SIZE; i++) {
      slots.add(i);
    }
    PagedMenu<JournalEntry> menu =
        new PagedMenu<>(
            s.messages(player).get("review-menu.title", Messages.number("count", entries.size())),
            6,
            slots,
            PREVIOUS,
            NEXT,
            named(Material.ARROW, s.messages(player).get("menu.previous"), List.of()),
            named(Material.ARROW, s.messages(player).get("menu.next"), List.of()),
            e -> Button.of(entryIcon(e), ctx -> actions(ctx.player(), e)));
    menu.setItems(entries);
    s.menus().open(player, menu);
  }

  private ItemStack entryIcon(JournalEntry e) {
    String detail = e.detail() == null ? "-" : e.detail();
    if (detail.length() > 80) {
      detail = detail.substring(0, 80);
    }
    return named(
        Material.PAPER,
        s.messages()
            .get(
                "review-menu.entry",
                Messages.text("type", e.type().name()),
                Messages.text("amount", Money.format(e.amount()))),
        List.of(
            s.messages().get("review-menu.line-id", Messages.text("id", shortId(e))),
            s.messages()
                .get("review-menu.line-player", Messages.text("player", e.playerId().toString())),
            s.messages().get("review-menu.line-detail", Messages.text("detail", detail)),
            s.messages().get("review-menu.click")));
  }

  private void actions(Player player, JournalEntry e) {
    if (!player.hasPermission("orderhub.admin.recovery")) {
      player.sendMessage(s.messages(player).prefixed("general.no-permission"));
      return;
    }
    ControlledMenu menu =
        new ControlledMenu(s.messages(player).get("review-menu.actions-title"), 3);
    menu.put(
        PAID,
        Button.of(
            named(
                Material.LIME_DYE,
                s.messages(player).get("review-menu.paid"),
                List.of(s.messages(player).get("review-menu.paid-hint"))),
            ctx -> reason(ctx.player(), e, AdminService.Resolution.PAID)));
    menu.put(
        REFUND,
        Button.of(
            named(
                Material.GOLD_INGOT,
                s.messages(player).get("review-menu.refund"),
                List.of(s.messages(player).get("review-menu.refund-hint"))),
            ctx -> reason(ctx.player(), e, AdminService.Resolution.REFUND)));
    menu.put(
        DISCARD,
        Button.of(
            named(
                Material.RED_DYE,
                s.messages(player).get("review-menu.discard"),
                List.of(s.messages(player).get("review-menu.discard-hint"))),
            ctx -> reason(ctx.player(), e, AdminService.Resolution.DISCARD)));
    menu.put(
        BACK,
        Button.of(
            named(Material.BARRIER, s.messages(player).get("review-menu.back"), List.of()),
            ctx -> {
              ctx.player().closeInventory();
              open(ctx.player());
            }));
    s.menus().open(player, menu);
  }

  private void reason(Player player, JournalEntry e, AdminService.Resolution how) {
    player.closeInventory();
    player.sendMessage(
        s.messages(player)
            .prefixed(
                "review-menu.prompt-reason",
                Messages.text("cancel", s.settings().get().cancelWord())));
    chat.await(
        player,
        s.settings().get().inputTimeoutSeconds(),
        text -> confirm(player, e, how, text),
        () -> player.sendMessage(s.messages(player).prefixed("review-menu.cancelled")));
  }

  private void confirm(Player player, JournalEntry e, AdminService.Resolution how, String reason) {
    if (!player.hasPermission("orderhub.admin.recovery")) {
      player.sendMessage(s.messages(player).prefixed("general.no-permission"));
      return;
    }
    Component title =
        s.messages(player)
            .get(
                "review-menu.confirm-title",
                Messages.text("how", how.name()),
                Messages.text("id", shortId(e)));
    ConfirmMenu menu =
        new ConfirmMenu(
            title,
            named(
                Material.LIME_STAINED_GLASS_PANE,
                s.messages(player).get("menu.confirm"),
                List.of()),
            named(
                Material.RED_STAINED_GLASS_PANE, s.messages(player).get("menu.cancel"), List.of()),
            p -> resolve(p, e, how, reason),
            id -> {});
    s.menus().open(player, menu);
  }

  private void resolve(Player player, JournalEntry e, AdminService.Resolution how, String reason) {
    if (!player.hasPermission("orderhub.admin.recovery")) {
      player.sendMessage(s.messages(player).prefixed("general.no-permission"));
      return;
    }
    String actor = player.getName();
    Async.supply(
        s.scheduler(),
        s.logger(),
        player,
        () -> admin.resolveReview(e.id(), how, actor, reason),
        r ->
            player.sendMessage(
                s.messages(player)
                    .prefixed(
                        "admin.review-result",
                        Messages.text("tx", e.id().toString()),
                        Messages.text("how", how.name()),
                        Messages.text("status", r.status().name()),
                        Messages.text(
                            "refund", r.refundTx() == null ? "-" : r.refundTx().toString()))),
        orphan -> {},
        () -> player.sendMessage(s.messages(player).prefixed("general.database-error")));
  }
}
