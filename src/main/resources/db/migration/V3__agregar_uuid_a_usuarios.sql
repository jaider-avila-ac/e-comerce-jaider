-- Agrega un identificador alfanumérico a los clientes (usuarios), para usar en las URLs del
-- panel admin en vez del id numérico secuencial (/clientes/49 -> /clientes/<uuid>). No reemplaza
-- usr_id como llave primaria — sigue siendo la que usan todas las FK (pedidos, carritos,
-- direcciones...) — es solo una columna adicional, pensada para exponerse hacia afuera.
--
-- gen_random_uuid() es nativo desde Postgres 13, no necesita la extensión pgcrypto.
-- Se puede ejecutar más de una vez (IF NOT EXISTS).

ALTER TABLE usuarios ADD COLUMN IF NOT EXISTS usr_uuid UUID NOT NULL DEFAULT gen_random_uuid();

CREATE UNIQUE INDEX IF NOT EXISTS uidx_usr_uuid ON usuarios (usr_uuid);
