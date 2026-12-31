CREATE TABLE IF NOT EXISTS user_identity (id BINARY(16) NOT NULL PRIMARY KEY, userId BINARY(16) NOT NULL, issuer VARCHAR(255) NOT NULL, subject VARCHAR(255) NOT NULL, label VARCHAR(255) NOT NULL, createdAt BIGINT NOT NULL, lastLoginAt BIGINT NULL, CONSTRAINT fk_user_identity_userId__id FOREIGN KEY (userId) REFERENCES "user"(id) ON DELETE CASCADE ON UPDATE RESTRICT);
CREATE UNIQUE INDEX user_identity_issuer_subject ON user_identity (issuer, subject);
CREATE UNIQUE INDEX user_identity_userId_issuer ON user_identity (userId, issuer);
