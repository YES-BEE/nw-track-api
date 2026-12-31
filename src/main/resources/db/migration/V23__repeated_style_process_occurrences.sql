-- Each selected step is an occurrence identified by its style sequence number.
-- Keep sequence uniqueness while allowing a process to appear more than once.
alter table style_processes drop constraint style_processes_style_id_process_id_key;

-- A later occurrence can return to a station after visiting another station.
-- Each visit remains uniquely identified by its route sequence number.
alter table style_route_entries drop constraint style_route_entries_style_id_station_id_key;
