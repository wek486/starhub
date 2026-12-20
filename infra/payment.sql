CREATE DATABASE IF NOT EXISTS starhub_payment CHARACTER SET utf8mb4;
USE starhub_payment;

CREATE TABLE IF NOT EXISTS payment_order (
  order_id CHAR(64) PRIMARY KEY,
  buyer BIGINT NOT NULL,
  channel VARCHAR(20) NOT NULL,
  total BIGINT NOT NULL CHECK(total>0),
  refunded BIGINT NOT NULL DEFAULT 0,
  paid_at DATETIME(3) NOT NULL,
  CHECK(refunded>=0 AND refunded<=total)
);

CREATE TABLE IF NOT EXISTS payment_refund (
  order_id CHAR(64) NOT NULL,
  request_no VARCHAR(40) NOT NULL,
  amount BIGINT NOT NULL CHECK(amount>0),
  refunded_at DATETIME(3) NOT NULL,
  PRIMARY KEY(order_id,request_no)
);
