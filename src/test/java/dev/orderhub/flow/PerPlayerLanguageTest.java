package dev.orderhub.flow;

import static org.assertj.core.api.Assertions.assertThat;

import dev.orderhub.bootstrap.Messages;
import java.util.Locale;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.inventory.ItemStack;
import org.junit.jupiter.api.Test;

/** Sprache je Spieler nach Client-Sprache: nur wenn eingeschaltet, sonst Serversprache. */
class PerPlayerLanguageTest extends FlowTestBase {

  private String send(java.util.function.Function<Messages, net.kyori.adventure.text.Component> f) {
    supplier.sendMessage(f.apply(services.messages(supplier)));
    net.kyori.adventure.text.Component sent = supplier.nextComponentMessage();
    assertThat(sent).isNotNull();
    return PlainTextComponentSerializer.plainText().serialize(sent);
  }

  @Test
  void offByDefaultEveryoneGetsTheServerLanguage() {
    supplier.setLocale(Locale.GERMAN);

    assertThat(send(m -> m.prefixed("general.busy"))).contains("The system is busy");
  }

  @Test
  void whenOnAPlayerGetsTheLanguageOfTheClient() {
    services.messages().perPlayer(true, dir, getClass().getClassLoader());
    supplier.setLocale(Locale.GERMAN);

    assertThat(send(m -> m.prefixed("general.busy"))).doesNotContain("The system is busy");
  }

  @Test
  void anUnknownClientLanguageFallsBackToTheServerLanguage() {
    services.messages().perPlayer(true, dir, getClass().getClassLoader());
    supplier.setLocale(Locale.JAPANESE);

    assertThat(send(m -> m.prefixed("general.busy"))).contains("The system is busy");
  }

  @Test
  void turningItOffAgainRestoresTheServerLanguage() {
    services.messages().perPlayer(true, dir, getClass().getClassLoader());
    services.messages().perPlayer(false, dir, getClass().getClassLoader());
    supplier.setLocale(Locale.GERMAN);

    assertThat(send(m -> m.prefixed("general.busy"))).contains("The system is busy");
  }

  @Test
  void clientLocalesMapToTheBundledFiles() {
    assertThat(Messages.languageFor(Locale.forLanguageTag("de-DE"))).isEqualTo("de");
    assertThat(Messages.languageFor(Locale.forLanguageTag("pt-PT"))).isEqualTo("pt-br");
    assertThat(Messages.languageFor(Locale.forLanguageTag("pt-BR"))).isEqualTo("pt-br");
    assertThat(Messages.languageFor(Locale.forLanguageTag("zh-TW"))).isEqualTo("zh-cn");
    assertThat(Messages.languageFor(Locale.forLanguageTag("en-GB"))).isEqualTo("en");
    assertThat(Messages.languageFor(Locale.forLanguageTag("ja-JP"))).isNull();
  }

  @Test
  void menuTitlesAndButtonsFollowTheClientLanguageToo() {
    services.messages().perPlayer(true, dir, getClass().getClassLoader());
    supplier.setLocale(Locale.GERMAN);
    supplier.getInventory().setItemInMainHand(new ItemStack(org.bukkit.Material.DIAMOND));
    ChatInput chat = new ChatInput(scheduler, () -> "cancel", nanos::incrementAndGet);

    new CreateMenu(services, chat, new CreateFlow(services, chat)).open(supplier);

    String title =
        PlainTextComponentSerializer.plainText().serialize(supplier.getOpenInventory().title());
    assertThat(title).isEqualTo("Neuer Auftrag");
    ItemStack createButton = top().getItem(CreateMenu.CREATE);
    assertThat(createButton).isNotNull();
    net.kyori.adventure.text.Component name = createButton.getItemMeta().displayName();
    assertThat(name).isNotNull();
    assertThat(PlainTextComponentSerializer.plainText().serialize(name))
        .isEqualTo("Auftrag erstellen");
  }
}
