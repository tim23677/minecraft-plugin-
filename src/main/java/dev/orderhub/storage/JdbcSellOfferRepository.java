package dev.orderhub.storage;

import dev.orderhub.domain.ItemSnapshot;
import dev.orderhub.domain.SellOffer;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;

/** JDBC-Implementierung von {@link SellOfferRepository}. */
final class JdbcSellOfferRepository implements SellOfferRepository {

  private static final String SELECT =
      "SELECT id, seller_uuid, server_id, item_key, item_format_version, item_data, unit_price, "
          + "quantity_total, quantity_left, status, created_at, expires_at, updated_at, version, "
          + "category FROM sell_offers ";

  private final Jdbc jdbc;

  JdbcSellOfferRepository(Jdbc jdbc) {
    this.jdbc = jdbc;
  }

  @Override
  public SellOffer insert(SellOffer d) {
    long id =
        jdbc.insertReturningId(
            "INSERT INTO sell_offers(seller_uuid, server_id, item_key, item_format_version, "
                + "item_data, unit_price, quantity_total, quantity_left, status, created_at, "
                + "expires_at, updated_at, version, category) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,0,?)",
            d.seller(),
            d.serverId(),
            d.item().itemKey(),
            d.item().formatVersion(),
            d.item().data(),
            d.unitPrice(),
            d.quantityTotal(),
            d.quantityLeft(),
            SellOffer.Status.ACTIVE,
            d.createdAt(),
            d.expiresAt(),
            d.createdAt(),
            d.category());
    return new SellOffer(
        id,
        d.seller(),
        d.serverId(),
        d.item(),
        d.unitPrice(),
        d.quantityTotal(),
        d.quantityLeft(),
        SellOffer.Status.ACTIVE,
        d.createdAt(),
        d.expiresAt(),
        d.createdAt(),
        0,
        d.category());
  }

  @Override
  public Optional<SellOffer> find(long id) {
    return jdbc.one(SELECT + "WHERE id = ?", JdbcSellOfferRepository::map, id);
  }

  @Override
  public Optional<SellOffer> findForUpdate(long id) {
    return jdbc.one(SELECT + "WHERE id = ?" + jdbc.forUpdate(), JdbcSellOfferRepository::map, id);
  }

  @Override
  public boolean update(SellOffer next) {
    if (next.version() < 1) {
      throw new IllegalArgumentException("next.version must be >= 1");
    }
    return jdbc.update(
            "UPDATE sell_offers SET quantity_left = ?, status = ?, updated_at = ?, version = ? "
                + "WHERE id = ? AND version = ?",
            next.quantityLeft(),
            next.status(),
            next.updatedAt(),
            next.version(),
            next.id(),
            next.version() - 1)
        == 1;
  }

  @Override
  public List<SellOffer> search(String text, int offset, int limit) {
    if (text == null || text.isBlank()) {
      return jdbc.list(
          SELECT
              + "WHERE status = 'ACTIVE' AND quantity_left > 0 "
              + "ORDER BY unit_price ASC, id ASC LIMIT ? OFFSET ?",
          JdbcSellOfferRepository::map,
          limit,
          offset);
    }
    return jdbc.list(
        SELECT
            + "WHERE status = 'ACTIVE' AND quantity_left > 0 AND LOWER(item_key) LIKE ? ESCAPE '!' "
            + "ORDER BY unit_price ASC, id ASC LIMIT ? OFFSET ?",
        JdbcSellOfferRepository::map,
        "%" + escape(text.toLowerCase(Locale.ROOT)) + "%",
        limit,
        offset);
  }

  private static String escape(String text) {
    return text.replace("!", "!!").replace("%", "!%").replace("_", "!_");
  }

  @Override
  public List<SellOffer> listBySeller(UUID seller, int limit) {
    return jdbc.list(
        SELECT + "WHERE seller_uuid = ? AND status = 'ACTIVE' ORDER BY id DESC LIMIT ?",
        JdbcSellOfferRepository::map,
        seller,
        limit);
  }

  @Override
  public int countOpenBySeller(UUID seller) {
    return (int)
        jdbc.count(
            "SELECT COUNT(*) FROM sell_offers WHERE seller_uuid = ? AND status = 'ACTIVE'", seller);
  }

  @Override
  public List<SellOffer> findExpired(long now, int limit) {
    return jdbc.list(
        SELECT + "WHERE status = 'ACTIVE' AND expires_at <= ? ORDER BY expires_at ASC LIMIT ?",
        JdbcSellOfferRepository::map,
        now,
        limit);
  }

  private static SellOffer map(ResultSet rs) throws SQLException {
    return new SellOffer(
        rs.getLong("id"),
        Jdbc.uuid(rs, "seller_uuid"),
        rs.getString("server_id"),
        new ItemSnapshot(
            rs.getString("item_key"), rs.getInt("item_format_version"), rs.getBytes("item_data")),
        rs.getLong("unit_price"),
        rs.getInt("quantity_total"),
        rs.getInt("quantity_left"),
        SellOffer.Status.valueOf(rs.getString("status")),
        rs.getLong("created_at"),
        rs.getLong("expires_at"),
        rs.getLong("updated_at"),
        rs.getLong("version"),
        rs.getString("category"));
  }
}
