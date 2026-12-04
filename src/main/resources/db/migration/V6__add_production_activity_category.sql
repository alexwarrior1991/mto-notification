-- La categoria PRODUCTION del registro: lo que mto-production cuenta del avance de la obra (los partes diarios
-- enviados, aprobados y rechazados, y los hitos alcanzados). ALTER TYPE ... ADD VALUE corre dentro de la
-- transaccion de Flyway desde PostgreSQL 12; la unica condicion es no usar el valor nuevo en esta misma
-- migracion, y no se usa.
ALTER TYPE activity_category ADD VALUE IF NOT EXISTS 'PRODUCTION';
