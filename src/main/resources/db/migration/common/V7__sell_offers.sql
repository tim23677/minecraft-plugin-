-- OrderHub V7: Verkaufsangebote. Die Items liegen bis zum Verkauf im Angebot (kein Escrow in Geld).
-- Alles in eigenen Tabellen, bestehende Daten bleiben unveraendert.
-- Statements werden durch eine Zeile "-- @@" getrennt.
CREATE TABLE IF NOT EXISTS sell_offers (
  id ${AUTO_ID},
  seller_uuid CHAR(36) NOT NULL,
  server_id VARCHAR(64) NOT NULL,
  item_key VARCHAR(190) NOT NULL,
  item_format_version INT NOT NULL,
  item_data ${BLOB} NOT NULL,
  unit_price BIGINT NOT NULL,
  quantity_total INT NOT NULL,
  quantity_left INT NOT NULL,
  status VARCHAR(16) NOT NULL,
  created_at BIGINT NOT NULL,
  expires_at BIGINT NOT NULL,
  updated_at BIGINT NOT NULL,
  version BIGINT NOT NULL,
  category VARCHAR(64) NOT NULL,
  CONSTRAINT ck_sell_offers_qty CHECK (quantity_left BETWEEN 0 AND quantity_total),
  CONSTRAINT ck_sell_offers_total CHECK (quantity_total > 0),
  CONSTRAINT ck_sell_offers_price CHECK (unit_price > 0),
  CONSTRAINT ck_sell_offers_status CHECK (status IN ('ACTIVE', 'SOLD', 'CANCELLED', 'EXPIRED'))
) ${TABLE_OPTS}
-- @@
CREATE INDEX ix_sell_offers_market ON sell_offers (status, item_key, unit_price)
-- @@
CREATE INDEX ix_sell_offers_seller ON sell_offers (seller_uuid, status)
-- @@
CREATE INDEX ix_sell_offers_expiry ON sell_offers (status, expires_at)
