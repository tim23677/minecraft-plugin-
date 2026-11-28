package dev.orderhub.flow;

import dev.orderhub.bootstrap.Messages;
import dev.orderhub.domain.ItemSnapshot;
import dev.orderhub.domain.OrderOptions;
import dev.orderhub.gui.ConfirmMenu;
import dev.orderhub.item.ItemCodecException;
import dev.orderhub.item.ValidationResult;
import dev.orderhub.money.Money;
import dev.orderhub.service.OrderService;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.text.Component;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/**
 * Einkaufsliste: mehrere Items sammeln und mit einer Bestaetigung als einzelne Auftraege anlegen.
 * Die Liste liegt nur im Speicher (sie geht beim Neustart verloren, es ist noch kein Geld im
 * Spiel). Jeder Auftrag entsteht ueber denselben {@link OrderService#createOrder} wie sonst, mit
 * eigenem Journal-Eintrag. Scheitert einer (zum Beispiel Guthaben oder Limit), bleiben die schon
 * angelegten bestehen, die uebrigen werden nicht abgebucht und bleiben in der Liste.
 */
public final class ShoppingList implements org.bukkit.event.Listener {

  static final int MAX_ENTRIES = 10;

  private record Entry(
      ItemSnapshot snapshot, ItemStack template, int quantity, long unit, OrderOptions options) {}

  private final Services s;
  private final CreateFlow create;
  private final Map<UUID, List<Entry>> lists = new ConcurrentHashMap<>();

  public ShoppingList(Services services, CreateFlow create) {
    this.s = services;
    this.create = create;
  }

  public void forget(UUID player) {
    lists.remove(player);
  }

  @org.bukkit.event.EventHandler
  public void onQuit(org.bukkit.event.player.PlayerQuitEvent event) {
    forget(event.getPlayer().getUniqueId());
  }

  int size(UUID player) {
    List<Entry> list = lists.get(player);
    return list == null ? 0 : copyOf(list).size();
  }

  private static List<Entry> copyOf(List<Entry> list) {
    synchronized (list) {
      return List.copyOf(list);
    }
  }

  /** {@code /order list [add <menge> <preis> [optionen]|show|remove <nr>|clear|submit]}. */
  public void handle(Player player, String[] args) {
    String sub = args.length < 2 ? "show" : args[1].toLowerCase(java.util.Locale.ROOT);
    switch (sub) {
      case "add" -> add(player, args);
      case "show" -> show(player);
      case "remove" -> remove(player, args);
      case "clear" -> {
        lists.remove(player.getUniqueId());
        player.sendMessage(s.messages(player).prefixed("shopping-list.cleared"));
      }
      case "submit" -> submit(player);
      default -> player.sendMessage(s.messages(player).prefixed("shopping-list.usage"));
    }
  }

