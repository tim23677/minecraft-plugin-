package dev.orderhub.flow;

import dev.orderhub.bootstrap.Messages;
import dev.orderhub.domain.ItemSnapshot;
import dev.orderhub.domain.SellOffer;
import dev.orderhub.gui.Button;
import dev.orderhub.gui.ConfirmMenu;
import dev.orderhub.gui.DeliveryMenu;
import dev.orderhub.gui.PagedMenu;
import dev.orderhub.item.ItemCodecException;
import dev.orderhub.item.PreparedTemplate;
import dev.orderhub.item.Tolerance;
import dev.orderhub.item.ValidationResult;
import dev.orderhub.money.Money;
import dev.orderhub.tx.OfferEngine;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;

/**
 * Verkaufsangebote fuer Spieler: einstellen (Items in ein Menue legen, wie bei der Lieferung),
 * Markt der Angebote, kaufen, eigene Angebote stornieren. Alles Geld und alle Items laufen ueber
 * die {@link OfferEngine}, dieser Ablauf macht nur Menues, Eingaben und Meldungen. Die Reihenfolge
 * beim Einstellen ist die der Lieferung: einfrieren, vorbereiten, "Items entnommen" bestaetigen,
 * Items aus dem Menue nehmen, festschreiben. Ist der Ausgang unklar, entscheidet das Journal und
 * nie dieser Ablauf allein, damit nichts doppelt entsteht.
 */
public final class OfferFlow {

  private static final int LIST_LIMIT = 200;
  private static final int CLOSE_ATTEMPTS = 6;

  private final Services s;
  private final OfferEngine engine;
  private final DeliveryFlow items;
  private final List<Integer> inputSlots;

  public OfferFlow(
      Services services, OfferEngine engine, DeliveryFlow items, List<Integer> inputSlots) {
    this.s = services;
    this.engine = engine;
    this.items = items;
    this.inputSlots = List.copyOf(inputSlots);
  }

  private ItemStack named(Material material, Component name, List<Component> lore) {
    ItemStack stack = new ItemStack(material);
    stack.editMeta(meta -> {
      meta.displayName(name);
      if (!lore.isEmpty()) {
        meta.lore(lore);
      }
    });
    return stack;
  }

  // ------------------------------------------------------------------ Einstellen

  /** {@code /order offer <menge> <preis>} mit dem Item in der Hand. */
  public void create(Player player, String qtyRaw, String priceRaw) {
    if (qtyRaw == null || !qtyRaw.matches("[0-9]{1,7}")) {
      player.sendMessage(
          s.messages(player)
              .prefixed("general.invalid-number", Messages.text("input", String.valueOf(qtyRaw))));
      return;
    }
    final long unit;
    try {
      unit = Money.parse(priceRaw);
    } catch (NumberFormatException e) {
      player.sendMessage(
          s.messages(player).prefixed("general.invalid-amount", Messages.text("input", priceRaw)));
      return;
    }
    int quantity = Integer.parseInt(qtyRaw);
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
    Optional<PreparedTemplate> prepared = s.matcher().prepare(snapshot);
    if (prepared.isEmpty()) {
      player.sendMessage(s.messages(player).prefixed("general.database-error"));
      return;
    }
    PreparedTemplate tpl = prepared.get();
    ItemStack template = hand.clone();
    template.setAmount(1);
    DeliveryMenu[] holder = new DeliveryMenu[1];
    DeliveryMenu menu =
        new DeliveryMenu(
            s.messages(player).get("offer.menu-title"),
            inputSlots,
            stack -> s.matcher().matches(stack, tpl, Tolerance.EXACT),
            () -> info(player, template, tpl, holder[0], quantity, unit),
            named(
                Material.LIME_STAINED_GLASS_PANE,
                s.messages(player).get("offer.menu-confirm"),
                List.of()),
            named(
                Material.RED_STAINED_GLASS_PANE, s.messages(player).get("menu.cancel"), List.of()),
            m -> confirmCreate(player, m, snapshot, template, quantity, unit),
            p -> p.closeInventory());
    holder[0] = menu;
    menu.template(tpl);
    menu.tolerance(Tolerance.EXACT);
    s.menus().open(player, menu);
    prefill(player, menu, tpl, quantity);
  }

