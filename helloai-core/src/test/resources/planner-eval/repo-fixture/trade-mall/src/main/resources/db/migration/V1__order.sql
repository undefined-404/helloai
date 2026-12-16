-- order schema
CREATE TABLE order_info (
  id BIGINT PRIMARY KEY,
  order_no VARCHAR(64) NOT NULL,
  status VARCHAR(32) NOT NULL,
  created_at TIMESTAMPTZ
);

CREATE INDEX idx_order_no ON order_info(order_no);