  private void add(Player player, String[] args) {
    if (args.length < 4) {
      player.sendMessage(s.messages(player).prefixed("shopping-list.usage"));
      return;
    }
    int quantity;
    long unit;
    try {
      if (!args[2].matches("[0-9]{1,7}")) {
        throw new NumberFormatException(args[2]);
      }
      quantity = Integer.parseInt(args[2]);
    } catch (NumberFormatException e) {
      player.sendMessage(
          s.messages(player).prefixed("general.invalid-number", Messages.text("input", args[2])));
      return;
    }
    try {
      unit = Money.parse(args[3]);
    } catch (NumberFormatException e) {
      player.sendMessage(
          s.messages(player).prefixed("general.invalid-amount", Messages.text("input", args[3])));
      return;
    }
    var limits = s.limits();
    if (quantity < 1 || quantity > limits.maxQuantity()) {
      player.sendMessage(
          s.messages(player)
              .prefixed(
                  "create.quantity-out-of-range", Messages.number("max", limits.maxQuantity())));
      return;
    }
    if (unit < limits.minPrice() || unit > limits.maxPrice()) {
      player.sendMessage(
          s.messages(player)
              .prefixed(
                  "create.price-out-of-range",
                  Messages.text("min", Money.format(limits.minPrice())),
                  Messages.text("max", Money.format(limits.maxPrice()))));
      return;
    }
    var flags = OptionFlags.parse(java.util.Arrays.asList(args).subList(4, args.length));
    if (!flags.ok() || flags.hasExtras()) {
      player.sendMessage(
          s.messages(player)
              .prefixed(
                  "create.options-invalid",
                  Messages.text("input", flags.ok() ? "note/suppliers" : flags.invalid())));
      return;
    }
    ItemStack hand = player.getInventory().getItemInMainHand();
    ValidationResult check = s.matcher().validateForOrder(hand);
    if (!check.valid()) {
      player.sendMessage(
          s.messages(player)
              .prefixed(
                  "create.item-rejected",
                  Messages.text(
                      "reason",
                      s.messages(player)
                          .raw(
                              "reject."
                                  + check
                                      .reason()
                                      .name()
                                      .toLowerCase(java.util.Locale.ROOT)
                                      .replace('_', '-')))));
      return;
    }
    ItemSnapshot snapshot;
    try {
      snapshot = s.codec().encode(hand);
    } catch (ItemCodecException e) {
      player.sendMessage(
          s.messages(player).prefixed("create.item-rejected", Messages.text("reason", "invalid")));
      return;
    }
    ItemStack template = hand.clone();
    template.setAmount(1);
    List<Entry> list = lists.computeIfAbsent(player.getUniqueId(), id -> new ArrayList<>());
    synchronized (list) {
      if (list.size() >= MAX_ENTRIES) {
        player.sendMessage(
            s.messages(player).prefixed("shopping-list.full", Messages.number("max", MAX_ENTRIES)));
        return;
      }
      list.add(new Entry(snapshot, template, quantity, unit, flags.options()));
      player.sendMessage(
          s.messages(player)
              .prefixed(
                  "shopping-list.added",
                  Messages.number("count", list.size()),
                  Messages.number("max", MAX_ENTRIES)));
    }
  }

  private List<Entry> copy(Player player) {
    List<Entry> list = lists.get(player.getUniqueId());
    if (list == null) {
      return List.of();
    }
    synchronized (list) {
      return List.copyOf(list);
    }
  }

  private void show(Player player) {
    List<Entry> entries = copy(player);
    if (entries.isEmpty()) {
      player.sendMessage(s.messages(player).prefixed("shopping-list.empty"));
      return;
    }
    boolean exempt = player.hasPermission("orderhub.bypass.fee");
    int feeBp = s.orders().createFeeBpFor(player::hasPermission);
    long total = 0;
    long fees = 0;
    player.sendMessage(
        s.messages(player).get("shopping-list.header", Messages.number("count", entries.size())));
    int n = 1;
    for (Entry e : entries) {
      long cost = Money.multiply(e.unit(), e.quantity());
      total = Money.add(total, cost);
      fees = Money.add(fees, s.orders().quoteCreateFee(cost, exempt, feeBp));
      player.sendMessage(
          s.messages(player)
              .get(
                  "shopping-list.line",
                  Messages.number("nr", n++),
                  Messages.number("quantity", e.quantity()),
                  Messages.component("item", ItemService.nameOf(e.template())),
                  Messages.text("unit", Money.format(e.unit())),
                  Messages.text("total", Money.format(cost))));
    }
    player.sendMessage(
        s.messages(player)
            .get(
                "shopping-list.total",
                Messages.text("total", Money.format(total)),
                Messages.text("fee", Money.format(fees))));
  }

  private void remove(Player player, String[] args) {
    List<Entry> list = lists.get(player.getUniqueId());
    int nr = -1;
    if (args.length >= 3 && args[2].matches("[0-9]{1,3}")) {
      nr = Integer.parseInt(args[2]);
    }
    if (list == null) {
      player.sendMessage(s.messages(player).prefixed("shopping-list.empty"));
      return;
    }
    synchronized (list) {
      if (nr < 1 || nr > list.size()) {
        player.sendMessage(
            s.messages(player)
                .prefixed(
                    "shopping-list.bad-number",
                    Messages.text("input", args.length >= 3 ? args[2] : "")));
        return;
      }
      list.remove(nr - 1);
    }
    player.sendMessage(
        s.messages(player).prefixed("shopping-list.removed", Messages.number("nr", nr)));
  }

  private ItemStack icon(Material material, Component name) {
    ItemStack stack = new ItemStack(material);
    stack.editMeta(meta -> meta.displayName(name));
    return stack;
  }

