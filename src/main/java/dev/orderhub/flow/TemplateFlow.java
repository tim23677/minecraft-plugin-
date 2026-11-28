package dev.orderhub.flow;

import dev.orderhub.bootstrap.Messages;
import dev.orderhub.domain.ItemSnapshot;
import dev.orderhub.domain.OrderTemplate;
import dev.orderhub.item.ItemCodecException;
import dev.orderhub.money.Money;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.regex.Pattern;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/**
 * {@code /order template save|use|delete|list}: Auftragsvorlagen je Spieler. Beim Benutzen gelten
 * die aktuellen Grenzen, Gebuehren und Sperrlisten, das Ergebnis geht durch dieselbe
 * Zusammenfassung und Bestaetigung wie {@code /order create}.
 *
 * @since 2.0.0
 */
public final class TemplateFlow {

  /** Hoechstzahl gespeicherter Vorlagen je Spieler. */
  public static final int MAX_PER_PLAYER = 10;

  private static final Pattern NAME = Pattern.compile("[A-Za-z0-9_-]{1,32}");

  private final Services s;
  private final CreateFlow create;

  public TemplateFlow(Services services, CreateFlow create) {
    this.s = services;
    this.create = create;
  }

  /**
   * @param args die Argumente nach {@code template}
   */
  public void handle(Player player, String[] args) {
    if (args.length == 0) {
      menu(player);
      return;
    }
    switch (args[0].toLowerCase(Locale.ROOT)) {
      case "save" -> save(player, args);
      case "use" -> use(player, args);
      case "delete" -> delete(player, args);
      case "list" -> list(player);
      case "share" -> share(player, args);
      case "import" -> importShared(player, args);
      default -> player.sendMessage(s.messages(player).prefixed("template.usage"));
    }
  }

  private boolean validName(Player player, String[] args) {
    if (args.length < 2 || !NAME.matcher(args[1]).matches()) {
      player.sendMessage(s.messages(player).prefixed("template.usage"));
      return false;
    }
    return true;
  }

  private void save(Player player, String[] args) {
    if (!validName(player, args)) {
      return;
    }
    if (args.length < 4 || !args[2].matches("[0-9]{1,7}")) {
      player.sendMessage(s.messages(player).prefixed("template.usage"));
      return;
    }
    OptionFlags.Result flags =
        OptionFlags.parse(java.util.Arrays.asList(args).subList(4, args.length));
    if (!flags.ok()) {
      player.sendMessage(
          s.messages(player)
              .prefixed("create.options-invalid", Messages.text("input", flags.invalid())));
      return;
    }
    if (flags.hasExtras()) {
      player.sendMessage(s.messages(player).prefixed("template.no-extras"));
      return;
    }
    int quantity = Integer.parseInt(args[2]);
    long unit;
    try {
      unit = Money.parse(args[3]);
    } catch (NumberFormatException e) {
      player.sendMessage(
          s.messages(player).prefixed("general.invalid-amount", Messages.text("input", args[3])));
      return;
    }
    if (quantity < 1
        || quantity > s.limits().maxQuantity()
        || unit < s.limits().minPrice()
        || unit > s.limits().maxPrice()) {
      player.sendMessage(
          s.messages(player).prefixed("general.invalid-amount", Messages.text("input", args[3])));
      return;
    }
    ItemStack hand = player.getInventory().getItemInMainHand();
    var check = s.matcher().validateForOrder(hand);
    if (!check.valid()) {
      player.sendMessage(
          s.messages(player).prefixed("create.item-rejected", Messages.text("reason", "invalid")));
      return;
    }
    final ItemSnapshot snapshot;
    try {
      snapshot = s.codec().encode(hand);
    } catch (ItemCodecException e) {
      player.sendMessage(
          s.messages(player).prefixed("create.item-rejected", Messages.text("reason", "invalid")));
      return;
    }
    String name = args[1];
    OrderTemplate template =
        new OrderTemplate(
            0,
            player.getUniqueId(),
            name,
            snapshot,
            unit,
            quantity,
            1,
            s.settings().get().expiryHours(),
            flags.options(),
            false,
            System.currentTimeMillis());
    Async.supply(
        s.scheduler(),
        s.logger(),
        player,
        () -> s.storage().transact(uow -> uow.templates().save(template, MAX_PER_PLAYER)).join(),
        saved ->
            player.sendMessage(
                saved
                    ? s.messages(player).prefixed("template.saved", Messages.text("name", name))
                    : s.messages(player)
                        .prefixed("template.limit", Messages.number("max", MAX_PER_PLAYER))),
        orphan -> {},
        () -> player.sendMessage(s.messages(player).prefixed("general.database-error")));
  }

