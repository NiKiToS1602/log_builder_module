-- Existing signatures and confirmations made on entry have no separate request key.
alter table cell_confirmation add column idempotency_key text
    check (idempotency_key is null or idempotency_key collate "C" ~ '^[!-~]{1,128}$');

create unique index confirmation_request_key
    on cell_confirmation (organization_id, journal_id, confirmer_uid, idempotency_key)
    where idempotency_key is not null;
