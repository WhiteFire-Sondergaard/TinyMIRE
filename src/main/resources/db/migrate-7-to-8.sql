-- Apply only to a version 7 TinyMIRE schema, in one transaction.
BEGIN;
SELECT advance_schema_version(7);

INSERT INTO policy_definitions VALUES
    ('mpi.macro', 'MPI property macro execution', TRUE, FALSE),
    ('mpi.property', 'MPI direct property execution', TRUE, FALSE);

ALTER TABLE policy_gate_rules DROP CONSTRAINT policy_gate_rules_policy_name_check;
ALTER TABLE policy_gate_rules ADD CONSTRAINT policy_gate_rules_policy_name_check
    CHECK (policy_name IN ('envprop', 'mpi.macro', 'mpi.property'));
ALTER TABLE policy_gate_rules ADD CONSTRAINT policy_gate_rules_execution_effect_check
    CHECK (policy_name='envprop' OR effect<>'mandatory_allow');

COMMIT;