  private void use(Player player, String[] args) {
    if (!validName(player, args)) {
      return;
    }
    String name = args[1];
    Async.supply(
        s.scheduler(),
        s.logger(),
        player,
        () -> s.storage().transact(uow -> uow.templates().find(player.getUniqueId(), name)).join(),
        found -> {
          if (found.isEmpty()) {
            player.sendMessage(
                s.messages(player).prefixed("template.not-found", Messages.text("name", name)));
            return;
          }
          OrderTemplate t = found.get();
          Optional<ItemStack> stack = ItemService.decode(s.codec(), t.item());
          if (stack.isEmpty()) {
            player.sendMessage(
                s.messages(player)
                    .prefixed("create.item-rejected", Messages.text("reason", "invalid")));
            return;
          }
          ItemStack sample = stack.get();
          sample.setAmount(1);
          create.startFromTemplate(
              player, t.item(), sample, t.quantity(), t.unitPrice(), t.options());
        },
        orphan -> {},
        () -> player.sendMessage(s.messages(player).prefixed("general.database-error")));
  }

  private void delete(Player player, String[] args) {
    if (!validName(player, args)) {
      return;
    }
    String name = args[1];
    Async.supply(
        s.scheduler(),
        s.logger(),
        player,
        () ->
            s.storage().transact(uow -> uow.templates().delete(player.getUniqueId(), name)).join(),
        removed ->
            player.sendMessage(
                removed
                    ? s.messages(player).prefixed("template.deleted", Messages.text("name", name))
                    : s.messages(player)
                        .prefixed("template.not-found", Messages.text("name", name))),
        orphan -> {},
        () -> player.sendMessage(s.messages(player).prefixed("general.database-error")));
  }

  private void list(Player player) {
    Async.supply(
        s.scheduler(),
        s.logger(),
        player,
        () -> s.storage().transact(uow -> uow.templates().list(player.getUniqueId())).join(),
        (List<OrderTemplate> all) -> {
          if (all.isEmpty()) {
            player.sendMessage(s.messages(player).prefixed("template.empty"));
            return;
          }
          player.sendMessage(s.messages(player).prefixed("template.list-header"));
          for (OrderTemplate t : all) {
            Optional<ItemStack> stack = ItemService.decode(s.codec(), t.item());
            player.sendMessage(
                s.messages(player)
                    .get(
                        "template.list-entry",
                        Messages.text("name", t.name()),
                        Messages.number("quantity", t.quantity()),
                        Messages.component(
                            "item",
                            stack
                                .map(ItemService::nameOf)
                                .orElse(net.kyori.adventure.text.Component.text("?"))),
                        Messages.text("unit", Money.format(t.unitPrice()))));
          }
        },
        orphan -> {},
        () -> player.sendMessage(s.messages(player).prefixed("general.database-error")));
  }

  /** Hoechstzahl gleichzeitig geteilter Vorlagen je Spieler. */
  static final int MAX_SHARES_PER_PLAYER = 10;

  /** Wie lange ein Code gilt. */
  static final long SHARE_VALID_MILLIS = 7L * 24 * 3_600_000L;