  private ItemStack info(
      Player viewer,
      ItemStack template,
      PreparedTemplate tpl,
      DeliveryMenu menu,
      int wanted,
      long unit) {
    int inMenu = menu == null ? 0 : count(menu.inputContents(), tpl);
    int offered = Math.min(inMenu, wanted);
    ItemStack icon = template.clone();
    icon.setAmount(1);
    icon.editMeta(meta -> {
      meta.displayName(s.messages(viewer).get("offer.info-name"));
      meta.lore(
          List.of(
              s.messages(viewer).get("offer.info-unit", Messages.text("unit", Money.format(unit))),
              s.messages(viewer)
                  .get(
                      "offer.info-quantity",
                      Messages.number("quantity", offered),
                      Messages.number("wanted", wanted)),
              s.messages(viewer)
                  .get(
                      "offer.info-value",
                      Messages.text("value", Money.format(Money.multiply(unit, offered))))));
    });
    return icon;
  }

  private int count(List<ItemStack> stacks, PreparedTemplate tpl) {
    int total = 0;
    for (ItemStack stack : stacks) {
      if (s.matcher().matches(stack, tpl, Tolerance.EXACT)) {
        total += stack.getAmount();
      }
    }
    return total;
  }

  /** Verschiebt passende Items aus dem Inventar in die Eingabeslots. Entity-Kontext. */
  private void prefill(Player player, DeliveryMenu menu, PreparedTemplate tpl, int quantity) {
    var inventory = player.getInventory();
    ItemStack[] contents = java.util.Objects.requireNonNull(inventory.getStorageContents());
    int need = quantity;
    int slotIndex = 0;
    for (int i = 0; i < contents.length && need > 0 && slotIndex < inputSlots.size(); i++) {
      ItemStack stack = contents[i];
      if (stack == null || stack.isEmpty() || !s.matcher().matches(stack, tpl, Tolerance.EXACT)) {
        continue;
      }
      int take = Math.min(need, stack.getAmount());
      ItemStack moved = stack.clone();
      moved.setAmount(take);
      // Erst ins Menue legen, dann aus dem Inventar nehmen: bricht etwas ab, geht nichts verloren.
      menu.getInventory().setItem(inputSlots.get(slotIndex++), moved);
      if (take == stack.getAmount()) {
        inventory.setItem(i, null);
      } else {
        ItemStack rest = stack.clone();
        rest.setAmount(stack.getAmount() - take);
        inventory.setItem(i, rest);
      }
      need -= take;
    }
    menu.refresh();
  }

  private record Step(
      OfferEngine.PrepareResult prepared, OfferEngine.ConfirmResult confirmed, boolean stored) {}

  private void confirmCreate(
      Player player,
      DeliveryMenu menu,
      ItemSnapshot snapshot,
      ItemStack template,
      int wanted,
      long unit) {
    menu.freeze(); // ab jetzt gehoeren die Items im Menue diesem Ablauf
    int inMenu = count(menu.inputContents(), menu.template());
    int quantity = Math.min(inMenu, wanted);
    if (quantity <= 0) {
      player.sendMessage(s.messages(player).prefixed("offer.nothing"));
      items.giveAll(player, menu.takeInputs());
      player.closeInventory();
      return;
    }
    UUID seller = player.getUniqueId();
    String nonce = UUID.randomUUID().toString();
    String category = CreateFlow.categoryOf(template);
    Async.supply(
        s.scheduler(),
        s.logger(),
        player,
        () -> {
          var prepared =
              engine.prepareCreate(
                  new OfferEngine.CreateRequest(
                      seller, snapshot, quantity, unit, nonce, inMenu, category));
          if (!prepared.ok()) {
            return new Step(prepared, null, false);
          }
          var confirmed = engine.confirmItemsRemoved(prepared.journalId());
          if (confirmed != OfferEngine.ConfirmResult.CONFIRMED
              && confirmed != OfferEngine.ConfirmResult.ALREADY_CONFIRMED) {
            var aborted = engine.abortCreate(prepared.journalId());
            return new Step(null, null, aborted != OfferEngine.AbortResult.ABORTED);
          }
          return new Step(prepared, confirmed, false);
        },
        step -> afterPrepare(player, menu, template, quantity, unit, step),
        step -> finishWithoutPlayer(seller, menu, quantity, step),
        () -> outcomeUnknown(player, menu, seller, nonce, 1));
  }

