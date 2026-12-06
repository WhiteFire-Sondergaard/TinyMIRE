-- Run separately from transactions that use the new enum value.
ALTER TYPE script_language_enum ADD VALUE IF NOT EXISTS 'LUA';
