-- Append a new version by migration. The library never contains member or tenant IDs.
create table system_template_version (
    id uuid not null,
    version bigint not null check (version > 0),
    name text not null check (btrim(name) <> ''),
    description text not null,
    columns jsonb not null check (jsonb_typeof(columns)='array' and jsonb_array_length(columns)>0),
    primary key (id, version)
);
create trigger immutable_system_template before update or delete or truncate on system_template_version
for each statement execute function reject_change();

insert into system_template_version values
('687e1f70-540b-4b9c-9b41-126b5c50445e', 1, 'Наблюдения', 'Демонстрационный шаблон', '[
 {"id":"a504c7d7-dd76-4f3e-b60b-5aa902c02c02","name":"Дата","type":"date","fillMode":"current_date","required":true},
 {"id":"49ed3312-5f5a-4fbe-a0b0-1666da7bb02e","name":"Комментарий","type":"comment","required":true}
]'),
('687e1f70-540b-4b9c-9b41-126b5c50445e', 2, 'Наблюдения', 'Демонстрационный шаблон с отметкой проверки', '[
 {"id":"a504c7d7-dd76-4f3e-b60b-5aa902c02c02","name":"Дата","type":"date","fillMode":"current_date","required":true},
 {"id":"49ed3312-5f5a-4fbe-a0b0-1666da7bb02e","name":"Комментарий","type":"comment","required":true},
 {"id":"32c34002-2ee7-49ca-a652-1b2ceef68bb0","name":"Проверено","type":"checkbox","required":false}
]');

alter table journal alter column template_id drop not null,
    add column system_template_id uuid,
    add check (num_nonnulls(template_id,system_template_id)=1),
    add foreign key (system_template_id,template_version) references system_template_version(id,version);
create trigger stable_system_version before update on journal for each row
execute function keep_keys('system_template_id');

drop trigger active_template on journal;
create trigger active_template before insert on journal for each row
when (new.template_id is not null) execute function require_active_template();

drop trigger snapshot_fields on journal;
create trigger snapshot_fields after insert on journal for each row
when (new.template_id is not null) execute function copy_journal_schema();

create function copy_system_schema() returns trigger language plpgsql as $$
begin
    insert into journal_field(organization_id,id,journal_id,source_field_id,position,type,name,required,
        placeholder,fill_mode,min_value,max_value,confirmation_rule,confirmation_timing,description,options)
    select new.organization_id,gen_random_uuid(),new.id,(f->>'id')::uuid,ordinality-1,f->>'type',f->>'name',
        (f->>'required')::boolean,f->>'placeholder',coalesce(f->>'fillMode','manual'),
        (f->>'minValue')::numeric,(f->>'maxValue')::numeric,f->>'confirmationRule',f->>'confirmationTiming',
        f->>'description',f->'options'
    from system_template_version s cross join lateral jsonb_array_elements(s.columns) with ordinality as items(f,ordinality)
    where s.id=new.system_template_id and s.version=new.template_version;
    if not found or exists(select from journal_field where organization_id=new.organization_id
            and journal_id=new.id and confirmation_rule='selected_members') then
        raise exception 'Invalid system template version' using errcode = '23514';
    end if;
    return null;
end $$;
create trigger snapshot_system_fields after insert on journal for each row
when (new.system_template_id is not null) execute function copy_system_schema();