  private static final String CODE_ALPHABET = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";
  private static final Pattern CODE = Pattern.compile("[A-Z2-9]{8}");
  private static final java.security.SecureRandom RANDOM = new java.security.SecureRandom();

  private static String newCode() {
    StringBuilder code = new StringBuilder(8);
    for (int i = 0; i < 8; i++) {
      code.append(CODE_ALPHABET.charAt(RANDOM.nextInt(CODE_ALPHABET.length())));
    }
    return code.toString();
  }

  private void share(Player player, String[] args) {
    if (!validName(player, args)) {
      return;
    }
    String name = args[1];
    Async.supply(
        s.scheduler(),
        s.logger(),
        player,
        () ->
            s.storage()
                .transact(uow -> {
                  uow.templates().purgeSharesBefore(uow.now() - SHARE_VALID_MILLIS);
                  Optional<OrderTemplate> own = uow.templates().find(player.getUniqueId(), name);
                  if (own.isEmpty()) {
                    return "missing";
                  }
                  if (uow.templates().countShares(player.getUniqueId()) >= MAX_SHARES_PER_PLAYER) {
                    return "limit";
                  }
                  OrderTemplate copy = own.get();
                  OrderTemplate shared =
                      new OrderTemplate(
                          0,
                          copy.owner(),
                          copy.name(),
                          copy.item(),
                          copy.unitPrice(),
                          copy.quantity(),
                          copy.minDelivery(),
                          copy.lifetimeHours(),
                          copy.options(),
                          copy.autoRenew(),
                          uow.now());
                  for (int attempt = 0; attempt < 5; attempt++) {
                    String code = newCode();
                    if (uow.templates().share(shared, code)) {
                      return code;
                    }
                  }
                  return "busy";
                })
                .join(),
        result ->
            player.sendMessage(
                switch (result) {
                  case "missing" ->
                      s.messages(player)
                          .prefixed("template.not-found", Messages.text("name", name));
                  case "limit" ->
                      s.messages(player)
                          .prefixed(
                              "template.share-limit",
                              Messages.number("max", MAX_SHARES_PER_PLAYER));
                  case "busy" -> s.messages(player).prefixed("general.busy");
                  default ->
                      s.messages(player)
                          .prefixed(
                              "template.shared",
                              Messages.text("name", name),
                              Messages.text("code", result),
                              Messages.number("days", SHARE_VALID_MILLIS / (24 * 3_600_000L)));
                }),
        orphan -> {},
        () -> player.sendMessage(s.messages(player).prefixed("general.database-error")));
  }

  private void importShared(Player player, String[] args) {
    if (args.length != 2 || !CODE.matcher(args[1].toUpperCase(Locale.ROOT)).matches()) {
      player.sendMessage(s.messages(player).prefixed("template.import-usage"));
      return;
    }
    String code = args[1].toUpperCase(Locale.ROOT);
    Async.supply(
        s.scheduler(),
        s.logger(),
        player,
        () ->
            s.storage()
                .transact(uow -> {
                  Optional<OrderTemplate> shared =
                      uow.templates().findShared(code, uow.now() - SHARE_VALID_MILLIS);
                  if (shared.isEmpty()) {
                    return Optional.<String>empty();
                  }
                  OrderTemplate source = shared.get();
                  String name = freeName(uow, player.getUniqueId(), source.name());
                  OrderTemplate mine =
                      new OrderTemplate(
                          0,
                          player.getUniqueId(),
                          name,
                          source.item(),
                          source.unitPrice(),
                          source.quantity(),
                          source.minDelivery(),
                          source.lifetimeHours(),
                          source.options(),
                          source.autoRenew(),
                          uow.now());
                  return Optional.of(
                      uow.templates().save(mine, MAX_PER_PLAYER) ? name : "\u0000limit");
                })
                .join(),
        result -> {
          if (result.isEmpty()) {
            player.sendMessage(s.messages(player).prefixed("template.import-not-found"));
          } else if (result.get().equals("\u0000limit")) {
            player.sendMessage(
                s.messages(player)
                    .prefixed("template.limit", Messages.number("max", MAX_PER_PLAYER)));
          } else {
            player.sendMessage(
                s.messages(player)
                    .prefixed("template.imported", Messages.text("name", result.get())));
          }
        },
        orphan -> {},
        () -> player.sendMessage(s.messages(player).prefixed("general.database-error")));
  }

