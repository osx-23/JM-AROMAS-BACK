-- JM-AROMAS | Programación híbrida de estados de WhatsApp (PostgreSQL / Supabase).
-- Solo ejecutar en el proyecto Supabase de JM-AROMAS después de verificar el entorno.
-- No altera tablas existentes. Acceso únicamente mediante el backend (rol admin verificado).

create table if not exists public.estados_whatsapp (
  id uuid primary key default gen_random_uuid(),
  producto_id uuid references public.productos(id) on delete set null,
  titulo text not null check (length(trim(titulo)) between 1 and 120),
  texto text not null check (length(trim(texto)) between 1 and 1500),
  imagen_url text check (imagen_url is null or imagen_url ~ '^https?://'),
  canal text not null default 'RECORDATORIO'
    check (canal in ('RECORDATORIO', 'EVOLUTION_API', 'WAHA')),
  estado text not null default 'PROGRAMADO'
    check (estado in ('PROGRAMADO', 'PROCESANDO', 'PUBLICADO', 'RECORDATORIO_ENVIADO', 'ERROR', 'CANCELADO')),
  programado_para timestamptz not null,
  procesado_en timestamptz,
  referencia_externa text,
  ultimo_error text,
  creado_por uuid references auth.users(id) on delete set null,
  creado_en timestamptz not null default now(),
  actualizado_en timestamptz not null default now()
);

create index if not exists estados_whatsapp_cola_idx
  on public.estados_whatsapp(estado, programado_para);

create index if not exists estados_whatsapp_producto_idx
  on public.estados_whatsapp(producto_id);

alter table public.estados_whatsapp enable row level security;
revoke all on public.estados_whatsapp from anon, authenticated;
