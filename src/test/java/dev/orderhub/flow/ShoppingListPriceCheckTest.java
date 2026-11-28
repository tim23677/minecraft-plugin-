package dev.orderhub.flow;

import static org.assertj.core.api.Assertions.assertThat;

import dev.orderhub.bootstrap.Settings;
import dev.orderhub.discord.DiscordService;
import dev.orderhub.gui.ConfirmMenu;
import dev.orderhub.service.InsightsService;
import dev.orderhub.storage.DataSourceFactory;
import dev.orderhub.storage.Dialect;
import dev.orderhub.storage.JdbcStorage;
import dev.orderhub.storage.StorageConfig;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Logger;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Material;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Die Einkaufsliste umgeht weder die Preisplausibilitaet noch den Erstell-Cooldown. */
class ShoppingListPriceCheckTest extends FlowTestBase {

  private JdbcStorage insightStorage;
  private ShoppingList list;

  @BeforeEach
  void setUp() throws Exception {
    insightStorage =
        JdbcStorage.open(
            DataSourceFactory.sqlite(dir.resolve("check.db")),
            Dialect.SQLITE,
            StorageConfig.defaults("test"));
    DiscordService discord =
        new DiscordService(
            insightStorage,
            () -> new DiscordService.Config(false, "OrderHub", Set.of(), 1_000_000),
            Logger.getLogger("test"));
    InsightsService insights = new InsightsService(insightStorage, discord, () -> 60, () -> 3);
    YamlConfiguration yaml = new YamlConfiguration();
    try (var in = getClass().getClassLoader().getResourceAsStream("config.yml")) {
      yaml.load(new InputStreamReader(in, StandardCharsets.UTF_8));
    }
    yaml.set("anti-exploit.price-deviation-factor", 5);
    Settings strict = Settings.from(yaml);
    Services base = services;
    Services withCheck =
        new Services(
            base.logger(),
            base.storage(),
            base.scheduler(),
            base.messages(),
            () -> strict,
            base.rates(),
            base.orders(),
            base.delivery(),
            base.claims(),
            base.returns(),
            base.payouts(),
            base.codec(),
            base.matcher(),
            base.menus(),
            insights,
            base.discord());
    ChatInput chat = new ChatInput(scheduler, () -> "cancel", nanos::incrementAndGet);
    list = new ShoppingList(withCheck, new CreateFlow(withCheck, chat));
    h.economy.setBalance(supplier.getUniqueId(), 100_000_000);
    supplier.getInventory().setItemInMainHand(new ItemStack(Material.DIAMOND, 1));
  }

  @AfterEach
  void close() {
    insightStorage.close();
  }

  private void trades(int n, long price) {
    long now = System.currentTimeMillis();
    for (int i = 0; i < n; i++) {
      insightStorage
          .transact(uow ->
              uow.insights().recordTrade(UUID.randomUUID(), 1, "minecraft:diamond", price, 1, now))
          .join();
    }
  }

  private String messages() {
    StringBuilder out = new StringBuilder();
    net.kyori.adventure.text.Component c;
    while ((c = supplier.nextComponentMessage()) != null) {
      out.append(PlainTextComponentSerializer.plainText().serialize(c)).append('\n');
    }
    return out.toString();
  }

  private void submit() {
    list.handle(supplier, new String[] {"list", "submit"});
    click(ConfirmMenu.CONFIRM_SLOT);
  }

  @Test
  void anImplausiblePriceOnTheListCreatesNothingAndKeepsTheEntry() {
    trades(6, 1_000); // Median 10,00
    list.handle(supplier, new String[] {"list", "add", "1", "100"}); // das Zehnfache
    messages();

    submit();

    assertThat(h.storage.snapshot().orders()).isEmpty();
    assertThat(h.economy.mutationCount()).isZero();
    assertThat(messages()).contains("PRICE_TOO_HIGH");
    assertThat(list.size(supplier.getUniqueId())).isEqualTo(1);
  }

  @Test
  void aReasonablePricePassesTheCheck() {
    trades(6, 1_000);
    list.handle(supplier, new String[] {"list", "add", "1", "20"});

    submit();

    assertThat(h.storage.snapshot().orders()).hasSize(1);
  }

  @Test
  void thePermissionToBypassTheCheckIsRespected() {
    trades(6, 1_000);
    supplier.addAttachment(plugin, "orderhub.bypass.price-check", true);
    list.handle(supplier, new String[] {"list", "add", "1", "100"});

    submit();

    assertThat(h.storage.snapshot().orders()).hasSize(1);
  }

  @Test
  void aFailedListGivesTheCooldownBack() {
    trades(6, 1_000);
    list.handle(supplier, new String[] {"list", "add", "1", "100"});
    submit();
    list.handle(supplier, new String[] {"list", "clear"});
    list.handle(supplier, new String[] {"list", "add", "1", "20"});
    messages();

    submit();

    assertThat(h.storage.snapshot().orders()).hasSize(1);
  }
}