  private static boolean usable(Step step) {
    return step.prepared() != null && step.prepared().ok() && step.confirmed() != null;
  }

  private String failureKey(Step step) {
    if (step.prepared() == null) {
      return "general.busy";
    }
    return switch (step.prepared().status()) {
      case LIMIT_REACHED -> "offer.limit";
      case DISABLED -> "offer.disabled";
      case INVALID_PRICE -> "general.invalid-amount";
      case INVALID_QUANTITY -> "general.invalid-number";
      default -> "general.busy";
    };
  }

  private void afterPrepare(
      Player player, DeliveryMenu menu, ItemStack template, int quantity, long unit, Step step) {
    if (!usable(step)) {
      player.sendMessage(
          s.messages(player)
              .prefixed(
                  failureKey(step),
                  Messages.number("max", s.rates().get().offers().maxOpen()),
                  Messages.text("input", "")));
      if (step.stored()) {
        menu.takeInputs(); // liegen schon als Rueckgabe in der Datenbank
        player.closeInventory();
        new ParcelFlow(s, ParcelFlow.Kind.RETURN).claimAll(player);
        return;
      }
      items.giveAll(player, menu.takeInputs());
      player.closeInventory();
      return;
    }
    int surplus = drainSurplus(menu, quantity);
    if (surplus < 0) {
      s.logger()
          .severe(
              "offer "
                  + step.prepared().journalId()
                  + ": menu held fewer items than prepared; left to recovery");
      player.closeInventory();
      return;
    }
    s.scheduler()
        .runAsync(() -> {
          OfferEngine.CommitResult result = commitSafely(step.prepared().journalId());
          s.scheduler()
              .tryRunOn(
                  player, () -> afterCommit(player, template, quantity, unit, surplus, result));
        });
  }

  /** Nimmt alle Items aus dem Menue. Liefert den Ueberschuss, oder -1, wenn zu wenig drin ist. */
  private int drainSurplus(DeliveryMenu menu, int quantity) {
    int total = 0;
    for (ItemStack stack : menu.takeInputs()) {
      if (s.matcher().matches(stack, menu.template(), Tolerance.EXACT)) {
        total += stack.getAmount();
      }
    }
    return total < quantity ? -1 : total - quantity;
  }

  private OfferEngine.CommitResult commitSafely(UUID journal) {
    try {
      return engine.commitCreate(journal);
    } catch (RuntimeException e) {
      s.logger().log(java.util.logging.Level.SEVERE, "offer commit outcome unknown " + journal, e);
      return null; // Ausgang unklar: die Recovery entscheidet
    }
  }

