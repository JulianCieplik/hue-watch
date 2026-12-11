SELECT 'CREATE DATABASE vectorglow'
WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'vectorglow')\gexec

SELECT 'CREATE DATABASE vectorglow_test'
WHERE NOT EXISTS (SELECT FROM pg_database WHERE datname = 'vectorglow_test')\gexec

\c vectorglow
CREATE EXTENSION IF NOT EXISTS vector;

\c vectorglow_test
CREATE EXTENSION IF NOT EXISTS vector;
