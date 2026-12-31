CREATE TABLE IF NOT EXISTS user_identity (id uuid PRIMARY KEY, "userId" uuid NOT NULL, issuer VARCHAR(255) NOT NULL, subject VARCHAR(255) NOT NULL, "label" VARCHAR(255) NOT NULL, "createdAt" BIGINT NOT NULL, "lastLoginAt" BIGINT NULL, CONSTRAINT fk_user_identity_userid__id FOREIGN KEY ("userId") REFERENCES "user"(id) ON DELETE CASCADE ON UPDATE RESTRICT);
ALTER TABLE user_identity ADD CONSTRAINT user_identity_issuer_subject_unique UNIQUE (issuer, subject);
ALTER TABLE user_identity ADD CONSTRAINT user_identity_userid_issuer_unique UNIQUE ("userId", issuer);
