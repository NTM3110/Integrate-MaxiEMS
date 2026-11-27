-- Initial business invariants and version marker for the R3 schema.
BEGIN;

SELECT pg_advisory_xact_lock(7165463149021);

DO $migration$
DECLARE
    installed_version integer;
BEGIN
    IF to_regclass('bms.schema_version') IS NOT NULL
        OR to_regtype('bms.finite_numeric') IS NULL
        OR (SELECT count(*) FROM pg_tables WHERE schemaname = 'bms') <> 29 THEN
        RAISE EXCEPTION 'Expected the 29-table R3 structure' USING ERRCODE = '55000';
    END IF;

    SELECT installed_schema_version INTO installed_version FROM bms.site WHERE id = 1;
    IF installed_version IN (2, 3, 4, 5, 6, 7, 8, 9, 10, 11, 12, 13, 14, 15) THEN
        RETURN;
    END IF;
    IF installed_version IS NOT NULL THEN
        RAISE EXCEPTION 'Unsupported R3 migration version %', installed_version USING ERRCODE = '55000';
    END IF;

    ALTER TABLE bms.battery_string_config_version
        ADD CONSTRAINT string_config_voltage_tolerances_nonnegative
        CHECK (float_voltage_tolerance_v >= 0 AND boost_voltage_tolerance_v >= 0);

    ALTER TABLE bms.measurement_cell
        ADD CONSTRAINT measurement_cell_index_positive CHECK (cell_index > 0);

    ALTER TABLE bms.email_delivery
        ADD CONSTRAINT email_attempt_count_nonnegative CHECK (attempt_count >= 0),
        ADD CONSTRAINT email_reminder_slot_required CHECK (
            (kind = 'REMINDER' AND reminder_due_at IS NOT NULL)
            OR (kind <> 'REMINDER' AND transition_id IS NOT NULL AND reminder_due_at IS NULL)
        );

    CREATE UNIQUE INDEX email_delivery_transition_recipient
        ON bms.email_delivery (transition_id, recipient, kind)
        WHERE kind <> 'REMINDER';

    CREATE UNIQUE INDEX email_delivery_reminder_recipient
        ON bms.email_delivery (occurrence_id, recipient, reminder_due_at)
        WHERE kind = 'REMINDER';

    INSERT INTO bms.site (id, row_epoch, installed_schema_version, schema_applied_at)
        VALUES (1, 0, 2, statement_timestamp());
END;
$migration$;

CREATE OR REPLACE FUNCTION bms.reject_config_version_mutation()
RETURNS trigger LANGUAGE plpgsql AS $function$
BEGIN
    RAISE EXCEPTION 'Battery string configuration versions are immutable' USING ERRCODE = '55000';
END;
$function$;

CREATE OR REPLACE TRIGGER battery_string_config_version_immutable
    BEFORE UPDATE OR DELETE ON bms.battery_string_config_version
    FOR EACH ROW EXECUTE FUNCTION bms.reject_config_version_mutation();

COMMIT;
