-- Earlier metadata may refer to a separate store. New uploads commit with the entry.
alter table cell_attachment add column content bytea,
    add constraint attachment_content_size check (octet_length(content) = size_bytes);