  private void afterCommit(
      Player player,
      ItemStack template,
      int quantity,
      long unit,
      int surplus,
      OfferEngine.CommitResult result) {
    player.closeInventory();
    if (result == null) {
      player.sendMessage(s.messages(player).prefixed("delivery.processing"));
      return;
    }
    switch (result.status()) {
      case COMMITTED, ALREADY_COMMITTED -> {
        long id = result.offer() == null ? 0 : result.offer().id();
        player.sendMessage(
            s.messages(player)
                .prefixed(
                    "offer.created",
                    Messages.number("id", id),
                    Messages.number("quantity", quantity),
                    Messages.component("item", ItemService.nameOf(template)),
                    Messages.text("unit", Money.format(unit))));
        if (surplus > 0) {
          new ParcelFlow(s, ParcelFlow.Kind.RETURN).claimAll(player);
        }
      }
      case ALREADY_FAILED -> {
        player.sendMessage(s.messages(player).prefixed("delivery.returned"));
        new ParcelFlow(s, ParcelFlow.Kind.RETURN).claimAll(player);
      }
      default -> player.sendMessage(s.messages(player).prefixed("delivery.processing"));
    }
  }

  /** Spieler nicht mehr erreichbar (Async-Thread): der Ablauf endet ohne ihn. */
  private void finishWithoutPlayer(UUID seller, DeliveryMenu menu, int quantity, Step step) {
    if (!usable(step)) {
      if (step.stored()) {
        menu.takeInputs();
        return;
      }
      for (ItemStack stack : menu.takeInputs()) {
        ItemStack template = stack.clone();
        template.setAmount(1);
        items.queueReturn(seller, template, stack.getAmount());
      }
      return;
    }
    if (drainSurplus(menu, quantity) < 0) {
      s.logger()
          .severe(
              "offer "
                  + step.prepared().journalId()
                  + ": menu held fewer items than prepared; left to recovery");
      return;
    }
    commitSafely(step.prepared().journalId());
  }

  /** prepare endete mit einer Ausnahme: nur wenn das Journal den Versuch nicht kennt, zurueck. */
  private void outcomeUnknown(
      Player player, DeliveryMenu menu, UUID seller, String nonce, int attempt) {
    if (attempt == 1) {
      player.sendMessage(s.messages(player).prefixed("general.database-error"));
    }
    s.scheduler()
        .runAsync(() -> {
          OfferEngine.AttemptStatus status;
          try {
            status = engine.closeAttempt(seller, nonce);
          } catch (RuntimeException e) {
            if (attempt >= CLOSE_ATTEMPTS) {
              s.logger()
                  .log(
                      java.util.logging.Level.SEVERE,
                      "offer attempt "
                          + nonce
                          + " of "
                          + seller
                          + " could not be closed; items stay"
                          + " unreturned (manual compensation)",
                      e);
              return;
            }
            s.scheduler()
                .runLater(() -> outcomeUnknown(player, menu, seller, nonce, attempt + 1), 100);
            return;
          }
          boolean direct = status == OfferEngine.AttemptStatus.NEVER_PREPARED;
          boolean handled =
              s.scheduler()
                  .tryRunOn(
                      player,
                      () -> {
                        if (direct) {
                          items.giveAll(player, menu.takeInputs());
                        }
                        player.closeInventory();
                      });
          if (!handled && direct) {
            for (ItemStack stack : menu.takeInputs()) {
              ItemStack template = stack.clone();
              template.setAmount(1);
              items.queueReturn(seller, template, stack.getAmount());
            }
          }
        });
  }

  // ------------------------------------------------------------------ Markt und Kaufen

  private ItemStack offerIcon(Player viewer, SellOffer o, boolean mine) {
    ItemStack icon =
        ItemService.decode(s.codec(), o.item()).orElseGet(() -> new ItemStack(Material.BARRIER));
    icon.setAmount(1);
    String seller = Bukkit.getOfflinePlayer(o.seller()).getName();
    icon.editMeta(meta -> {
      List<Component> lore = new ArrayList<>();
      lore.add(
          s.messages(viewer)
              .get("offer.lore-price", Messages.text("unit", Money.format(o.unitPrice()))));
      lore.add(
          s.messages(viewer)
              .get(
                  "offer.lore-left",
                  Messages.number("left", o.quantityLeft()),
                  Messages.number("total", o.quantityTotal())));
      if (!mine) {
        lore.add(
            s.messages(viewer)
                .get("offer.lore-seller", Messages.text("seller", seller == null ? "?" : seller)));
      }
      lore.add(s.messages(viewer).get("offer.lore-id", Messages.number("id", o.id())));
      lore.add(s.messages(viewer).get(mine ? "offer.lore-cancel" : "offer.lore-buy"));
      meta.lore(lore);
    });
    return icon;
  }

