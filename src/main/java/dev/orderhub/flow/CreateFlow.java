package dev.orderhub.flow;

import dev.orderhub.bootstrap.Messages;
import dev.orderhub.bootstrap.Settings;
import dev.orderhub.domain.ItemSnapshot;
import dev.orderhub.domain.OrderExtras;
import dev.orderhub.domain.OrderOptions;
import dev.orderhub.gui.ConfirmMenu;
import dev.orderhub.item.ItemCodecException;
import dev.orderhub.item.ValidationResult;
import dev.orderhub.money.Money;
import dev.orderhub.service.OrderService;
import java.time.Duration;
import java.util.List;
import java.util.OptionalInt;
import java.util.UUID;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/**
 * Erstellen eines Auftrags: Item aus der Hand, Menge und Preis per Argument oder Chat,
 * Bestaetigung.
 */
public final class CreateFlow {

  private final Services s;
  private final ChatInput chat;

  public CreateFlow(Services services, ChatInput chat) {
    this(services, chat, System::currentTimeMillis);
  }

  CreateFlow(Services services, ChatInput chat, java.util.function.LongSupplier clock) {
    this.s = services;
    this.chat = chat;
    this.cooldown = new CreateCooldown(clock);
  }

  /**
   * Startet die Erstellung. {@code quantity} und {@code price} duerfen {@code null} sein (Chat).
   */
  public void start(Player player, String quantity, String price) {
    start(player, quantity, price, OrderOptions.EXACT);
  }

  /** Wie {@link #start(Player, String, String)}, mit Auftragsoptionen aus dem Befehl. */
  public void start(Player player, String quantity, String price, OrderOptions options) {
    start(player, quantity, price, options, OrderExtras.EMPTY);
  }

  /** Wie oben, mit Notiz und bevorzugten Lieferanten. */
  public void start(
      Player player, String quantity, String price, OrderOptions options, OrderExtras extras) {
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
    final ItemSnapshot snapshot;
    try {
      snapshot = s.codec().encode(hand);
    } catch (ItemCodecException e) {
      player.sendMessage(
          s.messages(player).prefixed("create.item-rejected", Messages.text("reason", "invalid")));
      return;
    }
    ItemStack template = hand.clone();
    template.setAmount(1);
    Settings settings = s.settings().get();
    if (quantity != null && price != null) {
      withQuantity(player, snapshot, template, quantity, price, options, extras);
      return;
    }
    player.sendMessage(
        s.messages(player)
            .prefixed("create.prompt-quantity", Messages.text("cancel", settings.cancelWord())));
    chat.await(
        player,
        settings.inputTimeoutSeconds(),
        q -> {
          if (parseQuantity(q).isEmpty()) {
            // Wrong input is reported right away, the player does not type a price for nothing.
            player.sendMessage(
                s.messages(player).prefixed("general.invalid-number", Messages.text("input", q)));
            return;
          }
          player.sendMessage(
              s.messages(player)
                  .prefixed("create.prompt-price", Messages.text("cancel", settings.cancelWord())));
          chat.await(
              player,
              settings.inputTimeoutSeconds(),
              p -> withQuantity(player, snapshot, template, q, p, options, extras),
              () -> player.sendMessage(s.messages(player).prefixed("create.cancelled")));
        },
        () -> player.sendMessage(s.messages(player).prefixed("create.cancelled")));
  }

  private void withQuantity(
      Player player,
      ItemSnapshot snapshot,
      ItemStack template,
      String qRaw,
      String pRaw,
      OrderOptions options,
      OrderExtras extras) {
    OptionalInt q = parseQuantity(qRaw);
    if (q.isEmpty()) {
      player.sendMessage(
          s.messages(player).prefixed("general.invalid-number", Messages.text("input", qRaw)));
      return;
    }
    final long unit;
    try {
      unit = Money.parse(pRaw);
    } catch (NumberFormatException e) {
      player.sendMessage(
          s.messages(player).prefixed("general.invalid-amount", Messages.text("input", pRaw)));
      return;
    }
    review(player, snapshot, template, q.getAsInt(), unit, options, extras);
  }

  /** Startet die Erstellung aus einer Vorlage: gleiche Pruefungen, Zusammenfassung, Bestaetigen. */
  public void startFromTemplate(
      Player player,
      ItemSnapshot snapshot,
      ItemStack template,
      int quantity,
      long unit,
      OrderOptions options) {
    ValidationResult check = s.matcher().validateForOrder(template);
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
    review(player, snapshot, template, quantity, unit, options, OrderExtras.EMPTY);
  }

