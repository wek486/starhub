USE starhub_demo;
-- Assign only existing unowned demo listings, preserving current sales and reservations.
UPDATE listing SET seller_id=3 WHERE id IN (101,102,103,104,105,106,107,108)
  AND campus_id=1 AND seller_id IS NULL AND status='ON_SALE';
