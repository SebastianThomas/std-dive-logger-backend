-- The CCR auto-tag now also follows closed-circuit samples, and merging/moving profiles never
-- re-tagged a dive. Tag every CCR dive with no CCR tag row yet; manual/dismissed rows stay as-is.
INSERT INTO t_dive_tags (fk_dive_id, fk_tag_id, manual, dismissed)
SELECT d.pk_dive_id, td.pk_tag_id, FALSE, FALSE
FROM t_dives d
         CROSS JOIN t_tag_definitions td
WHERE td.auto_detect_rule = 'CCR'
  AND (EXISTS (SELECT 1
               FROM t_dive_configuration dc
               WHERE dc.fk_dive_id = d.pk_dive_id
                 AND (dc.fk_ccr_unit_id IS NOT NULL OR dc.fk_secondary_ccr_unit_id IS NOT NULL))
    OR EXISTS (SELECT 1
               FROM t_dive_profiles p
                        JOIN t_dive_measurements m ON m.fk_dive_profile_id = p.pk_dive_profile_id
               WHERE p.fk_dive_id = d.pk_dive_id
                 AND m.mode = 'CC'))
ON CONFLICT (fk_dive_id, fk_tag_id) DO NOTHING;