  private void review(
      Player player,
      ItemSnapshot snapshot,
      ItemStack template,
      int quantityValue,
      long unit,
      OrderOptions options,
      OrderExtras extras) {
    OptionalInt q = OptionalInt.of(quantityValue);
    if (unit < s.limits().minPrice() || unit > s.limits().maxPrice()) {
      player.sendMessage(
          s.messages(player)
              .prefixed(
                  "create.price-out-of-range",
                  Messages.text("min", Money.format(s.limits().minPrice())),
                  Messages.text("max", Money.format(s.limits().maxPrice()))));
      return;
    }
    var band = s.limits().priceBand(snapshot.itemKey());
    if (band != null && !band.contains(unit)) {
      player.sendMessage(
          s.messages(player)
              .prefixed(
                  "create.price-band",
                  Messages.text("min", Money.format(band.min())),
                  Messages.text("max", Money.format(band.max()))));
      return;
    }
    if (q.getAsInt() < 1 || q.getAsInt() > s.limits().maxQuantity()) {
      player.sendMessage(
          s.messages(player)
              .prefixed(
                  "create.quantity-out-of-range",
                  Messages.number("max", s.limits().maxQuantity())));
      return;
    }
    int factor = s.settings().get().priceDeviationFactor();
    if (factor > 0 && !player.hasPermission("orderhub.bypass.price-check")) {
      String itemKey = snapshot.itemKey();
      Async.supply(
          s.scheduler(),
          s.logger(),
          player,
          () -> s.insights().market(itemKey, 7, System.currentTimeMillis()).recommendation(),
          rec -> {
            var deviation =
                rec.isPresent()
                    ? PriceCheck.check(unit, rec.get().median(), factor)
                    : PriceCheck.Deviation.NONE;
            if (deviation == PriceCheck.Deviation.NONE) {
              confirmStep(player, snapshot, template, q.getAsInt(), unit, options, extras);
              return;
            }
            player.sendMessage(
                s.messages(player)
                    .prefixed(
                        deviation == PriceCheck.Deviation.TOO_HIGH
                            ? "create.price-too-high"
                            : "create.price-too-low",
                        Messages.text("median", Money.format(rec.get().median())),
                        Messages.number("factor", factor)));
          },
          orphan -> {},
          () -> player.sendMessage(s.messages(player).prefixed("general.database-error")));
      return;
    }
    confirmStep(player, snapshot, template, q.getAsInt(), unit, options, extras);
  }

  /** Zusammenfassung und Bestaetigungsmenue, Entity-Kontext. */
  private void confirmStep(
      Player player,
      ItemSnapshot snapshot,
      ItemStack template,
      int quantity,
      long unit,
      OrderOptions options,
      OrderExtras extras) {
    long total = Money.multiply(unit, quantity);
    boolean exempt = player.hasPermission("orderhub.bypass.fee");
    int feeBp = s.orders().createFeeBpFor(player::hasPermission);
    long fee = s.orders().quoteCreateFee(total, exempt, feeBp);
    player.sendMessage(
        s.messages(player)
            .prefixed(
                "create.summary",
                Messages.number("quantity", quantity),
                Messages.component("item", ItemService.nameOf(template)),
                Messages.text("unit", Money.format(unit)),
                Messages.text("total", Money.format(total)),
                Messages.text("fee", Money.format(fee))));
    String optionText =
        OptionFlags.describe(options, key -> s.messages(player).raw(OptionFlags.messageKey(key)));
    if (!optionText.isEmpty()) {
      player.sendMessage(
          s.messages(player).prefixed("create.options", Messages.text("options", optionText)));
    }
    if (!extras.isEmpty()) {
      player.sendMessage(
          s.messages(player)
              .prefixed(
                  "create.extras",
                  Messages.text("note", extras.note() == null ? "-" : extras.note()),
                  Messages.number("count", extras.suppliers().size())));
    }
    ConfirmMenu confirm =
        new ConfirmMenu(
            s.messages(player).get("menu.confirm-title"),
            icon(Material.LIME_STAINED_GLASS_PANE, s.messages(player).get("menu.confirm")),
            icon(Material.RED_STAINED_GLASS_PANE, s.messages(player).get("menu.cancel")),
            p -> submit(p, snapshot, template, quantity, unit, exempt, fee, options, feeBp, extras),
            id -> {});
    s.menus().open(player, confirm);
  }

