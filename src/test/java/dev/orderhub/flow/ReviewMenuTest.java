package dev.orderhub.flow;

import static org.assertj.core.api.Assertions.assertThat;

import dev.orderhub.gui.ConfirmMenu;
import dev.orderhub.service.AdminService;
import dev.orderhub.testsupport.Harness;
import dev.orderhub.testsupport.InMemoryEconomy.Mode;
import dev.orderhub.testsupport.InMemoryEconomy.Op;
import dev.orderhub.tx.JournalEntry;
import dev.orderhub.tx.TxState;
import java.util.UUID;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/** Review-Menue: Liste, Ausgang mit Begruendung und Bestaetigung, Rechte bei jedem Schritt. */
class ReviewMenuTest extends FlowTestBase {

  private static final UUID SELLER = Harness.player(2);

  private MarshallingScheduler marshalling;
  private ReviewMenu menu;
  private JournalEntry entry;

  @BeforeEach
  void setUp() throws Exception {
    marshalling = new MarshallingScheduler(scheduler);
    ChatInput chat = new ChatInput(marshalling, () -> "cancel", nanos::incrementAndGet);
    server.getPluginManager().registerEvents(chat, plugin);
    menu = new ReviewMenu(services, chat, new AdminService(h.storage, h.orders, h.recovery));
    long id = order(100, 10);
    h.deliver(id, SELLER, 1);
    h.economy.failNext(Op.DEPOSIT, Mode.THROW_AFTER);
    h.worker.runOnce(10);
    entry =
        h.storage.snapshot().journal().stream()
            .filter(j -> j.state() == TxState.MANUAL_REVIEW)
            .findFirst()
            .orElseThrow();
  }

  private String messages() {
    StringBuilder out = new StringBuilder();
    net.kyori.adventure.text.Component c;
    while ((c = supplier.nextComponentMessage()) != null) {
      out.append(PlainTextComponentSerializer.plainText().serialize(c)).append('\n');
    }
    return out.toString();
  }

  private void grant(String... permissions) {
    for (String permission : permissions) {
      supplier.addAttachment(plugin, permission, true);
    }
  }

  private TxState state() {
    return h.storage.read(uow -> uow.journal().find(entry.id()).orElseThrow().state());
  }

  @Test
  void withoutTheRightNothingOpensAndNothingChanges() {
    menu.open(supplier);

    assertThat(messages()).contains("permission");
    assertThat(state()).isEqualTo(TxState.MANUAL_REVIEW);
  }

  @Test
  void anEmptyListSaysSo() {
    grant("orderhub.admin.transactions");
    h.storage.read(uow -> null);
    // alle Eintraege aufloesen
    new AdminService(h.storage, h.orders, h.recovery)
        .resolveReview(entry.id(), AdminService.Resolution.DISCARD, "a", "b");

    menu.open(supplier);

    assertThat(messages()).contains("Nothing is waiting");
  }

  @Test
  void theListShowsTheEntry() {
    grant("orderhub.admin.transactions");

    menu.open(supplier);

    assertThat(top().getSize()).isEqualTo(54);
    assertThat(top().getItem(0).getType()).isEqualTo(org.bukkit.Material.PAPER);
  }

  @Test
  void aViewerWithoutTheRecoveryRightCannotOpenTheActions() {
    grant("orderhub.admin.transactions");
    menu.open(supplier);

    click(0);

    assertThat(messages()).contains("permission");
    assertThat(state()).isEqualTo(TxState.MANUAL_REVIEW);
  }

  @Test
  void discardNeedsAReasonAndAConfirmationAndThenClosesTheEntry() {
    grant("orderhub.admin.transactions", "orderhub.admin.recovery");
    long mutations = h.economy.mutationCount();
    menu.open(supplier);
    click(0);
    click(ReviewMenu.DISCARD);
    assertThat(state()).isEqualTo(TxState.MANUAL_REVIEW);

    supplier.chat("test data");
    marshalling.runNext();
    assertThat(state()).isEqualTo(TxState.MANUAL_REVIEW); // noch nicht bestaetigt
    click(ConfirmMenu.CONFIRM_SLOT);

    assertThat(state()).isEqualTo(TxState.FAILED);
    assertThat(h.economy.mutationCount()).isEqualTo(mutations);
    assertThat(messages()).contains("RESOLVED");
  }

  @Test
  void cancellingTheConfirmationChangesNothing() {
    grant("orderhub.admin.transactions", "orderhub.admin.recovery");
    menu.open(supplier);
    click(0);
    click(ReviewMenu.PAID);
    supplier.chat("looked at the ledger");
    marshalling.runNext();

    click(ConfirmMenu.CANCEL_SLOT);

    assertThat(state()).isEqualTo(TxState.MANUAL_REVIEW);
  }

  @Test
  void typingTheCancelWordInsteadOfAReasonStops() {
    grant("orderhub.admin.transactions", "orderhub.admin.recovery");
    menu.open(supplier);
    click(0);
    click(ReviewMenu.REFUND);

    supplier.chat("cancel");
    marshalling.runNext();

    assertThat(messages()).contains("Review cancelled");
    assertThat(state()).isEqualTo(TxState.MANUAL_REVIEW);
  }

  @Test
  void refundQueuesTheRefundAfterTheConfirmation() {
    grant("orderhub.admin.transactions", "orderhub.admin.recovery");
    menu.open(supplier);
    click(0);
    click(ReviewMenu.REFUND);
    supplier.chat("not paid");
    marshalling.runNext();
    click(ConfirmMenu.CONFIRM_SLOT);

    assertThat(messages()).contains("RESOLVED");
    assertThat(h.storage.snapshot().payouts())
        .anyMatch(p -> p.kind() == dev.orderhub.storage.PayoutRepository.Kind.REFUND);
  }
}
