package dev.orderhub.bootstrap;

import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Spielertexte aus {@code messages_<sprache>.yml} (MiniMessage). Reihenfolge der Suche: Datei im
 * Plugin-Ordner, mitgelieferte Datei derselben Sprache, mitgelieferte englische Datei, der
 * Schluessel selbst. Der Wechsel beim Reload ist atomar ueber den Austausch des unveraenderlichen
 * Schnappschusses.
 */
public final class Messages {

  private static final MiniMessage MM = MiniMessage.miniMessage();

  /** Sprachen, fuer die mitgelieferte Dateien existieren. */
  public static final java.util.List<String> LANGUAGES =
      java.util.List.of("de", "en", "es", "fr", "pl", "pt-br", "ru", "tr", "zh-cn");

  private volatile Map<String, String> table = Map.of();
  private volatile Map<String, Messages> variants = Map.of();

  /**
   * Schaltet die Sprache je Spieler ein oder aus. Eingeschaltet wird je mitgelieferter Sprache ein
   * eigener Satz Texte geladen (mit Dateien aus dem Plugin-Ordner), {@link #forPlayer} waehlt
   * danach nach der Client-Sprache.
   */
  public void perPlayer(boolean enabled, Path dataDir, ClassLoader resources) {
    if (!enabled) {
      this.variants = Map.of();
      return;
    }
    Map<String, Messages> next = new ConcurrentHashMap<>();
    for (String language : LANGUAGES) {
      Messages m = new Messages();
      m.load(language, dataDir, resources);
      next.put(language, m);
    }
    this.variants = Map.copyOf(next);
  }

  /** Die Sprachdatei, die zu einer Client-Sprache wie {@code de_DE} oder {@code pt_BR} passt. */
  public static String languageFor(java.util.Locale locale) {
    String tag = locale.toLanguageTag().toLowerCase(java.util.Locale.ROOT);
    if (tag.startsWith("pt")) {
      return "pt-br";
    }
    if (tag.startsWith("zh")) {
      return "zh-cn";
    }
    String language = locale.getLanguage().toLowerCase(java.util.Locale.ROOT);
    return LANGUAGES.contains(language) ? language : null;
  }

  /** Texte in der Sprache des Spielers, sonst die des Servers. */
  public Messages forPlayer(org.bukkit.entity.Player player) {
    Map<String, Messages> map = variants;
    if (map.isEmpty()) {
      return this;
    }
    String language = languageFor(player.locale());
    Messages found = language == null ? null : map.get(language);
    return found == null ? this : found;
  }

  /** Laedt die Texte neu und tauscht sie atomar aus. */
  public void load(String language, Path dataDir, ClassLoader resources) {
    Map<String, String> next = new ConcurrentHashMap<>();
    readBundled(resources, "en", next);
    if (!"en".equals(language)) {
      readBundled(resources, language, next);
    }
    Path custom = dataDir.resolve(fileName(language));
    if (Files.isRegularFile(custom)) {
      try (Reader reader = Files.newBufferedReader(custom, StandardCharsets.UTF_8)) {
        YamlConfiguration yaml = new YamlConfiguration();
        yaml.load(reader);
        flatten(yaml, next);
      } catch (IOException | org.bukkit.configuration.InvalidConfigurationException e) {
        // Eine kaputte Benutzerdatei darf das Plugin nicht lahmlegen: Standardtexte bleiben aktiv.
      }
    }
    this.table = Map.copyOf(next);
  }

  static String fileName(String language) {
    return "messages_" + language + ".yml";
  }

  private static void readBundled(ClassLoader cl, String language, Map<String, String> into) {
    try (InputStream in = cl.getResourceAsStream(fileName(language))) {
      if (in == null) {
        return;
      }
      YamlConfiguration yaml = new YamlConfiguration();
      yaml.load(new InputStreamReader(in, StandardCharsets.UTF_8));
      flatten(yaml, into);
    } catch (IOException | org.bukkit.configuration.InvalidConfigurationException e) {
      throw new IllegalStateException("bundled language file broken: " + language, e);
    }
  }

  private static void flatten(YamlConfiguration yaml, Map<String, String> into) {
    for (String key : yaml.getKeys(true)) {
      Object value = yaml.get(key);
      if (value instanceof String s) {
        into.put(key, s);
      }
    }
  }

  /** Rohtext zu einem Schluessel, oder der Schluessel selbst. */
  public String raw(String key) {
    return table.getOrDefault(key, key);
  }

  /** Komponente mit Platzhaltern. Spielereingaben gehen nur als unparsed-Text hinein. */
  public Component get(String key, TagResolver... resolvers) {
    return MM.deserialize(raw(key), resolvers);
  }

  /** Wie {@link #get}, mit vorangestelltem Prefix. */
  public Component prefixed(String key, TagResolver... resolvers) {
    return MM.deserialize(raw("prefix")).append(get(key, resolvers));
  }

  /** Platzhalter, dessen Wert nie als MiniMessage interpretiert wird (sicher fuer Spielernamen). */
  public static TagResolver text(String name, String value) {
    return Placeholder.unparsed(name, value);
  }

  /** Platzhalter fuer eine fertige Komponente (z. B. Item-Name). */
  public static TagResolver component(String name, Component value) {
    return Placeholder.component(name, value);
  }

  /** Platzhalter fuer eine Zahl. */
  public static TagResolver number(String name, long value) {
    return Placeholder.unparsed(name, Long.toString(value));
  }

  /** Alle bekannten Schluessel (fuer Tests auf Vollstaendigkeit). */
  public java.util.Set<String> keys() {
    return table.keySet();
  }
}
