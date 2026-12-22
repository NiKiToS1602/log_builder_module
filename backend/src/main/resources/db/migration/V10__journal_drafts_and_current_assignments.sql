-- Keep immutable snapshots and audit references even when a draft is discarded.
alter table journal
    drop constraint journal_status_check,
    alter column location_id drop not null,
    add column deleted_at timestamptz,
    add check (status in ('draft','active','completed','archived')),
    add check (status = 'draft' or location_id is not null),
    add check (deleted_at is null or (status = 'draft' and location_id is null and responsible_uid is null));

drop trigger stable_journal_schema on journal;
create trigger stable_journal_schema before update on journal for each row
execute function keep_keys('organization_id','id','template_id','template_version','created_by_uid');

create function check_journal_transition() returns trigger language plpgsql as $$
begin
    if old.deleted_at is not null
       or (old.status <> 'draft' and old.location_id is distinct from new.location_id)
       or (old.status <> new.status and (old.status, new.status) not in (
           ('draft','active'), ('active','completed'), ('active','archived'), ('completed','archived')
       )) then
        raise exception 'Invalid journal transition' using errcode = '23514';
    end if;
    return new;
end $$;

create trigger journal_transition before update on journal
for each row execute function check_journal_transition();

-- A draft may have a recurrence before its start date is chosen.
alter table journal_schedule alter column starts_on drop not null;
create index journal_open_name on journal (organization_id, lower(btrim(name)))
    where status in ('draft','active') and deleted_at is null;

-- The full member feed also contains historical links. The active feed has its own cursor.
alter table directory_sync_checkpoint drop constraint directory_sync_checkpoint_resource_check,
    add check (resource in ('members','locations','active_members'));

-- The independent feeds can arrive in either order. Readers also join both active directory rows.
create table directory_active_member_location (
    organization_id bigint not null references organization(id),
    member_uid uuid not null,
    location_id bigint not null,
    primary key (organization_id, member_uid, location_id)
);
create index active_members_by_location on directory_active_member_location (organization_id, location_id, member_uid);
