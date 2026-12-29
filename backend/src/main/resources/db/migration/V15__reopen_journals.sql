-- Only a versioned status transition may unlock an archived journal.
drop trigger immutable_archived_journal on journal;
create trigger immutable_archived_journal before delete on journal
for each row when (old.status = 'archived') execute function reject_change();

create or replace function check_journal_transition() returns trigger language plpgsql as $$
declare
    mutable text[] := array['status','archived_at','completed_at','version','updated_at'];
begin
    if old.status in ('completed','archived') and new.status = 'active' then
        if new.version <> old.version + 1 or new.completed_at is not null or new.archived_at is not null
           or (to_jsonb(old) - mutable) <> (to_jsonb(new) - mutable) or old.deleted_at is not null then
            raise exception 'Invalid journal reopening' using errcode = '23514';
        end if;
        return new;
    end if;
    if old.deleted_at is not null or old.status = 'archived'
       or (old.status <> 'draft' and old.location_id is distinct from new.location_id)
       or (old.status <> new.status and (old.status, new.status) not in (
           ('draft','active'), ('active','completed'), ('active','archived'), ('completed','archived')
       )) then
        raise exception 'Invalid journal transition' using errcode = '23514';
    end if;
    return new;
end $$;
