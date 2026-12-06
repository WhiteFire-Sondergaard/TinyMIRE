-- Optional new-world seed. Never apply this to a legacy import.
-- The account has a locked placeholder password until provisioned locally.
BEGIN;

DO $seed$
DECLARE
    u_env UUID := uuidv7();
    u_start UUID := uuidv7();
    u_admin UUID := uuidv7();
    u_user UUID := uuidv7();
    u_lost UUID := uuidv7();
BEGIN
    IF EXISTS (SELECT 1 FROM objects) OR EXISTS (SELECT 1 FROM recycled_dbrefs) THEN
        RAISE EXCEPTION 'New-world seed requires an empty world';
    END IF;

    INSERT INTO objects (id, dbref, object_type, name, owner_id, location_id, flags) VALUES
        (u_env, 0, 'ROOM', 'Global Environment', u_admin, NULL, '{}'),
        (u_start, 1, 'ROOM', 'Start/Limbo', u_admin, u_env, ARRAY['ABODE', 'LINK_OK']::object_flag_enum[]),
        (u_admin, 2, 'PERSONA', 'Wizard', u_user, u_start, ARRAY['WIZARD']::object_flag_enum[]),
        (u_user, 3, 'USER', 'root', NULL, NULL, '{}'),
        (u_lost, 4, 'ROOM', 'Lost and Found', u_admin, u_env, '{}');
    INSERT INTO rooms (object_id) VALUES (u_env), (u_start), (u_lost);
    INSERT INTO users (object_id, login_name, password_hash) VALUES (u_user, 'root', '!UNSET_LOCKED_ACCOUNT!');
    INSERT INTO personas (object_id, home_id) VALUES (u_admin, u_start);
    INSERT INTO world_settings (global_room_id, player_start_id, lost_found_id)
        VALUES (u_env, u_start, u_lost);
    INSERT INTO object_properties (object_id, prop_path, prop_type, prop_json)
        VALUES (u_env, '/_pronoun_defaults', 'ARRAY', '[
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
        ]'::jsonb);
    INSERT INTO object_capability_policies (object_id, capability)
        VALUES (u_env, 'registration.environment');
END $seed$;

COMMIT;