  private ItemStack icon(Material material, net.kyori.adventure.text.Component name) {
    ItemStack stack = new ItemStack(material);
    stack.editMeta(meta -> meta.displayName(name));
    return stack;
  }

  private static OptionalInt parseQuantity(String raw) {
    if (raw == null || !raw.matches("[0-9]{1,7}")) {
      return OptionalInt.empty();
    }
    return OptionalInt.of(Integer.parseInt(raw));
  }

  private final CreateCooldown cooldown;

  /** Gibt den Cooldown-Eintrag frei, wenn der Spieler den Server verlaesst. */
  public void forget(UUID player) {
    cooldown.forget(player);
  }

  /** Zeitgesteuerte Bereinigung abgelaufener Cooldown-Eintraege. Thread-sicher. */
  public int purgeExpiredCooldowns() {
    return cooldown.purgeExpired(s.settings().get().createCooldownSeconds());
  }

  /** Belegt den Erstell-Cooldown. {@code 0}: frei, sonst die Wartezeit in Millisekunden. */
  long cooldownWait(UUID player) {
    return cooldown.tryAcquire(player, s.settings().get().createCooldownSeconds());
  }

  void releaseCooldown(UUID player) {
    cooldown.release(player);
  }

  int cooldownSize() {
    return cooldown.size();
  }

  private void submit(
      Player player,
      ItemSnapshot snapshot,
      ItemStack template,
      int quantity,
      long unit,
      boolean feeExempt,
      long shownFee,
      OrderOptions options,
      int feeBp,
      OrderExtras extras) {
    Settings settings = s.settings().get();
    long waitMillis = cooldown.tryAcquire(player.getUniqueId(), settings.createCooldownSeconds());
    if (waitMillis > 0) {
      player.sendMessage(
          s.messages(player)
              .prefixed("create.cooldown", Messages.number("seconds", (waitMillis + 999) / 1000)));
      return;
    }
    int maxOpen = s.limits().maxOpenOrders(player::hasPermission);
    UUID requestId = UUID.randomUUID();
    OrderService.CreateOrderRequest request =
        new OrderService.CreateOrderRequest(
            requestId,
            player.getUniqueId(),
            snapshot,
            unit,
            quantity,
            1,
            Duration.ofHours(settings.expiryHours()),
            false,
            categoryOf(template),
            maxOpen,
            feeExempt,
            shownFee,
            options,
            feeBp,
            extras);
    Async.supply(
        s.scheduler(),
        s.logger(),
        player,
        () -> s.orders().createOrder(request),
        result -> report(player, template, snapshot, quantity, unit, result),
        orphan -> {});
  }

  /**
   * Legt einen vorher bestaetigten Auftrag an (Async-Thread). Fuer Aufrufer, die Summe und Gebuehr
   * selbst angezeigt und bestaetigen lassen haben, zum Beispiel die Einkaufsliste.
   */
  OrderService.CreateResult createConfirmed(
      UUID owner,
      ItemSnapshot snapshot,
      ItemStack template,
      int quantity,
      long unit,
      OrderOptions options,
      int feeBp,
      boolean feeExempt,
      long shownFee,
      int maxOpenOrders) {
    return s.orders()
        .createOrder(
            new OrderService.CreateOrderRequest(
                UUID.randomUUID(),
                owner,
                snapshot,
                unit,
                quantity,
                1,
                Duration.ofHours(s.settings().get().expiryHours()),
                false,
                categoryOf(template),
                maxOpenOrders,
                feeExempt,
                shownFee,
                options,
                feeBp,
                OrderExtras.EMPTY));
  }

  /** Statistik, Ereignisse und Discord nach einem erfolgreich angelegten Auftrag. */
  void created(
      Player player,
      ItemStack template,
      ItemSnapshot snapshot,
      int quantity,
      long unit,
      OrderService.CreateResult result) {
    afterCreated(player, template, snapshot, quantity, unit, result);
  }

