package dev.orderhub.domain;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.Set;
import java.util.UUID;
import org.junit.jupiter.api.Test;

class NoteTextTest {

  @Test
  void keepsLettersDigitsAndCommonPunctuation() {
    assertThat(NoteText.clean("Need 64 for the farm, please!"))
        .isEqualTo("Need 64 for the farm, please!");
    assertThat(NoteText.clean("Größe ü ß")).isEqualTo("Größe ü ß");
  }

  @Test
  void removesMarkupControlCharactersAndExtraSpaces() {
    assertThat(NoteText.clean("<click:run_command:/op me>hi</click>"))
        .isEqualTo("click:run_command:/op mehi/click");
    assertThat(NoteText.clean("a\n\tb   c\u0000d")).isEqualTo("a b cd");
    assertThat(NoteText.clean("§cred &lt;b&gt;")).isEqualTo("cred &ltb&gt");
  }

  @Test
  void theCleanedTextNeverContainsAngleBracketsOrSectionSigns() {
    String dirty = "<a>§b<<c>>\u001b[31m";
    assertThat(NoteText.clean(dirty)).doesNotContain("<", ">", "§", "\u001b");
  }

  @Test
  void aNoteWithNothingLeftIsNull() {
    assertThat(NoteText.clean(null)).isNull();
    assertThat(NoteText.clean("   ")).isNull();
    assertThat(NoteText.clean("<<>>")).isNull();
  }

  @Test
  void theResultIsAtMostSixtyCharacters() {
    assertThat(NoteText.clean("x".repeat(500))).hasSize(NoteText.MAX_LENGTH);
  }

  @Test
  void extrasRejectTooManySuppliersAndBadNotes() {
    Set<UUID> eleven = new java.util.HashSet<>();
    for (int i = 0; i < 11; i++) {
      eleven.add(UUID.randomUUID());
    }
    assertThatThrownBy(() -> new OrderExtras(null, eleven))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new OrderExtras(" ", Set.of()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThatThrownBy(() -> new OrderExtras("x".repeat(61), Set.of()))
        .isInstanceOf(IllegalArgumentException.class);
    assertThat(OrderExtras.EMPTY.isEmpty()).isTrue();
    assertThat(new OrderExtras("ok", Set.of()).isEmpty()).isFalse();
  }
}
