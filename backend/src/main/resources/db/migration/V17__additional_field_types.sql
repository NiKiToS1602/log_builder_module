-- Old boolean columns keep their original type and all existing snapshots stay untouched.
create function valid_field_options(items jsonb) returns boolean language sql immutable strict as $$
    select jsonb_typeof(items) = 'array' and jsonb_array_length(items) > 0
       and not exists (select from jsonb_array_elements(items) item
                       where jsonb_typeof(item) <> 'string' or btrim(item #>> '{}') = '')
       and jsonb_array_length(items) = (select count(distinct value) from jsonb_array_elements_text(items))
$$;

alter table template_field
    drop constraint template_field_type_check,
    add column description text,
    add column options jsonb,
    add check (type in ('sequence','text','number','date','next_entry_date','employee','location','image','confirmation','boolean','comment','select','checkbox')),
    add check ((type='select') = (options is not null) and (options is null or valid_field_options(options)));

alter table journal_field
    drop constraint journal_field_type_check,
    add column description text,
    add column options jsonb,
    add check (type in ('sequence','text','number','date','next_entry_date','employee','location','image','confirmation','boolean','comment','select','checkbox')),
    add check ((type='select') = (options is not null) and (options is null or valid_field_options(options)));

-- Locate the two unnamed V4 checks by their columns, independent of PostgreSQL numbering.
do $$
declare c record;
begin
    for c in select conname from pg_constraint where conrelid='entry_cell'::regclass
        and contype='c' and array_length(conkey,1)=2
        and (pg_get_constraintdef(oid) like '%text_value IS NULL%'
          or pg_get_constraintdef(oid) like '%boolean_value IS NULL%')
    loop
        execute format('alter table entry_cell drop constraint %I', c.conname);
    end loop;
end $$;

alter table entry_cell
    add check (text_value is null or field_type in ('text','comment','select')),
    add check (boolean_value is null or field_type in ('boolean','checkbox'));

create function check_selected_option() returns trigger language plpgsql as $$
begin
    if not exists (select from journal_field where organization_id = new.organization_id
        and journal_id = new.journal_id and id = new.field_id and options ? new.text_value) then
        raise exception 'Unknown choice' using errcode = '23514';
    end if;
    return new;
end $$;
create trigger validate_option before insert or update on entry_cell for each row
when (new.field_type='select' and new.state='filled') execute function check_selected_option();

create or replace function copy_journal_schema() returns trigger language plpgsql as $$
begin
    perform 1 from template where organization_id = new.organization_id and id = new.template_id
        and version = new.template_version for share;
    if not found then raise exception 'Template version mismatch' using errcode = '23514'; end if;
    insert into journal_field (organization_id, id, journal_id, source_field_id, position, type, name,
        required, placeholder, fill_mode, min_value, max_value, confirmation_rule, confirmation_timing, description, options)
    select organization_id, gen_random_uuid(), new.id, id, position, type, name,
        required, placeholder, fill_mode, min_value, max_value, confirmation_rule, confirmation_timing, description, options
    from template_field where organization_id = new.organization_id and template_id = new.template_id;
    if not found then raise exception 'Cannot snapshot an empty template' using errcode = '23514'; end if;
    insert into journal_field_approver (organization_id, field_id, member_uid)
    select f.organization_id, f.id, a.member_uid from journal_field f
    join template_field_approver a on a.organization_id = f.organization_id and a.field_id = f.source_field_id
    where f.organization_id = new.organization_id and f.journal_id = new.id;
    if exists (select from journal_field f where f.organization_id = new.organization_id and f.journal_id = new.id
        and (f.confirmation_rule is not distinct from 'selected_members') <> exists (
            select from journal_field_approver a where a.organization_id = f.organization_id and a.field_id = f.id
        )) then raise exception 'Incomplete approver snapshot' using errcode = '23514'; end if;
    return null;
end $$;