  /** {@code /order offers [text]}: offene Angebote, guenstigste zuerst. */
  public void market(Player player, String text) {
    Async.supply(
        s.scheduler(),
        s.logger(),
        player,
        () -> s.storage().transact(uow -> uow.offers().search(text, 0, LIST_LIMIT)).join(),
        offers -> showList(player, offers, false),
        orphan -> {},
        () -> player.sendMessage(s.messages(player).prefixed("general.database-error")));
  }

  /** {@code /order offer mine}: eigene offene Angebote, Klick storniert (mit Bestaetigung). */
  public void mine(Player player) {
    UUID id = player.getUniqueId();
    Async.supply(
        s.scheduler(),
        s.logger(),
        player,
        () -> s.storage().transact(uow -> uow.offers().listBySeller(id, LIST_LIMIT)).join(),
        offers -> showList(player, offers, true),
        orphan -> {},
        () -> player.sendMessage(s.messages(player).prefixed("general.database-error")));
  }

  private void showList(Player player, List<SellOffer> offers, boolean mine) {
    if (offers.isEmpty()) {
      player.sendMessage(
          s.messages(player).prefixed(mine ? "offer.mine-empty" : "offer.market-empty"));
      return;
    }
    List<Integer> slots = new ArrayList<>();
    for (int i = 0; i < 45; i++) {
      slots.add(i);
    }
    PagedMenu<SellOffer> menu =
        new PagedMenu<>(
            s.messages(player).get(mine ? "offer.mine-title" : "offer.market-title"),
            6,
            slots,
            45,
            53,
            named(Material.ARROW, s.messages(player).get("menu.previous"), List.of()),
            named(Material.ARROW, s.messages(player).get("menu.next"), List.of()),
            o ->
                Button.of(
                    offerIcon(player, o, mine),
                    ctx -> {
                      ctx.player().closeInventory();
                      if (mine) {
                        confirmCancel(ctx.player(), o);
                      } else {
                        confirmBuy(ctx.player(), o, o.quantityLeft());
                      }
                    }));
    menu.setItems(offers);
    s.menus().open(player, menu);
  }

  /** {@code /order buy <id> [menge]}: laedt das Angebot und fragt nach. */
  public void buy(Player player, long offerId, int quantity) {
    Async.supply(
        s.scheduler(),
        s.logger(),
        player,
        () -> s.storage().transact(uow -> uow.offers().find(offerId)).join(),
        found -> {
          if (found.isEmpty() || !found.get().status().isOpen()) {
            player.sendMessage(
                s.messages(player).prefixed("offer.not-found", Messages.number("id", offerId)));
            return;
          }
          confirmBuy(player, found.get(), quantity < 0 ? found.get().quantityLeft() : quantity);
        },
        orphan -> {},
        () -> player.sendMessage(s.messages(player).prefixed("general.database-error")));
  }

