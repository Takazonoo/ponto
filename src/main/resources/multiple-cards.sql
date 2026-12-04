-- Até seis cartões por perfil. Cada cartão tem saldo, ciclo, faturas e lançamentos próprios.
-- Idempotente: roda depois de schema.sql e card-payments.sql a cada inicialização local.
create table if not exists cards (
  id bigint generated always as identity primary key,
  owner_id bigint not null references profiles(id),
  name varchar(40) not null check (length(btrim(name)) between 1 and 40),
  initial_balance numeric(12,2) not null default 0,
  close_day smallint not null default 31 check (close_day between 1 and 31),
  due_day smallint not null default 10 check (due_day between 1 and 31),
  unique (id, owner_id)
);
create unique index if not exists cards_owner_name on cards(owner_id, lower(name));

-- O cartão atual de cada perfil vira o "Cartão principal", com saldo e ciclo já configurados.
insert into cards(owner_id, name, initial_balance, close_day, due_day)
select p.id, 'Cartão principal', p.initial_balance, p.card_close_day, p.card_due_day
from profiles p where not exists (select 1 from cards c where c.owner_id = p.id);

alter table entries add column if not exists card_id bigint;
alter table invoice_cycles add column if not exists card_id bigint;
alter table invoice_payments add column if not exists card_id bigint;

update entries t set card_id = (select min(c.id) from cards c where c.owner_id = t.owner_id) where t.card_id is null;
update invoice_cycles t set card_id = (select min(c.id) from cards c where c.owner_id = t.owner_id) where t.card_id is null;
update invoice_payments t set card_id = (select min(c.id) from cards c where c.owner_id = t.owner_id) where t.card_id is null;

alter table entries alter column card_id set not null;
alter table invoice_cycles alter column card_id set not null;
alter table invoice_payments alter column card_id set not null;

-- Faturas passam a ser identificadas por (cartão, mês). O cartão precisa pertencer ao mesmo perfil.
alter table entries drop constraint if exists entries_card_cycle;
alter table entries drop constraint if exists entries_card_owner;
alter table invoice_cycles drop constraint if exists invoice_cycles_card_owner;
alter table invoice_payments drop constraint if exists invoice_payments_card_owner;
alter table invoice_cycles drop constraint if exists invoice_cycles_pkey;
alter table invoice_payments drop constraint if exists invoice_payments_pkey;

alter table invoice_cycles add constraint invoice_cycles_pkey primary key (card_id, period);
alter table invoice_payments add constraint invoice_payments_pkey primary key (card_id, period);
-- Índices provisórios da migração em duas etapas da produção; as chaves acima os substituem.
drop index if exists invoice_cycles_card_period;
drop index if exists invoice_payments_card_period;
alter table entries add constraint entries_card_owner foreign key (card_id, owner_id) references cards(id, owner_id);
alter table invoice_cycles add constraint invoice_cycles_card_owner foreign key (card_id, owner_id)
  references cards(id, owner_id) on delete cascade;
alter table invoice_payments add constraint invoice_payments_card_owner foreign key (card_id, owner_id)
  references cards(id, owner_id);
alter table entries add constraint entries_card_cycle foreign key (card_id, invoice_period)
  references invoice_cycles(card_id, period);

create index if not exists entries_card_day on entries(card_id, day);
create index if not exists entries_card_invoice on entries(card_id, invoice_period);