  /** Ein Name, den der Spieler noch nicht benutzt: der Wunschname, sonst mit Zaehler. */
  private static String freeName(
      dev.orderhub.storage.UnitOfWork uow, java.util.UUID owner, String wanted) {
    if (uow.templates().find(owner, wanted).isEmpty()) {
      return wanted;
    }
    for (int n = 2; n < 100; n++) {
      String suffix = "-" + n;
      String base =
          wanted.length() + suffix.length() > 32
              ? wanted.substring(0, 32 - suffix.length())
              : wanted;
      if (uow.templates().find(owner, base + suffix).isEmpty()) {
        return base + suffix;
      }
    }
    return wanted;
  }

  private static final List<Integer> MENU_SLOTS =
      java.util.stream.IntStream.range(0, 45).boxed().toList();

  /** Oeffnet die Vorlagen als Menue: Linksklick benutzt, Rechtsklick loescht. */
  public void menu(Player player) {
    Async.supply(
        s.scheduler(),
        s.logger(),
        player,
        () -> s.storage().transact(uow -> uow.templates().list(player.getUniqueId())).join(),
        (List<OrderTemplate> all) -> {
          if (all.isEmpty()) {
            player.sendMessage(s.messages(player).prefixed("template.empty"));
            return;
          }
          var menu =
              new dev.orderhub.gui.PagedMenu<OrderTemplate>(
                  s.messages(player).get("menu.templates-title"),
                  6,
                  MENU_SLOTS,
                  45,
                  53,
                  named(
                      org.bukkit.Material.ARROW,
                      s.messages(player).get("menu.previous"),
                      List.of()),
                  named(org.bukkit.Material.ARROW, s.messages(player).get("menu.next"), List.of()),
                  t -> button(t));
          menu.setItems(all);
          s.menus().open(player, menu);
        },
        orphan -> {},
        () -> player.sendMessage(s.messages(player).prefixed("general.database-error")));
  }

  private dev.orderhub.gui.Button button(OrderTemplate t) {
    ItemStack base =
        ItemService.decode(s.codec(), t.item())
            .orElseGet(() -> new ItemStack(org.bukkit.Material.BARRIER));
    base.setAmount(1);
    var line =
        s.messages()
            .get(
                "template.list-entry",
                Messages.text("name", t.name()),
                Messages.number("quantity", t.quantity()),
                Messages.component("item", ItemService.nameOf(base)),
                Messages.text("unit", Money.format(t.unitPrice())));
    base.editMeta(meta -> {
      meta.displayName(net.kyori.adventure.text.Component.text(t.name()));
      meta.lore(List.of(line, s.messages().get("template.menu-hint")));
    });
    return dev.orderhub.gui.Button.of(
        base,
        ctx -> {
          Player p = ctx.player();
          p.closeInventory();
          if (ctx.clickType() == org.bukkit.event.inventory.ClickType.RIGHT) {
            handle(p, new String[] {"delete", t.name()});
          } else {
            handle(p, new String[] {"use", t.name()});
          }
        });
  }

  private static ItemStack named(
      org.bukkit.Material material,
      net.kyori.adventure.text.Component name,
      List<net.kyori.adventure.text.Component> lore) {
    ItemStack stack = new ItemStack(material);
    stack.editMeta(meta -> {
      meta.displayName(name);
      meta.lore(lore);
    });
    return stack;
  }
}