  private void confirmBuy(Player player, SellOffer offer, int quantity) {
    if (offer.seller().equals(player.getUniqueId())) {
      player.sendMessage(s.messages(player).prefixed("offer.own"));
      return;
    }
    if (quantity < 1 || quantity > offer.quantityLeft()) {
      player.sendMessage(
          s.messages(player)
              .prefixed("offer.not-enough", Messages.number("left", offer.quantityLeft())));
      return;
    }
    long total;
    try {
      total = Money.multiply(offer.unitPrice(), quantity);
    } catch (ArithmeticException e) {
      player.sendMessage(
          s.messages(player).prefixed("general.invalid-amount", Messages.text("input", "")));
      return;
    }
    ItemStack icon =
        ItemService.decode(s.codec(), offer.item())
            .orElseGet(() -> new ItemStack(Material.BARRIER));
    player.sendMessage(
        s.messages(player)
            .prefixed(
                "offer.buy-summary",
                Messages.number("quantity", quantity),
                Messages.component("item", ItemService.nameOf(icon)),
                Messages.text("unit", Money.format(offer.unitPrice())),
                Messages.text("total", Money.format(total))));
    ConfirmMenu confirm =
        new ConfirmMenu(
            s.messages(player).get("offer.buy-title", Messages.number("id", offer.id())),
            named(
                Material.LIME_STAINED_GLASS_PANE,
                s.messages(player).get("menu.confirm"),
                List.of()),
            named(
                Material.RED_STAINED_GLASS_PANE, s.messages(player).get("menu.cancel"), List.of()),
            p -> doBuy(p, offer, quantity, icon),
            id -> {});
    s.menus().open(player, confirm);
  }

  private void doBuy(Player player, SellOffer offer, int quantity, ItemStack icon) {
    UUID buyer = player.getUniqueId();
    boolean exempt = false; // keine Steuerbefreiung fuer Verkaeufe
    String nonce = UUID.randomUUID().toString();
    Async.supply(
        s.scheduler(),
        s.logger(),
        player,
        () ->
            engine.buy(
                new OfferEngine.BuyRequest(
                    offer.id(), buyer, quantity, nonce, offer.unitPrice(), exempt)),
        result -> {
          reportBuy(player, offer, quantity, icon, result);
        },
        orphan -> {},
        () -> player.sendMessage(s.messages(player).prefixed("general.database-error")));
  }

  private void reportBuy(
      Player player, SellOffer offer, int quantity, ItemStack icon, OfferEngine.BuyResult r) {
    var item = Messages.component("item", ItemService.nameOf(icon));
    switch (r.status()) {
      case BOUGHT, ALREADY_BOUGHT -> {
        player.sendMessage(
            s.messages(player)
                .prefixed(
                    "offer.bought",
                    Messages.number("quantity", quantity),
                    item,
                    Messages.text("total", Money.format(r.gross()))));
        if (r.status() == OfferEngine.BuyStatus.BOUGHT) {
          afterBought(offer, icon, quantity, r);
        }
      }
      case NOT_FOUND, NOT_ACTIVE ->
          player.sendMessage(
              s.messages(player).prefixed("offer.not-found", Messages.number("id", offer.id())));
      case OWN_OFFER -> player.sendMessage(s.messages(player).prefixed("offer.own"));
      case NOT_ENOUGH_LEFT ->
          player.sendMessage(
              s.messages(player)
                  .prefixed(
                      "offer.not-enough",
                      Messages.number("left", r.offer() == null ? 0 : r.offer().quantityLeft())));
      case PRICE_CHANGED ->
          player.sendMessage(
              s.messages(player)
                  .prefixed(
                      "offer.price-changed",
                      Messages.text(
                          "unit", Money.format(r.offer() == null ? 0 : r.offer().unitPrice()))));
      case INSUFFICIENT_FUNDS ->
          player.sendMessage(
              s.messages(player)
                  .prefixed("offer.insufficient", Messages.text("total", Money.format(r.gross()))));
      case GONE_REFUND_QUEUED -> player.sendMessage(s.messages(player).prefixed("offer.refunded"));
      case INVALID_QUANTITY ->
          player.sendMessage(
              s.messages(player).prefixed("general.invalid-number", Messages.text("input", "")));
      case ECONOMY_UNCERTAIN, FAILED_NEEDS_REVIEW, DB_UNAVAILABLE ->
          player.sendMessage(s.messages(player).prefixed("general.database-error"));
      default -> player.sendMessage(s.messages(player).prefixed("general.busy"));
    }
  }