  private void submit(Player player) {
    List<Entry> entries = copy(player);
    if (entries.isEmpty()) {
      player.sendMessage(s.messages(player).prefixed("shopping-list.empty"));
      return;
    }
    show(player);
    boolean exempt = player.hasPermission("orderhub.bypass.fee");
    int feeBp = s.orders().createFeeBpFor(player::hasPermission);
    int maxOpen = s.limits().maxOpenOrders(player::hasPermission);
    ConfirmMenu confirm =
        new ConfirmMenu(
            s.messages(player).get("shopping-list.confirm-title"),
            icon(Material.LIME_STAINED_GLASS_PANE, s.messages(player).get("menu.confirm")),
            icon(Material.RED_STAINED_GLASS_PANE, s.messages(player).get("menu.cancel")),
            p -> run(p, entries, feeBp, exempt, maxOpen),
            id -> {});
    s.menus().open(player, confirm);
  }

  private record Outcome(Entry entry, OrderService.CreateResult result, String status) {}

  private void run(Player player, List<Entry> entries, int feeBp, boolean exempt, int maxOpen) {
    UUID owner = player.getUniqueId();
    // Die Liste umgeht den Erstell-Cooldown nicht: ein Absenden zaehlt wie eine Erstellung.
    long waitMillis = create.cooldownWait(owner);
    if (waitMillis > 0) {
      player.sendMessage(
          s.messages(player)
              .prefixed("create.cooldown", Messages.number("seconds", (waitMillis + 999) / 1000)));
      return;
    }
    int factor = s.settings().get().priceDeviationFactor();
    boolean checkPrice = factor > 0 && !player.hasPermission("orderhub.bypass.price-check");
    Async.supply(
        s.scheduler(),
        s.logger(),
        player,
        () -> {
          List<Outcome> outcomes = new ArrayList<>();
          for (Entry e : entries) {
            if (checkPrice) {
              // Gleiche Plausibilitaetspruefung wie bei /order create, fuer jeden Eintrag.
              var rec =
                  s.insights()
                      .market(e.snapshot().itemKey(), 7, System.currentTimeMillis())
                      .recommendation();
              var deviation =
                  rec.isPresent()
                      ? PriceCheck.check(e.unit(), rec.get().median(), factor)
                      : PriceCheck.Deviation.NONE;
              if (deviation != PriceCheck.Deviation.NONE) {
                outcomes.add(new Outcome(e, null, "PRICE_" + deviation.name()));
                break;
              }
            }
            long cost = Money.multiply(e.unit(), e.quantity());
            long fee = s.orders().quoteCreateFee(cost, exempt, feeBp);
            OrderService.CreateResult r =
                create.createConfirmed(
                    owner,
                    e.snapshot(),
                    e.template(),
                    e.quantity(),
                    e.unit(),
                    e.options(),
                    feeBp,
                    exempt,
                    fee,
                    maxOpen);
            outcomes.add(new Outcome(e, r, r.status().name()));
            if (r.status() != OrderService.CreateStatus.CREATED) {
              break; // das Geld reicht nicht oder ein Limit ist erreicht: keine weiteren Versuche
            }
          }
          return outcomes;
        },
        outcomes -> finish(player, entries, outcomes),
        orphan -> {},
        () -> player.sendMessage(s.messages(player).prefixed("general.database-error")));
  }

  private void finish(Player player, List<Entry> entries, List<Outcome> outcomes) {
    int created = 0;
    long escrow = 0;
    List<Entry> left = new ArrayList<>(entries);
    String stop = null;
    for (Outcome o : outcomes) {
      if (o.result() != null && o.result().status() == OrderService.CreateStatus.CREATED) {
        created++;
        escrow += o.result().escrow();
        left.remove(o.entry());
        create.created(
            player,
            o.entry().template(),
            o.entry().snapshot(),
            o.entry().quantity(),
            o.entry().unit(),
            o.result());
      } else {
        stop = o.status();
      }
    }
    if (created == 0) {
      create.releaseCooldown(player.getUniqueId());
    }
    List<Entry> list = lists.get(player.getUniqueId());
    if (list != null) {
      synchronized (list) {
        list.clear();
        list.addAll(left);
      }
    }
    player.sendMessage(
        s.messages(player)
            .prefixed(
                stop == null ? "shopping-list.done" : "shopping-list.partial",
                Messages.number("created", created),
                Messages.number("count", entries.size()),
                Messages.text("total", Money.format(escrow)),
                Messages.text("reason", stop == null ? "-" : stop)));
  }
}
