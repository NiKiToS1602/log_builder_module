-- Local owner setting is not overwritten by directory upserts.
alter table directory_location add column zone_override text
    check (zone_override is null or btrim(zone_override) <> '');
