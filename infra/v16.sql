-- V0.16 campus event cover photo (a media_object uploaded by the organizer; optional).
-- Repeatable: the column is added only once. Core's table-level grants from v12.sql already cover it.
USE starhub_demo;

SET @v16 = IF(EXISTS(SELECT 1 FROM information_schema.columns
    WHERE table_schema=DATABASE() AND table_name='campus_event' AND column_name='cover_id'),
    'SELECT 1 WHERE FALSE',
    'ALTER TABLE campus_event ADD cover_id CHAR(32) NULL, ADD FOREIGN KEY fk_event_cover(cover_id) REFERENCES media_object(id)');
PREPARE migrate FROM @v16;
EXECUTE migrate;
DEALLOCATE PREPARE migrate;
