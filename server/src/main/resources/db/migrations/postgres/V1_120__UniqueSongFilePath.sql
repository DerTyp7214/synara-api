ALTER TABLE song ADD CONSTRAINT song_filepath_unique UNIQUE ("filePath");
DROP INDEX IF EXISTS song_filepath;
