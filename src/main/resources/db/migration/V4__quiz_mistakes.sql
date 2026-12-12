ALTER TABLE quiz_attempt ADD COLUMN wrong_questions integer[] NOT NULL DEFAULT '{}';
