CREATE TABLE IF NOT EXISTS song_audio_feature (songId BINARY(16) NOT NULL PRIMARY KEY, introToPeakSubDelta DOUBLE PRECISION NULL, peakSubDominance DOUBLE PRECISION NULL, hiHatOnsetDensity DOUBLE PRECISION NULL, midrangeScoop DOUBLE PRECISION NULL, modelVersion VARCHAR(64) NOT NULL, updatedAt BIGINT NOT NULL, CONSTRAINT fk_song_audio_feature_songId__id FOREIGN KEY (songId) REFERENCES song(id) ON DELETE CASCADE ON UPDATE RESTRICT);
ALTER TABLE song_audio_embedding ADD peakVector BLOB NULL;
ALTER TABLE song_audio_embedding ADD peakStartMs INT NULL;
