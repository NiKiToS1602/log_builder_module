-- Existing entries were created without an HTTP request key.
alter table journal_entry
    add column idempotency_key text,
    add column request_hash text,
    add constraint entry_request_complete check (
        (idempotency_key is null) = (request_hash is null)
        and length(idempotency_key) between 1 and 128
        and request_hash ~ '^[0-9a-f]{64}$'
    );

create unique index entry_request_key
    on journal_entry (organization_id, journal_id, author_uid, idempotency_key)
    where idempotency_key is not null;
