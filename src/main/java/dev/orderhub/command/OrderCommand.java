package dev.orderhub.command;

import dev.orderhub.bootstrap.Messages;
import dev.orderhub.domain.OrderQuery;
import dev.orderhub.flow.CreateFlow;
import dev.orderhub.flow.DeliveryFlow;
import dev.orderhub.flow.Menus;
import dev.orderhub.flow.ParcelFlow;
import dev.orderhub.flow.Services;
import dev.orderhub.gui.MainMenu;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.function.Consumer;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Player;
import org.jetbrains.annotations.NotNull;

/** /order mit Unterbefehlen. Jede Aktion prueft die zugehoerige Permission. */
public final class OrderCommand implements CommandHandler {

  private static final List<String> SUBCOMMANDS =
      List.of(
          "help",
          "create",
          "new",
          "list",
          "offer",
          "offers",
          "buy",
          "mine",
          "market",
          "sell",
          "template",
          "renew",
          "info",
          "top",
          "claims",
          "returns",
          "deliver",
          "cancel",
          "stats",
          "history",
          "favorites",
          "analytics");

  /**
   * Unterbefehle, die je eine Datenbankabfrage ausloesen und deshalb gedrosselt werden, mit dem
   * Recht, das sie brauchen. Wer das Recht nicht hat, bekommt die Ablehnung statt der Drosselung.
   */
  private static final java.util.Map<String, String> QUERIES =
      java.util.Map.ofEntries(
          java.util.Map.entry("market", "orderhub.market"),
          java.util.Map.entry("offers", "orderhub.market"),
          java.util.Map.entry("sell", "orderhub.market"),
          java.util.Map.entry("info", "orderhub.market"),
          java.util.Map.entry("analytics", "orderhub.market"),
          java.util.Map.entry("mine", "orderhub.create"),
          java.util.Map.entry("claims", "orderhub.use"),
          java.util.Map.entry("returns", "orderhub.use"),
          java.util.Map.entry("stats", "orderhub.stats"),
          java.util.Map.entry("history", "orderhub.stats"),
          java.util.Map.entry("top", "orderhub.stats"),
          java.util.Map.entry("favorites", "orderhub.favorites"));

  private final dev.orderhub.flow.QueryThrottle throttle =
      new dev.orderhub.flow.QueryThrottle(System::currentTimeMillis);
  private final Services s;
  private final CreateFlow create;
  private volatile dev.orderhub.flow.CreateMenu createMenu;
  private volatile dev.orderhub.flow.ShoppingList shoppingList;
  private volatile dev.orderhub.flow.OfferFlow offerFlow;
  private final DeliveryFlow delivery;
  private final Menus menus;
  private final ParcelFlow claims;
  private final ParcelFlow returns;
  private final dev.orderhub.flow.InsightsFlow insights;
  private volatile dev.orderhub.flow.SellFlow sell;
  private volatile dev.orderhub.flow.TemplateFlow templates;
  private volatile dev.orderhub.flow.RenewFlow renewal;
  private volatile dev.orderhub.flow.InfoFlow orderInfo;
  private volatile dev.orderhub.flow.TopFlow topFlow;
  private volatile dev.orderhub.flow.InsightMenus insightMenus;

