DROP INDEX IF EXISTS song_filePath;
CREATE UNIQUE INDEX song_filePath ON song (filePath);