  private void report(
      Player player,
      ItemStack template,
      ItemSnapshot snapshot,
      int quantity,
      long unit,
      OrderService.CreateResult result) {
    var item = Messages.component("item", ItemService.nameOf(template));
    switch (result.status()) {
      case INSUFFICIENT_FUNDS,
          LIMIT_REACHED,
          DAILY_LIMIT,
          FEE_CHANGED,
          INVALID_PRICE,
          INVALID_QUANTITY,
          INVALID_AMOUNT,
          DB_UNAVAILABLE ->
          cooldown.release(player.getUniqueId());
      default -> {}
    }
    switch (result.status()) {
      case CREATED, ALREADY_CREATED -> {
        if (result.status() == OrderService.CreateStatus.CREATED && result.orderId() != null) {
          afterCreated(player, template, snapshot, quantity, unit, result);
        }
        player.sendMessage(
            s.messages(player)
                .prefixed(
                    "create.success",
                    Messages.number("id", result.orderId() == null ? 0 : result.orderId()),
                    Messages.number("quantity", quantity),
                    item,
                    Messages.text("total", Money.format(result.escrow()))));
      }
      case INSUFFICIENT_FUNDS ->
          player.sendMessage(
              s.messages(player)
                  .prefixed(
                      "create.insufficient-funds",
                      Messages.text("total", Money.format(result.escrow() + result.fee())),
                      Messages.text("balance", "-")));
      case LIMIT_REACHED ->
          player.sendMessage(
              s.messages(player)
                  .prefixed(
                      "create.limit-reached",
                      Messages.number("count", 0),
                      Messages.number("limit", s.limits().maxOpenOrders(player::hasPermission))));
      case DAILY_LIMIT ->
          player.sendMessage(
              s.messages(player)
                  .prefixed(
                      "create.daily-limit", Messages.number("limit", s.limits().daily().orders())));
      case FEE_CHANGED ->
          player.sendMessage(
              s.messages(player)
                  .prefixed(
                      "create.fee-changed", Messages.text("fee", Money.format(result.fee()))));
      case INVALID_PRICE, INVALID_QUANTITY, INVALID_AMOUNT ->
          player.sendMessage(
              s.messages(player).prefixed("general.invalid-amount", Messages.text("input", "")));
      case DB_UNAVAILABLE, FAILED_NEEDS_REVIEW, ECONOMY_UNCERTAIN ->
          player.sendMessage(s.messages(player).prefixed("general.database-error"));
      default -> player.sendMessage(s.messages(player).prefixed("general.busy"));
    }
  }

  /** Statistik, Preisalarme und Discord nach erfolgreicher Erstellung (asynchron). */
  private void afterCreated(
      Player player,
      ItemStack template,
      ItemSnapshot snapshot,
      int quantity,
      long unit,
      OrderService.CreateResult result) {
    long orderId = result.orderId();
    UUID owner = player.getUniqueId();
    s.scheduler()
        .runAsync(() -> {
          try {
            dev.orderhub.integration.Events.fire(
                new dev.orderhub.api.event.OrderCreateEvent(
                    orderId, owner, snapshot.itemKey(), quantity, unit));
            if (result.journalId() != null) {
              dev.orderhub.integration.Events.fire(
                  new dev.orderhub.api.event.TransactionStateChangeEvent(
                      result.journalId(), "ESCROW_CREATE", "COMMITTED", result.escrow()));
            }
            List<UUID> notified =
                s.insights().orderCreated(orderId, owner, snapshot.itemKey(), unit, quantity);
            for (UUID target : notified) {
              Player online = org.bukkit.Bukkit.getPlayer(target);
              if (online != null) {
                s.scheduler()
                    .tryRunOn(
                        online,
                        () ->
                            online.sendMessage(
                                s.messages(online)
                                    .prefixed(
                                        "notify.price-alert",
                                        Messages.number("quantity", quantity),
                                        Messages.component("item", ItemService.nameOf(template)),
                                        Messages.text("unit", Money.format(unit)),
                                        Messages.number("id", orderId))));
              }
            }
          } catch (RuntimeException e) {
            s.logger().log(java.util.logging.Level.WARNING, "insights after create failed", e);
          }
        });
  }

  /** Grobe Kategorie fuer Filter, abgeleitet vom Material-Namen. */
  static String categoryOf(ItemStack stack) {
    return dev.orderhub.item.Categorizer.of(stack.getType().getKey().toString());
  }

  /** Fuer Tests: Liste der erlaubten Kategorien. */
  static List<String> categories() {
    return dev.orderhub.item.Categorizer.ALL;
  }
}