  /** Nach einem Kauf, Async-Thread: Auszahlung anstossen, Verkaeufer benachrichtigen. */
  private void afterBought(SellOffer offer, ItemStack icon, int quantity, OfferEngine.BuyResult r) {
    s.scheduler()
        .runAsync(() -> {
          try {
            s.payouts().runOnce(10);
          } catch (RuntimeException e) {
            s.logger().log(java.util.logging.Level.WARNING, "payout kick failed", e);
          }
          Player seller = Bukkit.getPlayer(offer.seller());
          if (seller != null) {
            s.scheduler()
                .tryRunOn(
                    seller,
                    () ->
                        seller.sendMessage(
                            s.messages(seller)
                                .prefixed(
                                    "offer.sold-notify",
                                    Messages.number("id", offer.id()),
                                    Messages.number("quantity", quantity),
                                    Messages.component("item", ItemService.nameOf(icon)),
                                    Messages.text("net", Money.format(r.net())))));
          }
        });
  }

  // ------------------------------------------------------------------ Stornieren

  /** {@code /order offer cancel <id>}. */
  public void cancel(Player player, long offerId) {
    Async.supply(
        s.scheduler(),
        s.logger(),
        player,
        () -> s.storage().transact(uow -> uow.offers().find(offerId)).join(),
        found -> {
          if (found.isEmpty() || !found.get().status().isOpen()) {
            player.sendMessage(
                s.messages(player).prefixed("offer.not-found", Messages.number("id", offerId)));
          } else if (!found.get().seller().equals(player.getUniqueId())) {
            player.sendMessage(s.messages(player).prefixed("offer.not-yours"));
          } else {
            confirmCancel(player, found.get());
          }
        },
        orphan -> {},
        () -> player.sendMessage(s.messages(player).prefixed("general.database-error")));
  }

  private void confirmCancel(Player player, SellOffer offer) {
    ConfirmMenu confirm =
        new ConfirmMenu(
            s.messages(player).get("offer.cancel-title", Messages.number("id", offer.id())),
            named(
                Material.LIME_STAINED_GLASS_PANE,
                s.messages(player).get("menu.confirm"),
                List.of()),
            named(
                Material.RED_STAINED_GLASS_PANE, s.messages(player).get("menu.cancel"), List.of()),
            p -> doCancel(p, offer.id()),
            id -> {});
    s.menus().open(player, confirm);
  }

  private void doCancel(Player player, long offerId) {
    UUID id = player.getUniqueId();
    String actor = player.getName();
    Async.supply(
        s.scheduler(),
        s.logger(),
        player,
        () -> engine.cancel(offerId, actor, id, false, null),
        r -> {
          switch (r.status()) {
            case CANCELLED -> {
              player.sendMessage(
                  s.messages(player)
                      .prefixed(
                          "offer.cancelled",
                          Messages.number("id", offerId),
                          Messages.number("returned", r.returned())));
              new ParcelFlow(s, ParcelFlow.Kind.RETURN).claimAll(player);
            }
            case NOT_OWNER -> player.sendMessage(s.messages(player).prefixed("offer.not-yours"));
            default ->
                player.sendMessage(
                    s.messages(player).prefixed("offer.not-found", Messages.number("id", offerId)));
          }
        },
        orphan -> {},
        () -> player.sendMessage(s.messages(player).prefixed("general.database-error")));
  }

  /** Benachrichtigung ueber ein abgelaufenes Angebot (Async-Thread). */
  public void noteExpired(long offerId) {
    Optional<SellOffer> offer = s.storage().transact(uow -> uow.offers().find(offerId)).join();
    if (offer.isEmpty()) {
      return;
    }
    Player seller = Bukkit.getPlayer(offer.get().seller());
    if (seller == null) {
      return;
    }
    s.scheduler()
        .tryRunOn(
            seller,
            () ->
                seller.sendMessage(
                    s.messages(seller)
                        .prefixed(
                            "offer.expired",
                            Messages.number("id", offerId),
                            Messages.number("returned", offer.get().quantityLeft()))));
  }
}