  /** Verdrahtet die Menues fuer Statistik, Verlauf, Favoriten und Analyse. */
  @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification =
          "Die Menues sind ein einmal beim Start verdrahteter Dienst, den der Befehl nur aufruft. "
              + "Er wird weder veraendert noch weitergegeben.")
  public void insightMenus(dev.orderhub.flow.InsightMenus menus) {
    this.insightMenus = menus;
  }

  /** Verdrahtet {@code /order top}. */
  public void topFlow(dev.orderhub.flow.TopFlow flow) {
    this.topFlow = flow;
  }

  /** Verdrahtet {@code /order info}. */
  public void orderInfo(dev.orderhub.flow.InfoFlow flow) {
    this.orderInfo = flow;
  }

  /** Verdrahtet {@code /order renew}. */
  public void renewal(dev.orderhub.flow.RenewFlow flow) {
    this.renewal = flow;
  }

  /** Verdrahtet {@code /order template}. */
  @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification =
          "Wired once at start, the command only calls the service and never changes or passes it on.")
  public void templates(dev.orderhub.flow.TemplateFlow flow) {
    this.templates = flow;
  }

  /** Verdrahtet {@code /order new}, das Erstellmenue. */
  public void createMenu(dev.orderhub.flow.CreateMenu menu) {
    this.createMenu = menu;
  }

  /** Verdrahtet {@code /order offer}, {@code offers} und {@code buy}: die Verkaufsangebote. */
  public void offers(dev.orderhub.flow.OfferFlow flow) {
    this.offerFlow = flow;
  }

  /** Verdrahtet {@code /order list}, die Einkaufsliste. */
  @edu.umd.cs.findbugs.annotations.SuppressFBWarnings(
      value = "EI_EXPOSE_REP2",
      justification =
          "Wired once at start, the command only calls the flow and never changes or passes it on.")
  public void shoppingList(dev.orderhub.flow.ShoppingList list) {
    this.shoppingList = list;
  }

  /** Verdrahtet {@code /order sell}. */
  public void sell(dev.orderhub.flow.SellFlow flow) {
    this.sell = flow;
  }

  public OrderCommand(
      Services services,
      CreateFlow create,
      DeliveryFlow delivery,
      Menus menus,
      ParcelFlow claims,
      ParcelFlow returns,
      dev.orderhub.flow.InsightsFlow insights) {
    this.s = services;
    this.create = create;
    this.delivery = delivery;
    this.menus = menus;
    this.claims = claims;
    this.returns = returns;
    this.insights = insights;
  }

  @Override
  public boolean canUse(@NotNull CommandSender sender) {
    return sender.hasPermission("orderhub.use");
  }

  @Override
  public boolean execute(@NotNull CommandSender sender, @NotNull String[] args) {
    if (!(sender instanceof Player player)) {
      sender.sendMessage(s.messages(sender).prefixed("general.players-only"));
      return true;
    }
    if (!player.hasPermission("orderhub.use")) {
      deny(player);
      return true;
    }
    if (args.length == 0) {
      openMain(player);
      return true;
    }
    String sub = args[0].toLowerCase(Locale.ROOT);
    if (QUERIES.containsKey(sub)
        && player.hasPermission(QUERIES.get(sub))
        && !throttle.tryAcquire(player.getUniqueId(), s.settings().get().queryIntervalMs())) {
      player.sendMessage(s.messages(player).prefixed("general.slow-down"));
      return true;
    }
    switch (sub) {
      case "help" -> {
        player.sendMessage(s.messages(player).prefixed("general.help"));
        player.sendMessage(s.messages(player).prefixed("general.help-more"));
      }
      case "create" -> {
        if (!need(player, "orderhub.create")) {
          return true;
        }
        if (args.length == 1) {
          create.start(player, null, null);
        } else if (args.length >= 3) {
          var flags =
              dev.orderhub.flow.OptionFlags.parse(
                  java.util.Arrays.asList(args).subList(3, args.length));
          if (flags.ok()) {
            var extras = extrasOf(player, flags);
            if (extras.isPresent()) {
              create.start(player, args[1], args[2], flags.options(), extras.get());
            }
          } else {
            player.sendMessage(
                s.messages(player)
                    .prefixed("create.options-invalid", Messages.text("input", flags.invalid())));
          }
        } else {
          player.sendMessage(s.messages(player).prefixed("general.usage-create"));
        }
      }
      case "offer" -> {
        if (need(player, "orderhub.create")) {
          offer(player, args);
        }
      }
      case "offers" -> {
        if (need(player, "orderhub.market")) {
          dev.orderhub.flow.OfferFlow flow = offerFlow;
          if (flow == null) {
            player.sendMessage(s.messages(player).prefixed("general.not-available"));
          } else {
            flow.market(
                player,
                args.length < 2
                    ? null
                    : String.join(" ", java.util.Arrays.copyOfRange(args, 1, args.length)));
          }
        }
      }
      case "buy" -> {
        if (need(player, "orderhub.market")) {
          buyOffer(player, args);
        }
      }
      case "list" -> {
        if (need(player, "orderhub.create")) {
          dev.orderhub.flow.ShoppingList list = shoppingList;
          if (list == null) {
            player.sendMessage(s.messages(player).prefixed("general.not-available"));
          } else {
            list.handle(player, args);
          }
        }
      }
      case "new" -> {
        if (need(player, "orderhub.create")) {
          openCreateMenu(player);
        }
      }
      case "mine" -> {
        if (need(player, "orderhub.create")) {
          menus.openMine(player);
        }
      }
      case "market" -> {
        if (need(player, "orderhub.market")) {
          openMarket(player, args);
        }
      }
      case "template" -> {
        if (need(player, "orderhub.create")) {
          dev.orderhub.flow.TemplateFlow flow = templates;
          if (flow == null) {
            player.sendMessage(s.messages(player).prefixed("general.not-available"));
          } else {
            flow.handle(player, java.util.Arrays.copyOfRange(args, 1, args.length));
          }
        }
      }
      case "sell" -> {
        if (need(player, "orderhub.market")) {
          dev.orderhub.flow.SellFlow flow = sell;
          if (flow == null) {
            player.sendMessage(s.messages(player).prefixed("general.not-available"));
          } else {
            flow.start(player, args.length > 1 ? args[1] : null);
          }
        }
      }
      case "claims" -> menus.openClaims(player);
      case "returns" -> returns.claimAll(player);
      case "deliver" -> {
        if (need(player, "orderhub.market")) {
          withId(player, args, delivery::open);
        }
      }
      case "cancel" -> {
        if (need(player, "orderhub.create")) {
          withId(player, args, menus::cancel);
        }
      }
      case "top" -> {
        if (need(player, "orderhub.stats")) {
          dev.orderhub.flow.TopFlow flow = topFlow;
          if (flow == null) {
            player.sendMessage(s.messages(player).prefixed("general.not-available"));
          } else {
            flow.show(player, java.util.Arrays.copyOfRange(args, 1, args.length));
          }
        }
      }
      case "info" -> {
        if (need(player, "orderhub.market")) {
          dev.orderhub.flow.InfoFlow flow = orderInfo;
          if (flow == null) {
            player.sendMessage(s.messages(player).prefixed("general.not-available"));
          } else if (args.length == 2 && args[1].matches("[0-9]{1,18}")) {
            flow.show(player, Long.parseLong(args[1]));
          } else {
            player.sendMessage(s.messages(player).prefixed("order.info-usage"));
          }
        }
      }
      case "renew" -> {
        if (need(player, "orderhub.create")) {
          dev.orderhub.flow.RenewFlow flow = renewal;
          if (flow == null) {
            player.sendMessage(s.messages(player).prefixed("general.not-available"));
          } else {
            flow.handle(player, args);
          }
        }
      }
      case "stats" -> {
        if (need(player, "orderhub.stats")) {
          if (insightMenus != null) {
            insightMenus.stats(player);
          } else {
            insights.showStats(player);
          }
        }
      }
      case "history" -> {
        if (need(player, "orderhub.stats")) {
          if (insightMenus != null) {
            insightMenus.history(player);
          } else {
            insights.showHistory(player);
          }
        }
      }
      case "favorites" -> {
        if (need(player, "orderhub.favorites")) {
          if (args.length <= 1 && insightMenus != null) {
            insightMenus.favorites(player);
          } else {
            insights.favorites(player, args);
          }
        }
      }
      case "analytics" -> {
        if (need(player, "orderhub.market")) {
          boolean fromHand = args.length <= 1;
          var hand = player.getInventory().getItemInMainHand();
          if (insightMenus != null && (!fromHand || !hand.isEmpty())) {
            String key =
                fromHand
                    ? hand.getType().getKey().toString()
                    : (args[1].contains(":")
                        ? args[1].toLowerCase(Locale.ROOT)
                        : "minecraft:" + args[1].toLowerCase(Locale.ROOT));
            insightMenus.analytics(player, key);
          } else {
            insights.analytics(player, args.length > 1 ? args[1] : null);
          }
        }
      }
      default -> {
        var suggestion = Suggest.closest(args[0], SUBCOMMANDS);
        if (suggestion.isPresent()) {
          player.sendMessage(
              s.messages(player)
                  .prefixed(
                      "general.unknown-subcommand-suggest",
                      Messages.text("suggestion", suggestion.get())));
        } else {
          player.sendMessage(s.messages(player).prefixed("general.unknown-subcommand"));
        }
      }
    }
    return true;
  }

  /**
   * Notiz und bevorzugte Lieferanten aus den Optionen. Namen muessen Spielern gehoeren, die dieser
   * Server kennt (nur Cache, keine Netzabfrage). Meldet dem Spieler, was nicht passt.
   */
  private java.util.Optional<dev.orderhub.domain.OrderExtras> extrasOf(
      Player player, dev.orderhub.flow.OptionFlags.Result flags) {
    java.util.Set<java.util.UUID> ids = new java.util.LinkedHashSet<>();
    for (String name : flags.supplierNames()) {
      org.bukkit.OfflinePlayer known = org.bukkit.Bukkit.getOfflinePlayerIfCached(name);
      if (known == null) {
        player.sendMessage(
            s.messages(player).prefixed("create.suppliers-unknown", Messages.text("input", name)));
        return java.util.Optional.empty();
      }
      ids.add(known.getUniqueId());
    }
    return java.util.Optional.of(new dev.orderhub.domain.OrderExtras(flags.note(), ids));
  }

  /** {@code /order market [sortierung] [suchtext...] [min=preis] [max=preis]}. */
  private void openMarket(Player player, String[] args) {
    var parsed = dev.orderhub.flow.MarketArgs.parse(args);
    if (!parsed.ok()) {
      player.sendMessage(
          s.messages(player)
              .prefixed("general.invalid-amount", Messages.text("input", parsed.invalid())));
      return;
    }
    menus.openMarket(player, parsed.filter());
  }

  /** {@code /order offer <menge> <preis>|mine|cancel <id>}. */
  private void offer(Player player, String[] args) {
    dev.orderhub.flow.OfferFlow flow = offerFlow;
    if (flow == null) {
      player.sendMessage(s.messages(player).prefixed("general.not-available"));
      return;
    }
    if (args.length == 2 && args[1].equalsIgnoreCase("mine")) {
      flow.mine(player);
    } else if (args.length == 3 && args[1].equalsIgnoreCase("cancel")) {
      if (args[2].matches("[0-9]{1,18}")) {
        flow.cancel(player, Long.parseLong(args[2]));
      } else {
        player.sendMessage(
            s.messages(player).prefixed("general.invalid-number", Messages.text("input", args[2])));
      }
    } else if (args.length == 3) {
      flow.create(player, args[1], args[2]);
    } else {
      player.sendMessage(s.messages(player).prefixed("offer.usage"));
    }
  }

  /** {@code /order buy <id> [menge]}: ohne Menge wird alles gekauft, was das Angebot noch hat. */
  private void buyOffer(Player player, String[] args) {
    dev.orderhub.flow.OfferFlow flow = offerFlow;
    if (flow == null) {
      player.sendMessage(s.messages(player).prefixed("general.not-available"));
      return;
    }
    if (args.length < 2 || args.length > 3 || !args[1].matches("[0-9]{1,18}")) {
      player.sendMessage(s.messages(player).prefixed("offer.usage"));
      return;
    }
    if (args.length == 3 && !args[2].matches("[0-9]{1,7}")) {
      player.sendMessage(
          s.messages(player).prefixed("general.invalid-number", Messages.text("input", args[2])));
      return;
    }
    flow.buy(player, Long.parseLong(args[1]), args.length == 3 ? Integer.parseInt(args[2]) : -1);
  }

  private void openCreateMenu(Player player) {
    dev.orderhub.flow.CreateMenu menu = createMenu;
    if (menu == null) {
      player.sendMessage(s.messages(player).prefixed("general.usage-create"));
    } else {
      menu.open(player);
    }
  }

  private void openMain(Player player) {
    Map<MainMenu.Target, Consumer<Player>> handlers = new EnumMap<>(MainMenu.Target.class);
    handlers.put(MainMenu.Target.MARKET, p -> menus.openMarket(p, OrderQuery.Sort.NEWEST));
    handlers.put(MainMenu.Target.MINE, menus::openMine);
    handlers.put(MainMenu.Target.CREATE, this::openCreateMenu);
    handlers.put(MainMenu.Target.CLAIMS, menus::openClaims);
    s.menus().open(player, new MainMenu(s.messages(player)::get, handlers));
  }

  private boolean need(Player player, String permission) {
    if (player.hasPermission(permission)) {
      return true;
    }
    deny(player);
    return false;
  }

  private void deny(Player player) {
    player.sendMessage(s.messages(player).prefixed("general.no-permission"));
  }

  private void withId(
      Player player, String[] args, java.util.function.BiConsumer<Player, Long> action) {
    if (args.length < 2 || !args[1].matches("[0-9]{1,18}")) {
      player.sendMessage(
          s.messages(player)
              .prefixed(
                  "general.invalid-number",
                  Messages.text("input", args.length < 2 ? "" : args[1])));
      return;
    }
    action.accept(player, Long.parseLong(args[1]));
  }

  @Override
  public List<String> complete(@NotNull CommandSender sender, @NotNull String[] args) {
    if (!sender.hasPermission("orderhub.use")) {
      return List.of();
    }
    if (args.length == 1) {
      return filter(SUBCOMMANDS, args[0]);
    }
    if (args.length >= 2 && args[0].equalsIgnoreCase("market")) {
      List<String> options = new ArrayList<>(dev.orderhub.flow.MarketArgs.SUGGESTIONS);
      if (args.length == 2) {
        for (OrderQuery.Sort sort : OrderQuery.Sort.values()) {
          options.add(sort.name().toLowerCase(Locale.ROOT).replace('_', '-'));
        }
      }
      return filter(options, args[args.length - 1]);
    }
    if (args.length == 2 && args[0].equalsIgnoreCase("top")) {
      return filter(dev.orderhub.flow.TopFlow.STATS, args[1]);
    }
    if (args.length == 2 && args[0].equalsIgnoreCase("sell")) {
      return filter(List.of("all", "1", "16", "64"), args[1]);
    }
    if (args.length == 2 && args[0].equalsIgnoreCase("create")) {
      return filter(List.of("1", "16", "64", "576", "2304"), args[1]);
    }
    if (args.length >= 4 && args[0].equalsIgnoreCase("create")) {
      return filter(dev.orderhub.flow.OptionFlags.SUGGESTIONS, args[args.length - 1]);
    }
    if (args.length >= 5
        && args[0].equalsIgnoreCase("template")
        && args[1].equalsIgnoreCase("save")) {
      return filter(dev.orderhub.flow.OptionFlags.SUGGESTIONS, args[args.length - 1]);
    }
    if (args.length == 2 && args[0].equalsIgnoreCase("template")) {
      return filter(List.of("save", "use", "delete", "list", "share", "import"), args[1]);
    }
    return List.of();
  }

  static List<String> filter(List<String> options, String prefix) {
    String p = prefix.toLowerCase(Locale.ROOT);
    return options.stream().filter(o -> o.startsWith(p)).toList();
  }
}
