-- Esquemas separados. direccion_id en clientes es una referencia lógica: no hay foreign key entre esquemas.

CREATE SCHEMA IF NOT EXISTS clientes;
CREATE SCHEMA IF NOT EXISTS direcciones;

CREATE TABLE IF NOT EXISTS direcciones.direccion (
    id            BIGSERIAL PRIMARY KEY,
    calle         VARCHAR(120) NOT NULL,
    numero        VARCHAR(20),
    ciudad        VARCHAR(80)  NOT NULL,
    provincia     VARCHAR(80)  NOT NULL,
    codigo_postal VARCHAR(20),
    pais          VARCHAR(80)  NOT NULL DEFAULT 'Argentina'
);

CREATE TABLE IF NOT EXISTS clientes.cliente (
    id           BIGSERIAL PRIMARY KEY,
    nombre       VARCHAR(120) NOT NULL,
    email        VARCHAR(180) NOT NULL,
    telefono     VARCHAR(40),
    direccion_id BIGINT,
    created_at   TIMESTAMPTZ  NOT NULL DEFAULT now()
);

CREATE UNIQUE INDEX IF NOT EXISTS cliente_email_uk ON clientes.cliente (email);
