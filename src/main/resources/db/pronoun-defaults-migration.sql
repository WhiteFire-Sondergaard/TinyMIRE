-- Replaces any existing /_pronoun_defaults value on the configured global room.
BEGIN;

DO $migration$
DECLARE
    global_id UUID;
BEGIN
    SELECT global_room_id INTO global_id FROM world_settings FOR UPDATE;
    IF global_id IS NULL THEN
        RAISE EXCEPTION 'Pronoun defaults migration requires a configured global environment';
    END IF;

    INSERT INTO object_properties (object_id, prop_path, prop_type, prop_json)
    VALUES (global_id, '/_pronoun_defaults', 'ARRAY', '[
      "male,m,man,boy,boi,masculine,masc,stallion,buck,bull,todd,tod::he,him,his,his,himself",
      "female,f,woman,girl,feminine,fem,femme,mare,doe,cow,vixen::she,her,her,hers,herself",
      "neuter,neutral,n,it,thing,object,inanimate,none::it,it,its,its,itself",
      "herm,hermaphrodite,shi,hir,shi/hir::shi,hir,hir,hirs,hirself",
      "they,nonbinary,non-binary,nb,enby,both,androgynous,androgyne,genderqueer,fluid,genderfluid,agender,bigender,pangender,intersex,either,other,unspecified::they,them,their,theirs,themself",
      "plural,they/them (plural),they/them,group,swarm,hive,collective::they,them,their,theirs,themselves",
      "spivak,e,ey,e/em,ey/em::ey,em,eir,eirs,emself",
      "xe,xem,xe/xem,ze,zir,ze/zir::xe,xem,xyr,xyrs,xemself",
      "ze/hir,sie::ze,hir,hir,hirs,hirself",
      "fae,faer,fae/faer::fae,faer,faer,faers,faerself",
      "thon,thons::thon,thon,thons,thons,thonself",
      "*::they,them,their,theirs,themself"
    ]'::jsonb)
    ON CONFLICT (object_id, lower(prop_path)) DO UPDATE SET
        prop_type = EXCLUDED.prop_type,
        prop_text = NULL,
        prop_integer = NULL,
        prop_float = NULL,
        prop_boolean = NULL,
        prop_reference_id = NULL,
        prop_json = EXCLUDED.prop_json,
        updated_at = clock_timestamp();
END $migration$;

COMMIT;
