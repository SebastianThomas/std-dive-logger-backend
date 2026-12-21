-- The Shearwater Cloud database importer stored CNS as a fraction (0.08), every other source as
-- percent (8). Shearwater only ever reports whole percents, so a fraction is always that bug.
UPDATE t_dive_measurements m
SET cns = round(m.cns * 100)
FROM t_dive_profiles p
         JOIN t_dive_computer c ON c.pk_dive_computer_id = p.fk_dive_computer
         JOIN t_computer_manufacturer cm ON cm.pk_manufacturer_id = c.fk_manufacturer_id
WHERE p.pk_dive_profile_id = m.fk_dive_profile_id
  AND cm.name ILIKE '%shearwater%'
  AND m.cns < 2.56
  AND m.cns <> floor(m.cns);

UPDATE t_dive_profiles p
SET deco_settings = p.deco_settings || (SELECT jsonb_object_agg(e.key, round(e.value::numeric * 100))
                                        FROM jsonb_each_text(p.deco_settings) e
                                        WHERE e.key IN ('startCns', 'endCns')
                                          AND e.value::numeric < 2.56
                                          AND e.value::numeric <> floor(e.value::numeric))
FROM t_dive_computer c
         JOIN t_computer_manufacturer cm ON cm.pk_manufacturer_id = c.fk_manufacturer_id
WHERE c.pk_dive_computer_id = p.fk_dive_computer
  AND cm.name ILIKE '%shearwater%'
  AND EXISTS (SELECT 1
              FROM jsonb_each_text(p.deco_settings) e
              WHERE e.key IN ('startCns', 'endCns')
                AND e.value::numeric < 2.56
                AND e.value::numeric <> floor(e.value::numeric));
