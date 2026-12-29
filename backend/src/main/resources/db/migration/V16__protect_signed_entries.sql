-- Preserve previous file bytes separately from the public audit metadata.
create table attachment_revision (
    like cell_attachment including defaults,
    replaced_at timestamptz not null default clock_timestamp(),
    primary key (storage_key),
    foreign key (organization_id,journal_id,entry_id,field_id)
        references entry_cell (organization_id,journal_id,entry_id,field_id)
);
create trigger immutable_revision before update or delete or truncate on attachment_revision
for each statement execute function reject_change();

create function preserve_attachment() returns trigger language plpgsql as $$
begin
    insert into attachment_revision select old.*, clock_timestamp();
    if tg_op = 'DELETE' then return old; end if;
    return new;
end $$;
create trigger preserve_attachment before delete or update on cell_attachment
for each row execute function preserve_attachment();

create function protect_signed_entry() returns trigger language plpgsql as $$
declare
    eid uuid;
begin
    if tg_table_name = 'journal_entry' then eid := old.id; else eid := old.entry_id; end if;
    if exists (select from cell_confirmation where organization_id = old.organization_id
               and journal_id = old.journal_id and entry_id = eid) then
        raise exception 'Entry already signed' using errcode = '23514';
    end if;
    if tg_op = 'DELETE' then return old; end if;
    return new;
end $$;
create trigger signed_entry before update on journal_entry
for each row execute function protect_signed_entry();
create trigger signed_cell before update or delete on entry_cell
for each row when (old.field_type <> 'confirmation') execute function protect_signed_entry();
create trigger signed_file before update or delete on cell_attachment
for each row execute function protect_signed_entry();
