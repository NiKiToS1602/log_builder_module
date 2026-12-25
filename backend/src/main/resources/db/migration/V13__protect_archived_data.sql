-- V4 guards inserts, cells, attachments and confirmations. Protect entry metadata as well.
create trigger active_journal before update on journal_entry
for each row execute function require_active_journal();

create trigger immutable_archived_journal before update or delete on journal
for each row when (old.status = 'archived') execute function reject_change();

create trigger immutable_archived_template before update or delete on template
for each row when (old.status = 'archived') execute function reject_change();

-- A schedule can be edited in a draft. Serialize its writes with closure and draft deletion.
create trigger stable_schedule before update on journal_schedule
for each row execute function keep_keys('organization_id','journal_id');

create function require_editable_schedule() returns trigger language plpgsql as $$
begin
    perform 1 from journal
    where organization_id = coalesce(new.organization_id, old.organization_id)
      and id = coalesce(new.journal_id, old.journal_id)
      and deleted_at is null and status in ('draft','active') for update;
    if not found then raise exception 'Journal is closed' using errcode = '23514'; end if;
    if tg_op = 'DELETE' then return old; end if;
    return new;
end $$;

create trigger editable_schedule before insert or update or delete on journal_schedule
for each row execute function require_editable_schedule();

-- Archived templates cannot gain new consumers or have their fields or signers rewritten.
-- Existing journals continue to use their own immutable snapshots.
create function require_active_template() returns trigger language plpgsql as $$
declare
    tenant bigint := coalesce(new.organization_id, old.organization_id);
    parent_id uuid;
begin
    if tg_table_name = 'template_field_approver' then
        select template_id into strict parent_id from template_field
        where organization_id = tenant and id = coalesce(new.field_id, old.field_id);
    else
        parent_id := coalesce(new.template_id, old.template_id);
    end if;
    perform 1 from template where organization_id = tenant and id = parent_id and status = 'active' for share;
    if not found then raise exception 'Template is archived' using errcode = '23514'; end if;
    if tg_op = 'DELETE' then return old; end if;
    return new;
end $$;

create trigger active_template before insert or update or delete on template_field
for each row execute function require_active_template();
create trigger active_template before insert or update or delete on template_field_approver
for each row execute function require_active_template();
create trigger active_template before insert on journal
for each row execute function require_active_template();
