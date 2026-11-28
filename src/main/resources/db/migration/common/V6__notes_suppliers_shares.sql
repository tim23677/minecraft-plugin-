-- OrderHub V6: Notiz und bevorzugte Lieferanten je Auftrag, geteilte Vorlagen.
-- Alles in eigenen Tabellen, bestehende Auftraege bleiben unveraendert: Ohne Zeile gibt es keine
-- Notiz und keine Einschraenkung der Lieferanten.
-- Statements werden durch eine Zeile "-- @@" getrennt.
CREATE TABLE IF NOT EXISTS order_notes (
  order_id BIGINT NOT NULL PRIMARY KEY,
  note VARCHAR(120) NOT NULL,
  CONSTRAINT fk_order_notes_order FOREIGN KEY (order_id) REFERENCES orders (id)
) ${TABLE_OPTS}
-- @@
CREATE TABLE IF NOT EXISTS order_suppliers (
  order_id BIGINT NOT NULL,
  supplier_uuid CHAR(36) NOT NULL,
  PRIMARY KEY (order_id, supplier_uuid),
  CONSTRAINT fk_order_suppliers_order FOREIGN KEY (order_id) REFERENCES orders (id)
) ${TABLE_OPTS}
-- @@
CREATE TABLE IF NOT EXISTS template_shares (
  code VARCHAR(16) NOT NULL PRIMARY KEY,
  owner_uuid CHAR(36) NOT NULL,
  name VARCHAR(32) NOT NULL,
  item_key VARCHAR(190) NOT NULL,
  format_version INT NOT NULL,
  item_data ${BLOB} NOT NULL,
  unit_price BIGINT NOT NULL,
  quantity INT NOT NULL,
  min_delivery INT NOT NULL,
  lifetime_hours INT NOT NULL,
  tol_durability INT NOT NULL,
  tol_ench_min SMALLINT NOT NULL,
  auto_renew SMALLINT NOT NULL,
  auto_claim SMALLINT NOT NULL,
  created_at BIGINT NOT NULL,
  CONSTRAINT ck_template_shares_dur CHECK (tol_durability BETWEEN 0 AND 100)
) ${TABLE_OPTS}
-- @@
CREATE INDEX ix_template_shares_created ON template_shares (created_at)
