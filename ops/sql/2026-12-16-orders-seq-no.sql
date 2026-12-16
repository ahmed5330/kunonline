-- ============================================================================
-- رقم أوردر متسلسل لكل حساب (seq_no)
-- يتنفذ مرة واحدة على D1 الإنتاجي بعد أخذ نسخة احتياطية.
-- الخطوة 1 (ALTER) تتنفذ مرة واحدة بس: إعادة تشغيل الملف كله هترمي
--   duplicate column name: seq_no — ده طبيعي، معناها إن العمود موجود أصلاً؛
--   في الحالة دي شغّل الملف من الخطوة 2 لآخره (كلها idempotent).
-- ============================================================================

-- 1) العمود الجديد (nullable في الأول عشان الترحيل يشتغل على البيانات الموجودة)
ALTER TABLE orders ADD COLUMN seq_no INTEGER;

-- 2) جدول العدّاد لكل حساب
CREATE TABLE IF NOT EXISTS order_counters (
  client_id TEXT PRIMARY KEY,
  next_seq  INTEGER NOT NULL DEFAULT 1001
);

-- 3) ترحيل الأوردرات القديمة: رقم لكل حساب، الأقدم أولاً (الأقدم ياخد 1001)
WITH numbered AS (
  SELECT id, ROW_NUMBER() OVER (
           PARTITION BY client_id
           ORDER BY COALESCE(NULLIF(TRIM(created_at),''), NULLIF(TRIM(date),''), '0000-00-00'), id
         ) AS rn
  FROM orders
  WHERE seq_no IS NULL
)
UPDATE orders
SET seq_no = (SELECT numbered.rn + 1000 FROM numbered WHERE numbered.id = orders.id)
WHERE seq_no IS NULL;

-- 4) تعبئة العدّاد ليكمل بعد آخر رقم مستخدم
INSERT INTO order_counters (client_id, next_seq)
SELECT client_id, COALESCE(MAX(seq_no), 1000) + 1
FROM orders
WHERE client_id IS NOT NULL
GROUP BY client_id
ON CONFLICT(client_id) DO UPDATE SET next_seq = excluded.next_seq;

-- 5) فرض التفرّد بعد الترحيل (مش قبله)
CREATE UNIQUE INDEX IF NOT EXISTS idx_orders_client_seq ON orders(client_id, seq_no);

-- 6) تحقّق بعد التنفيذ (المفروض numbered = total و duplicates = 0)
SELECT COUNT(*) AS total,
       COUNT(seq_no) AS numbered,
       COUNT(*) - COUNT(DISTINCT client_id || ':' || seq_no) AS duplicates
FROM orders;
