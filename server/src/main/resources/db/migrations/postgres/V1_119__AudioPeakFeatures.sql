CREATE TABLE IF NOT EXISTS song_audio_feature ("songId" uuid PRIMARY KEY, "introToPeakSubDelta" DOUBLE PRECISION NULL, "peakSubDominance" DOUBLE PRECISION NULL, "hiHatOnsetDensity" DOUBLE PRECISION NULL, "midrangeScoop" DOUBLE PRECISION NULL, "modelVersion" VARCHAR(64) NOT NULL, "updatedAt" BIGINT NOT NULL);
ALTER TABLE song_audio_feature ADD CONSTRAINT fk_song_audio_feature_songid__id FOREIGN KEY ("songId") REFERENCES song(id) ON DELETE CASCADE ON UPDATE RESTRICT;
ALTER TABLE song_audio_embedding ADD "peakVector" bytea NULL;
ALTER TABLE song_audio_embedding ADD "peakStartMs" INT NULL;
